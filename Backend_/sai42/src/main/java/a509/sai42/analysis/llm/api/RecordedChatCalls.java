package a509.sai42.analysis.llm.api;

import java.util.Objects;
import java.util.function.Function;

import tools.jackson.databind.JsonNode;

/**
 * 분석 시도 하나의 분류·채점 호출을 LLM 원장 CALL로 보내는 경로(11-11). 운영 {@code Bindings}가 분석마다 만들어
 * {@code LlmAssessmentService.Request}에 넣는다. 이 경로가 있으면 분류·채점은 원장을 거쳐서만 나간다:
 * 같은 시도의 재송신 없음, UNKNOWN 자동 재송신 없음, 받은 응답은 검증 전에 원장에 보관, 늦은 재기록 차단.
 * <p>
 * {@code validator}는 원장에 응답이 보관된 뒤 같은 점유 안에서 돈다. 반환한 {@link Recorded#result()}가 원장의
 * 검증 결과(분류: {@code classificationRequestId}·{@code inputHash}, 채점: 고정 계획과 대조되는 점수 JSON)가 된다.
 */
public interface RecordedChatCalls {

	<T> T complete(ChatCompletionGateway.ChatRequest request, Function<ChatCompletionGateway.Completion, Recorded<T>> validator);

	/**
	 * 원장 등록에 필요한 이 호출의 고정 범위와 함께 보낸다(11-11). 분류·채점의 실행 구성(추출 결과를 묶은 하위 구성)과 입력은 추출 뒤에야
	 * 정해지므로, 운영 경로는 이 값으로 그때 원장 등록값을 만든다. 범위가 필요 없는 구현은 기본 메서드를 그대로 쓴다.
	 */
	default <T> T complete(ChatCompletionGateway.ChatRequest request, CallScope scope,
		Function<ChatCompletionGateway.Completion, Recorded<T>> validator) {
		return complete(request, validator);
	}

	/**
	 * @param inputChecksum 이 호출 입력의 체크섬(같은 요청 ID의 재등록은 같은 값이어야 함)
	 * @param manifest      이 호출의 실행 구성(원장에 본문·체크섬으로 남는다)
	 * @param evidence      이 호출에 실은 근거 참조(원장이 지금 쓸 수 있는지 다시 확인)
	 * @param planId        채점이면 고정 계획 ID, 아니면 null
	 */
	record CallScope(java.util.UUID analysisId, String inputChecksum, AssessmentExecutionManifest manifest,
		java.util.Collection<EvidenceRef> evidence, java.util.UUID planId) {
		public CallScope {
			Objects.requireNonNull(analysisId);
			Objects.requireNonNull(manifest);
			if (inputChecksum == null || !inputChecksum.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("inputChecksum");
			evidence = java.util.List.copyOf(new java.util.TreeSet<>(evidence));
		}
	}

	enum Status { VALIDATED, REVIEW_REQUIRED, REJECTED }

	/** @param failureKind REJECTED일 때 실패 종류. 그 밖에는 null */
	record Recorded<T>(T value, Status status, JsonNode result, String modelContent, String failureKind) {
		public Recorded {
			Objects.requireNonNull(status);
			if (status == Status.VALIDATED && (result == null || !result.isObject())) {
				throw new IllegalArgumentException("A validated call needs a result object");
			}
		}
	}

	/** 공급자가 만든 요청과 그 프롬프트 버전. 응답 해석 때 같은 값을 다시 쓴다. */
	record Prepared(ChatCompletionGateway.ChatRequest request, String promptVersion) {
		public Prepared {
			Objects.requireNonNull(request);
			if (promptVersion == null || promptVersion.isBlank()) throw new IllegalArgumentException("promptVersion");
		}
	}
}
