package a509.sai42.analysis.llm.persistence;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.analysis.llm.api.AssessmentExecutionManifest;
import a509.sai42.analysis.llm.api.CanonicalHashing;
import a509.sai42.analysis.llm.api.ScoringPlan;
import a509.sai42.common.idempotency.RequestHasher;

/** Internal worker commands for the existing ledger functions. Construct with the worker datasource. */
public final class LlmLedgerCommands {
    private final JdbcTemplate jdbc;
    private final JsonMapper json = new JsonMapper();

    public LlmLedgerCommands(JdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc);
    }

    public UUID registerPlan(ScoringPlan plan, AssessmentExecutionManifest manifest) {
        if (!Objects.equals(plan.computeHash(), plan.planHash()) || !manifest.checksum().equals(plan.manifestChecksum())) {
            throw new IllegalArgumentException("Plan is not sealed for the specified manifest");
        }
        String manifestText = CanonicalHashing.canonicalJson(manifest);
        return jdbc.queryForObject("SELECT sp_be3_llm_register_plan(?::uuid,?::jsonb,?,?::jsonb,?)",
            UUID.class, plan.analysisId(), CanonicalHashing.canonicalJson(plan), plan.canonicalTextForHash(), manifestText, manifestText);
    }

    public ScoringPlan readPlan(UUID rowId, UUID analysisId, String inputHash, AssessmentExecutionManifest manifest) {
        JsonNode row = json.readTree(jdbc.queryForObject("SELECT sp_be3_llm_read_plan(?::uuid)::text", String.class, rowId));
        ScoringPlan plan = json.treeToValue(row.path("plan_json"), ScoringPlan.class);
        if (!analysisId.equals(plan.analysisId()) || !inputHash.equals(plan.inputHash())
            || !manifest.checksum().equals(plan.manifestChecksum())
            || !plan.computeHash().equals(plan.planHash())
            || !plan.canonicalTextForHash().equals(row.path("plan_canonical_text").asString())
            || !CanonicalHashing.canonicalJson(manifest).equals(row.path("manifest_canonical_text").asString())) {
            throw new IllegalStateException("Stored plan does not match fixed execution");
        }
        return plan;
    }

    public record Attempt(UUID requestId, int number) {
        public Attempt {
            Objects.requireNonNull(requestId);
            if (number < 1) throw new IllegalArgumentException("Invalid attempt number");
        }
    }

    public record Claim(Attempt attempt, UUID token, long fence) {
        public Claim {
            Objects.requireNonNull(attempt);
            Objects.requireNonNull(token);
            if (fence < 1) throw new IllegalArgumentException("Invalid fencing sequence");
        }
    }

    public UUID registerCall(Attempt attempt, JsonNode fixedRegistration) {
        return transition(attempt, "REGISTER", fixedRegistration);
    }

    public Claim claim(Attempt attempt, String owner, int leaseSeconds) {
        return acquire(attempt, owner, leaseSeconds, "CLAIM", "CLAIMED");
    }

    public Claim resumeValidation(Attempt attempt, String owner, int leaseSeconds) {
        return acquire(attempt, owner, leaseSeconds, "RESUME_VALIDATION", "RECEIVED");
    }

    private Claim acquire(Attempt attempt,String owner,int leaseSeconds,String operation,String expectedStatus) {
        UUID token = UUID.randomUUID();
        UUID rowId = transition(attempt, operation, Map.of("claimOwner", owner, "claimToken", token, "leaseSeconds", leaseSeconds));
        JsonNode row = readCall(rowId,attempt);
        if (!token.toString().equals(row.path("claim_token").asString()) || !expectedStatus.equals(row.path("transport_status").asString())) {
            throw new IllegalStateException("LLM claim ownership changed");
        }
        return new Claim(attempt, token, row.path("fencing_seq").asLong());
    }

    /** 이 시도의 원장 CALL 행 ID. 아직 등록되지 않았으면 empty(재실행 재사용 확인용, 11-11). */
    public java.util.Optional<UUID> findCallRowId(Attempt attempt) {
        var ids = jdbc.queryForList("SELECT id FROM analysis_llm_ledger WHERE kind='CALL' AND request_id=? AND attempt_no=?",
            UUID.class, attempt.requestId(), attempt.number());
        if (ids.size() > 1) throw new IllegalStateException("Unknown LLM attempt");
        return ids.stream().findFirst();
    }

    /** 이 시도의 원장 CALL 행 ID(실행 역할에 허용된 식별 칸만 읽음). 없으면 예외. */
    public UUID callRowId(Attempt attempt) {
        var ids = jdbc.queryForList("SELECT id FROM analysis_llm_ledger WHERE kind='CALL' AND request_id=? AND attempt_no=?",
            UUID.class, attempt.requestId(), attempt.number());
        if (ids.size() != 1) throw new IllegalStateException("Unknown LLM attempt");
        return ids.getFirst();
    }

    /** Owner-side read through SQL that checks current scope and artifact access. */
    public JsonNode readCall(UUID rowId,Attempt attempt) {
        JsonNode row=json.readTree(jdbc.queryForObject("SELECT sp_be3_llm_read_call(?::uuid)::text",String.class,rowId));
        if (!attempt.requestId().toString().equals(row.path("request_id").asString())
            || attempt.number()!=row.path("attempt_no").asInt()) {
            throw new IllegalStateException("Stored LLM attempt identity differs");
        }
        return row;
    }

    /** Recovery role only. This transition never claims or sends another paid request. */
    public void markUnknown(Attempt attempt) {
        transition(attempt,"MARK_UNKNOWN",Map.of());
    }

    /** With an autocommit datasource this returns only after DISPATCHING and the exact bytes are committed. */
    public void prepareSend(Claim claim, byte[] exactBody) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Commit send preparation before calling the provider");
        }
        String payload = json.writeValueAsString(Map.of("claimToken", claim.token(), "fencingSeq", claim.fence(),
            "requestBodyBase64", Base64.getEncoder().encodeToString(exactBody), "requestSha256", RequestHasher.sha256(exactBody)));
        jdbc.execute((ConnectionCallback<Void>) connection -> {
            if (!connection.getAutoCommit()) {
                throw new IllegalStateException("Send preparation requires an autocommit worker connection");
            }
            try (var statement = connection.prepareStatement("SELECT sp_be3_llm_record_call(?::uuid,?,?,?::jsonb)")) {
                statement.setObject(1, claim.attempt().requestId());
                statement.setInt(2, claim.attempt().number());
                statement.setString(3, "PREPARE_SEND");
                statement.setString(4, payload);
                statement.execute();
            }
            return null;
        });
    }

    public void receive(Claim claim, byte[] capturedBody, boolean complete, long observedBytes) {
        transition(claim.attempt(), "RECEIVE", Map.of("claimToken", claim.token(), "fencingSeq", claim.fence(),
            "responseBodyBase64", Base64.getEncoder().encodeToString(capturedBody),
            "captureComplete", complete, "observedBytes", observedBytes));
    }

    public enum ValidationStatus { VALIDATED, REVIEW_REQUIRED, REJECTED }

    public void validate(Claim claim, ValidationStatus status, JsonNode result, String modelContent, String failureKind) {
        Objects.requireNonNull(status);
        if (status == ValidationStatus.VALIDATED && (result == null || !result.isObject())) {
            throw new IllegalArgumentException("Validated outcome requires an object result");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("claimToken", claim.token());
        payload.put("fencingSeq", claim.fence());
        payload.put("validationStatus", status.name());
        if (result != null) payload.put("result", result);
        if (modelContent != null) payload.put("modelContent", modelContent);
        if (failureKind != null) payload.put("failureKind", failureKind);
        transition(claim.attempt(), "VALIDATE", payload);
    }

    public void failNotSent(Claim claim, String failureKind) {
        transition(claim.attempt(), "FAIL_NOT_SENT", Map.of("claimToken", claim.token(),
            "fencingSeq", claim.fence(), "failureKind", failureKind));
    }

    public void receiveNotStored(Claim claim, String providerRequestId, Long observedBytes) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("claimToken", claim.token());
        payload.put("fencingSeq", claim.fence());
        if (providerRequestId != null) payload.put("providerRequestId", providerRequestId);
        if (observedBytes != null) payload.put("observedBytes", observedBytes);
        transition(claim.attempt(), "RECEIVE_NOT_STORED", payload);
    }

    private UUID transition(Attempt attempt, String transition, Object payload) {
        return jdbc.queryForObject("SELECT sp_be3_llm_record_call(?::uuid,?,?,?::jsonb)", UUID.class,
            attempt.requestId(), attempt.number(), transition, json.writeValueAsString(payload));
    }
}
