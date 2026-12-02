package a509.sai42.analysis.llm.client;

import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

import tools.jackson.databind.JsonNode;

import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.llm.api.ChatCompletionGateway;
import a509.sai42.analysis.llm.api.RecordedChatCalls;
import a509.sai42.analysis.llm.persistence.LedgerCallAdapter;
import a509.sai42.analysis.llm.persistence.LlmLedgerCommands;

/**
 * 분석 시도 하나의 분류·채점 원장 경로(11-11). 운영 {@code Bindings}가 분석마다 단계별 고정 등록값(시도 번호·등록 JSON)을
 * 넣어 만든다. 등록값이 없는 단계는 보내지 않고 실패한다(유료 호출 전).
 * 실제 송신은 {@link GmsChatCompletionClient#completeRecorded}가 하고, 원장 기록은 {@link LedgerCallAdapter}가 한다.
 */
public final class LedgerRecordedChatCalls implements RecordedChatCalls {

	/** 단계 하나의 고정 등록값. 같은 분석·단계·입력·실행 구성이면 같은 값이어야 한다(원장이 대조). */
	public record Call(LlmLedgerCommands.Attempt attempt, JsonNode registration) {
		public Call {
			Objects.requireNonNull(attempt);
			Objects.requireNonNull(registration);
		}
	}

	private final GmsChatCompletionClient client;
	private final LedgerCallAdapter ledger;
	private final String owner;
	private final int leaseSeconds;
	private final Map<AssessmentFailure.Stage, Call> calls;
	private final Resolver resolver;

	/** 호출 시점의 고정 범위로 이 호출의 원장 CALL(시도·등록값)을 정한다(운영 경로, 11-11). */
	@FunctionalInterface
	public interface Resolver {
		Call resolve(ChatCompletionGateway.ChatRequest request, CallScope scope);
	}

	public LedgerRecordedChatCalls(GmsChatCompletionClient client, LedgerCallAdapter ledger, String owner, int leaseSeconds,
		Map<AssessmentFailure.Stage, Call> calls) {
		this(client, ledger, owner, leaseSeconds, calls, null);
	}

	/** 등록값을 미리 알 수 없는 운영 경로: 호출마다 {@code resolver}가 범위로 등록값을 만든다. */
	public LedgerRecordedChatCalls(GmsChatCompletionClient client, LedgerCallAdapter ledger, String owner, int leaseSeconds,
		Resolver resolver) {
		this(client, ledger, owner, leaseSeconds, Map.of(), Objects.requireNonNull(resolver));
	}

	private LedgerRecordedChatCalls(GmsChatCompletionClient client, LedgerCallAdapter ledger, String owner, int leaseSeconds,
		Map<AssessmentFailure.Stage, Call> calls, Resolver resolver) {
		this.client = Objects.requireNonNull(client);
		this.ledger = Objects.requireNonNull(ledger);
		if (owner == null || owner.isBlank()) throw new IllegalArgumentException("owner");
		if (leaseSeconds < 30 || leaseSeconds > 3600) throw new IllegalArgumentException("Ledger lease outside 30..3600 seconds");
		this.owner = owner;
		this.leaseSeconds = leaseSeconds;
		this.calls = new EnumMap<>(AssessmentFailure.Stage.class);
		this.calls.putAll(calls);
		this.resolver = resolver;
	}

	@Override
	public <T> T complete(ChatCompletionGateway.ChatRequest request, CallScope scope,
		Function<ChatCompletionGateway.Completion, Recorded<T>> validator) {
		if (resolver == null) return complete(request, validator);
		Objects.requireNonNull(scope);
		var call = resolver.resolve(request, scope);
		if (call == null || !call.attempt().requestId().equals(request.requestId())) {
			throw new AssessmentFailure(request.stage(), AssessmentFailure.Kind.VALIDATION, "Resolved ledger CALL does not match the request");
		}
		return send(request, call, validator);
	}

	@Override
	public <T> T complete(ChatCompletionGateway.ChatRequest request,
		Function<ChatCompletionGateway.Completion, Recorded<T>> validator) {
		Objects.requireNonNull(validator);
		var call = calls.get(request.stage());
		if (call == null) {
			throw new AssessmentFailure(request.stage(), AssessmentFailure.Kind.VALIDATION, "No registered ledger CALL for this stage");
		}
		return send(request, call, validator);
	}

	private <T> T send(ChatCompletionGateway.ChatRequest request, Call call,
		Function<ChatCompletionGateway.Completion, Recorded<T>> validator) {
		Objects.requireNonNull(validator);
		return client.completeRecorded(request, ledger, call.attempt(), call.registration(), owner, leaseSeconds, completion -> {
			var recorded = validator.apply(completion);
			return new LedgerCallAdapter.Validated<>(recorded.value(), status(recorded.status()), recorded.result(),
				recorded.modelContent(), recorded.failureKind());
		});
	}

	static LlmLedgerCommands.ValidationStatus status(Status status) {
		return switch (status) {
			case VALIDATED -> LlmLedgerCommands.ValidationStatus.VALIDATED;
			case REVIEW_REQUIRED -> LlmLedgerCommands.ValidationStatus.REVIEW_REQUIRED;
			case REJECTED -> LlmLedgerCommands.ValidationStatus.REJECTED;
		};
	}
}
