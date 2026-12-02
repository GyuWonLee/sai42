package a509.sai42.analysis.api;

import java.time.Instant;
import java.util.List;

/**
 * 정정 공고 관측 신호. 게시 중인 결과는 그대로 두고 "정정 전 공고 기준"임을 알린다.
 * 정정 전후 값은 주지 않는다. 표시 전용 변경(원문 링크·기관 이름만)만 있으면 신호가 없다(null).
 *
 * @param order         정정 공고 차수(정정 DRAFT의 원천 공고 차수, 예 "002"). 알 수 없으면 null
 * @param detectedAt    BE3가 정정을 관측한 시각
 * @param changedFields 바뀐 항목 코드(BE2 정정 비교 항목 ID, 첨부는 {@code documents}). FE가 화면 이름으로 바꾸고 모르는 코드는 "기타 항목".
 *                      기준 버전이 달라 비교하지 못했으면 빈 목록
 */
public record PendingNoticeCorrection(String order, Instant detectedAt, List<String> changedFields) {
	public PendingNoticeCorrection {
		changedFields = List.copyOf(changedFields);
	}
}
