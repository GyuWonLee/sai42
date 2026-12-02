package a509.sai42.analysis.llm.persistence;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.llm.api.DocumentExtractionResponse;
import a509.sai42.analysis.llm.application.AssessmentTransactionGuard;
import a509.sai42.common.idempotency.RequestHasher;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Binds one paid exchange to one registered attempt. The caller supplies its fixed registration and worker connection. */
public final class LedgerCallAdapter {
    public record Validated<T>(T value, LlmLedgerCommands.ValidationStatus status,
                               JsonNode result, String modelContent, String failureKind) {}

    private final LlmLedgerCommands commands;
    private final int responseMaxBytes;
    private final JsonMapper json = new JsonMapper();

    public LedgerCallAdapter(LlmLedgerCommands commands, int responseMaxBytes) {
        this.commands = Objects.requireNonNull(commands);
        if (responseMaxBytes < 1) throw new IllegalArgumentException("Positive response budget required");
        this.responseMaxBytes = responseMaxBytes;
    }

    /**
     * Use the scoped wire store when constructing the transport. Validation runs after the exact response is stored.
     * An exception after dispatch leaves the attempt to ledger recovery; it never opens another paid attempt.
     */
    public <T> T execute(LlmLedgerCommands.Attempt attempt, JsonNode registration, String owner, int leaseSeconds,
                         AssessmentFailure.Stage stage, Function<AssessmentWireStore, Validated<T>> exchange) {
        AssessmentTransactionGuard.requireOutside(stage);
        commands.registerCall(attempt, registration);
        return exchange(attempt, owner, leaseSeconds, stage, exchange);
    }

    /** A worker may send only a prepared attempt. Review, recovery and stored-result reads are separate. */
    public <T> T executePrepared(LlmLedgerCommands.Attempt attempt, JsonNode registration, String owner, int leaseSeconds,
                                 AssessmentFailure.Stage stage, Function<AssessmentWireStore, Validated<T>> exchange) {
        AssessmentTransactionGuard.requireOutside(stage);
        var row = commands.readCall(commands.registerCall(attempt, registration), attempt);
        if (!stage.name().equals(row.path("stage").asString())) {
            throw new AssessmentFailure(stage, AssessmentFailure.Kind.VALIDATION, "Registered CALL stage differs");
        }
        requirePrepared(row, stage);
        return exchange(attempt, owner, leaseSeconds, stage, exchange);
    }

    public record Extraction(DocumentExtractionResponse response, boolean reused) {}

    public Extraction extract(LlmLedgerCommands.Attempt attempt, JsonNode registration, String owner, int leaseSeconds,
                              UUID analysisId, String inputChecksum, String manifestChecksum,
                              Function<AssessmentWireStore, Validated<DocumentExtractionResponse>> exchange) {
        var stage = AssessmentFailure.Stage.EXTRACTION;
        AssessmentTransactionGuard.requireOutside(stage);
        var row = commands.readCall(commands.registerCall(attempt, registration), attempt);
        var saved = validatedExtraction(row, attempt, analysisId, inputChecksum, manifestChecksum);
        if (saved.isPresent()) return new Extraction(saved.orElseThrow().response(), true);
        requirePrepared(row, stage);
        return new Extraction(exchange(attempt, owner, leaseSeconds, stage, exchange), false);
    }

    private static void requirePrepared(JsonNode row, AssessmentFailure.Stage stage) {
        if (!"PREPARED".equals(row.path("transport_status").asString())) {
            throw new AssessmentFailure(stage, AssessmentFailure.Kind.PLAN_NOT_READY,
                "Recorded CALL requires result read, review or recovery");
        }
    }

    private <T> T exchange(LlmLedgerCommands.Attempt attempt, String owner, int leaseSeconds,
                           AssessmentFailure.Stage stage, Function<AssessmentWireStore, Validated<T>> exchange) {
        var wire = new AttemptWire(commands.claim(attempt, owner, leaseSeconds), stage);
        Validated<T> output;
        try {
            output = Objects.requireNonNull(exchange.apply(wire));
        } catch (AssessmentFailure failure) {
            try {
                if (wire.received) {
                    commands.validate(wire.claim,LlmLedgerCommands.ValidationStatus.REJECTED,null,null,failure.kind().name());
                } else if (!wire.preparationStarted) {
                    commands.failNotSent(wire.claim,failure.kind().name());
                }
            } catch (RuntimeException recordingFailure) {
                failure.addSuppressed(recordingFailure);
            }
            throw failure;
        }
        if (!wire.received) throw new IllegalStateException("Cannot validate an unrecorded response");
        commands.validate(wire.claim, output.status(), output.result(), output.modelContent(), output.failureKind());
        return output.value();
    }

    /** 같은 고정 시도의 원장 상태(재실행 재사용, 11-11 9.6 후처리 복구 설계 §2-5). */
    public enum StoredState {
        /** 아직 등록되지 않았거나 송신 전·불명 등 — 지금 경로(점유·송신)를 그대로 탄다 */
        NOT_STORED,
        /** 응답을 모두 보관했고 검증까지 끝났다 — 다시 보내지 않고 보관 결과를 쓴다 */
        VALIDATED,
        /** 응답을 모두 보관했고 검증 전이다(후처리 중단) — RECOVERY의 검증 재개로만 끝낸다 */
        AWAITING_VALIDATION
    }

