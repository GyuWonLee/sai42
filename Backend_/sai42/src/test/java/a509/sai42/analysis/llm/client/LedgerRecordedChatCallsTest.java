package a509.sai42.analysis.llm.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.llm.api.ChatCompletionGateway;
import a509.sai42.analysis.llm.api.RecordedChatCalls;
import a509.sai42.analysis.llm.persistence.LedgerCallAdapter;
import a509.sai42.analysis.llm.persistence.LedgerOnlyWireStore;
import a509.sai42.analysis.llm.persistence.LlmLedgerCommands;

/** 원장 경로(11-11): 단계별 고정 등록값으로만 보내고, 등록값이 없으면 보내기 전에 멈춘다. 원장 밖 직접 호출은 송신 전에 거절한다. */
class LedgerRecordedChatCallsTest {

	final GmsChatCompletionClient client = mock(GmsChatCompletionClient.class);
	final LedgerCallAdapter ledger = mock(LedgerCallAdapter.class);
	final ChatCompletionGateway.ChatRequest scoring = new ChatCompletionGateway.ChatRequest(AssessmentFailure.Stage.SCORING, UUID.randomUUID(),
		"model", "system", "user", "scoring-response-v2", 100);

	@Test
	void 등록값이_있는_단계만_원장_경로로_보내고_검증_상태를_원장_상태로_옮긴다() {
		var attempt = new LlmLedgerCommands.Attempt(scoring.requestId(), 1);
		var registration = new JsonMapper().createObjectNode().put("stage", "SCORING");
		var calls = new LedgerRecordedChatCalls(client, ledger, "worker-a", 120,
			Map.of(AssessmentFailure.Stage.SCORING, new LedgerRecordedChatCalls.Call(attempt, registration)));
		when(client.completeRecorded(eq(scoring), eq(ledger), eq(attempt), eq(registration), eq("worker-a"), eq(120), any()))
			.thenAnswer(invocation -> {
				Function<ChatCompletionGateway.Completion, LedgerCallAdapter.Validated<String>> validator = invocation.getArgument(6);
				var validated = validator.apply(new ChatCompletionGateway.Completion("{}", "stop", "model", 1, 1, "a".repeat(64), "req"));
				assertThat(validated.status()).isEqualTo(LlmLedgerCommands.ValidationStatus.REJECTED);
				assertThat(validated.failureKind()).isEqualTo("VALIDATION");
				return validated.value();
			});
		String value = calls.complete(scoring, completion -> new RecordedChatCalls.Recorded<>("kept", RecordedChatCalls.Status.REJECTED, null,
			completion.text(), "VALIDATION"));
		assertThat(value).isEqualTo("kept");
	}

	/** 11-11 운영 경로: 등록값은 호출 시점 범위로 정하고, 다른 요청 ID의 CALL이 나오면 보내지 않는다. */
	@Test
	void 운영_경로는_호출_범위로_등록값을_정하고_다른_요청의_CALL은_막는다() {
		var attempt = new LlmLedgerCommands.Attempt(scoring.requestId(), 1);
		var registration = new JsonMapper().createObjectNode().put("stage", "SCORING");
		var scope = new RecordedChatCalls.CallScope(UUID.randomUUID(), "e".repeat(64), a509.sai42.analysis.llm.AssessmentFixtures.manifest(),
			java.util.List.of(), UUID.randomUUID());
		var seen = new java.util.ArrayList<RecordedChatCalls.CallScope>();
		var calls = new LedgerRecordedChatCalls(client, ledger, "worker-a", 120, (request, given) -> {
			seen.add(given);
			return new LedgerRecordedChatCalls.Call(attempt, registration);
		});
		when(client.completeRecorded(eq(scoring), eq(ledger), eq(attempt), eq(registration), eq("worker-a"), eq(120), any())).thenReturn("sent");
		assertThat((String) calls.complete(scoring, scope, completion -> null)).isEqualTo("sent");
		assertThat(seen).containsExactly(scope);
		var foreign = new LedgerRecordedChatCalls(client, ledger, "worker-a", 120,
			(request, given) -> new LedgerRecordedChatCalls.Call(new LlmLedgerCommands.Attempt(UUID.randomUUID(), 1), registration));
		assertThatThrownBy(() -> foreign.complete(scoring, scope, completion -> null)).hasMessageContaining("does not match the request");
	}

	@Test
	void 등록값이_없는_단계는_보내기_전에_멈춘다() {
		var calls = new LedgerRecordedChatCalls(client, ledger, "worker-a", 120, Map.of());
		assertThatThrownBy(() -> calls.complete(scoring, completion -> null)).isInstanceOf(AssessmentFailure.class)
			.hasMessageContaining("No registered ledger CALL");
		verifyNoInteractions(client, ledger);
	}

	@Test
	void 원장_밖_직접_호출은_송신_전에_거절한다() {
		var store = new LedgerOnlyWireStore();
		assertThatThrownBy(() -> store.beforeSend(UUID.randomUUID(), "{}", "a".repeat(64))).hasMessageContaining("BE3 LLM ledger");
		assertThatThrownBy(() -> store.received(UUID.randomUUID(), 200, "{}")).hasMessageContaining("BE3 LLM ledger");
	}

	@Test
	void 검증_결과가_없는_VALIDATED는_만들_수_없다() {
		assertThatThrownBy(() -> new RecordedChatCalls.Recorded<>("x", RecordedChatCalls.Status.VALIDATED, null, null, null))
			.isInstanceOf(IllegalArgumentException.class);
	}
}
