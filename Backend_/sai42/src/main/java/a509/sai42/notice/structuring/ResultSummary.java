package a509.sai42.notice.structuring;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import tools.jackson.databind.JsonNode;

/**
 * AI 구조화 FINAL 응답의 {@code summary}(공고 한 줄 요약, ERD 162 {@code notice_result_summary}). R과 1:1로 저장하고 봉인 해시(v3)에 넣는다.
 *
 * <ul>
 *   <li>status: AI 값 그대로(AI_DRAFT·INVALID·NOT_GENERATED·NOT_EXECUTED·FAILED).</li>
 *   <li>text: AI_DRAFT일 때만, 앞뒤 공백을 뺀 문장. 비었거나 AI 계약(100자 이내, 글자 수)을 넘으면 문장을 남기지 않는다(상태는 그대로).
 *       요약 문제로 R 저장·공고를 막지 않는다(명세: 요약 실패로 공고를 자동 차단하지 않음). 줄바꿈은 그대로 남기고 공개 여부는 조회가 정한다.</li>
 *   <li>sourceUnitKeys: AI 원문(근거 추적). humanReview: AI 값(없으면 응답 최상위 humanReview, 그것도 없으면 UNKNOWN).</li>
 *   <li>NUL 문자(U+0000)가 든 값은 쓰지 않는다(PG text·jsonb가 받지 않아 R 저장 트랜잭션 전체가 실패하므로). 상태에 있으면 요약 없음,
 *       문장에 있으면 문장 없음, 근거 키는 그 키만 뺀다.</li>
 * </ul>
 */
public record ResultSummary(String status, String text, List<String> sourceUnitKeys, String humanReview) {

	/** AI 계약: summary.text 앞뒤 공백 제거 뒤 100자 이내(글자 수, AI 11-11). */
	public static final int MAX_TEXT_LENGTH = 100;
	public static final String AI_DRAFT = "AI_DRAFT";

	/** 응답에 summary 객체가 없거나 status가 없으면 null(요약 없는 R). */
	public static ResultSummary from(JsonNode response) {
		JsonNode summary = response == null ? null : response.path("summary");
		if (summary == null || !summary.isObject()) {
			return null;
		}
		String status = text(summary.path("status"));
		if (status == null) {
			return null;
		}
		String text = null;
		if (AI_DRAFT.equals(status)) {
			String raw = text(summary.path("text"));
			String trimmed = raw == null ? null : raw.strip();
			if (trimmed != null && !trimmed.isEmpty() && trimmed.codePointCount(0, trimmed.length()) <= MAX_TEXT_LENGTH) {
				text = trimmed;
			}
		}
		List<String> keys = new ArrayList<>();
		if (summary.path("sourceUnitKeys").isArray()) {
			for (JsonNode key : summary.path("sourceUnitKeys")) {
				if (key.isString() && key.asString().indexOf('\u0000') < 0) {
					keys.add(key.asString());
				}
			}
		}
		String review = text(summary.path("humanReview"));
		if (review == null) {
			review = text(response.path("humanReview"));
		}
		return new ResultSummary(status, text, List.copyOf(keys), review == null ? "UNKNOWN" : review);
	}

	/** 봉인 해시 envelope에 넣는 값(키 고정). */
	Map<String, Object> sealValue() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("status", status);
		m.put("text", text);
		m.put("sourceUnitKeys", sourceUnitKeys);
		m.put("humanReview", humanReview);
		return m;
	}

	private static String text(JsonNode node) {
		return node != null && node.isString() && !node.asString().isBlank() && node.asString().indexOf('\u0000') < 0
			? node.asString() : null;
	}
}