    public record StoredCall(StoredState state, JsonNode row) {
        public StoredCall { Objects.requireNonNull(state); }
    }

    /**
     * 이 시도의 원장 행이 같은 고정 요청의 보관 응답인지 본다. 보관 응답이 있으면 단계·분석·입력 체크섬·실행 구성 체크섬(등록값에 있을 때)이
     * 같아야 하고, 다르면 다른 고정 요청의 응답이라 거절한다(새 입력에 맞춰 받지 않음).
     */
    public StoredCall storedCall(LlmLedgerCommands.Attempt attempt, JsonNode registration, AssessmentFailure.Stage stage) {
        var rowId = commands.findCallRowId(attempt);
        if (rowId.isEmpty()) return new StoredCall(StoredState.NOT_STORED, null);
        JsonNode row = commands.readCall(rowId.get(), attempt);
        boolean complete = "RECEIVED".equals(row.path("transport_status").asString()) && row.path("response_capture_complete").asBoolean()
            && row.path("response_envelope").isString();
        String validation = row.path("validation_status").asString();
        StoredState state = !complete ? StoredState.NOT_STORED
            : "VALIDATED".equals(validation) ? StoredState.VALIDATED
            : "NOT_VALIDATED".equals(validation) ? StoredState.AWAITING_VALIDATION : StoredState.NOT_STORED;
        if (state == StoredState.NOT_STORED) return new StoredCall(state, row);
        boolean same = stage.name().equals(row.path("stage").asString())
            && registration.path("analysisId").asString("").equals(row.path("analysis_id").asString())
            && (!registration.has("inputChecksum") || registration.path("inputChecksum").asString("").equals(row.path("input_checksum").asString()))
            && (!registration.has("manifestChecksum") || registration.path("manifestChecksum").asString("").equals(row.path("manifest_checksum").asString()));
        if (!same) throw new AssessmentFailure(stage, AssessmentFailure.Kind.VALIDATION, "Stored call belongs to a different fixed request");
        return new StoredCall(state, row);
    }

    /** The supplied row ID belongs to the persisted fixed request. Access is rechecked by the SQL reader. */
    public Optional<DocumentExtractionRepository.Saved> readValidatedExtraction(UUID rowId,LlmLedgerCommands.Attempt attempt,
            UUID analysisId,String inputChecksum,String manifestChecksum) {
        return validatedExtraction(commands.readCall(rowId,attempt), attempt, analysisId, inputChecksum, manifestChecksum);
    }

    private Optional<DocumentExtractionRepository.Saved> validatedExtraction(JsonNode row, LlmLedgerCommands.Attempt attempt,
            UUID analysisId, String inputChecksum, String manifestChecksum) {
        if (!analysisId.toString().equals(row.path("analysis_id").asString())
            || !"EXTRACTION".equals(row.path("stage").asString())
            || !inputChecksum.equals(row.path("input_checksum").asString())
            || !manifestChecksum.equals(row.path("manifest_checksum").asString())) {
            throw new IllegalStateException("Stored extraction belongs to a different fixed request");
        }
        if (!"RECEIVED".equals(row.path("transport_status").asString())
            || !"VALIDATED".equals(row.path("validation_status").asString())
            || !row.path("response_capture_complete").asBoolean()) return Optional.empty();
        var response=json.treeToValue(row.path("validated_result_json"),DocumentExtractionResponse.class);
        if (response==null || !attempt.requestId().equals(response.requestId())) {
            throw new IllegalStateException("Stored extraction response identity differs");
        }
        return Optional.of(new DocumentExtractionRepository.Saved(response,inputChecksum,manifestChecksum));
    }

    private final class AttemptWire implements AssessmentWireStore {
        private final LlmLedgerCommands.Claim claim;
        private final AssessmentFailure.Stage stage;
        private boolean preparationStarted;
        private boolean prepared;
        private boolean receptionStarted;
        private boolean received;

        private AttemptWire(LlmLedgerCommands.Claim claim, AssessmentFailure.Stage stage) {
            this.claim = claim;
            this.stage = stage;
        }

        @Override public void beforeSend(UUID requestId, String exactBody, String sha256) {
            requireIdentity(requestId);
            if (preparationStarted) throw new IllegalStateException("This attempt was already prepared for dispatch");
            byte[] bytes = exactBody.getBytes(StandardCharsets.UTF_8);
            if (!RequestHasher.sha256(bytes).equals(sha256)) throw new IllegalArgumentException("Wire request digest mismatch");
            preparationStarted = true;
            commands.prepareSend(claim, bytes);
            prepared = true;
        }

        @Override public void received(UUID requestId, int status, String body) {
            throw new IllegalStateException("Ledger capture requires the original response bytes");
        }

        @Override public void receivedBytes(UUID requestId, int status, byte[] body) {
            requireIdentity(requestId);
            if (!prepared || receptionStarted) throw new IllegalStateException("Attempt has no pending response");
            receptionStarted = true;
            boolean complete = body.length <= responseMaxBytes;
            commands.receive(claim, complete ? body : Arrays.copyOf(body, responseMaxBytes), complete, body.length);
            if (!complete) throw new AssessmentFailure(stage, AssessmentFailure.Kind.TRUNCATED, "Response exceeds the capture budget");
            received = true;
        }

        private void requireIdentity(UUID requestId) {
            if (!claim.attempt().requestId().equals(requestId)) throw new IllegalArgumentException("Wire request identity mismatch");
        }
    }
}
