package a509.sai42.company.profile.sync;

import java.time.Instant;
import java.time.LocalDate;

import a509.sai42.company.profile.collect.SourceRecords;

/**
 * 출처·도메인을 오늘 다시 수집할지 정한다(DB 없음). 기준은 그 도메인의 마지막 성공 수집 완료 시각이다.
 * <ul>
 *   <li>성공한 적이 없으면 수집한다</li>
 *   <li>국민연금 사업장(NPS/WORKPLACE): 오늘이 npsDay 이후이고 마지막 성공이 이번 달 npsDay 0시(KST)보다 앞이면 수집한다.
 *       자료가 매월 15일 이후 공개되므로 그 전에는 다시 받지 않는다</li>
 *   <li>그 밖: 마지막 성공 뒤 주기(일)가 지났으면 수집한다. 주기가 없는 도메인은 정기 갱신하지 않는다</li>
 * </ul>
 */
final class ProfileRefreshPlanner {

	static final String NPS_WORKPLACE = "NPS/WORKPLACE";

	private ProfileRefreshPlanner() {
	}

	/**
	 * @param key         "출처/도메인"
	 * @param lastSuccess 마지막 성공 수집 완료 시각. 없으면 null
	 * @param today       오늘(KST)
	 */
	static boolean due(String key, Instant lastSuccess, LocalDate today, ProfileRefreshProperties properties) {
		if (NPS_WORKPLACE.equals(key)) {
			LocalDate publishedFrom = today.withDayOfMonth(Math.min(properties.npsDay(), today.lengthOfMonth()));
			return !today.isBefore(publishedFrom) && (lastSuccess == null
				|| lastSuccess.isBefore(publishedFrom.atStartOfDay(SourceRecords.KST).toInstant()));
		}
		Integer days = properties.intervalDays().get(key);
		if (days == null) {
			return false;
		}
		// 날짜(KST)로 센다: 1일에 성공했고 주기 7일이면 8일부터 수집
		return lastSuccess == null || !LocalDate.ofInstant(lastSuccess, SourceRecords.KST).plusDays(days).isAfter(today);
	}
}
