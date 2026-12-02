package a509.sai42.notice.structuring;

import java.util.Map;

/**
 * 시험 전용 다리: 다른 패키지의 시험(BE3 종단 시험)이 02-final 예시를 바꾼 뒤 AI처럼 결과 ID·내용 지문을 다시 계산한다.
 * BE2 검증기의 계산을 그대로 부르며 값을 만들지 않는다.
 */
public final class PostprocessResponseIdentity {

	private PostprocessResponseIdentity() {
	}

	/** 응답의 {@code resultId}·{@code resultContentSha256}을 이 응답 내용으로 다시 채운다. */
	public static void reseal(Map<String, Object> response) {
		response.put("resultId", PostprocessResponseValidator.resultId(response).toString());
		response.put("resultContentSha256", PostprocessResponseValidator.contentSha256(response));
	}
}
