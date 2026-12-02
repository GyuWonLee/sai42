package a509.sai42.recommendation.dto.response;

import java.util.List;

/**
 * 추천 목록(8.1) 응답의 data. cursor 목록 형식({@code items}, {@code nextCursor}, {@code hasNext})에 회사 단위 진행 상태를 더한다
 * (FE 11-10 결정: 가입 직후 빈 목록의 원인을 같은 응답으로 구분한다).
 */
public record RecommendationPageResponse(List<RecommendationCardResponse> items, String nextCursor, boolean hasNext,
	AnalysisState analysisState) {

	public RecommendationPageResponse {
		items = List.copyOf(items);
		if (analysisState == null) throw new IllegalArgumentException("analysisState");
	}

	/**
	 * 이 회사·근거 범위의 분석 진행 상태. 목록 필터·커서와 무관하게 항상 같은 기준으로 센다.
	 *
	 * @param queued             대기 중인 분석 수. 대상 공고가 아직 정해지지 않은 대기 접수도 1건으로 센다
	 * @param processing         실행 중인 분석 수
	 * @param interestConfigured 추천 대상이 되는 관심 분야(기술 분야)가 설정돼 있는지. false면 목록은 항상 비어 있다
	 */
	public record AnalysisState(int queued, int processing, boolean interestConfigured) {
		public AnalysisState {
			if (queued < 0 || processing < 0) throw new IllegalArgumentException("Negative analysis count");
		}
	}
}
