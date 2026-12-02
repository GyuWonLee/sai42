package a509.sai42.company.profile.sync;

import java.util.HashMap;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 공개 정보 정기 갱신 설정.
 *
 * 켜기·끄기(enabled)와 시각(cron·zone)은 ProfileRefreshScheduler가 설정에서 바로 읽는다(local·test는 끔).
 *
 * @param maxCompanies 한 번에 수집을 시작할 기업 수 상한(주기가 된 기업만 센다, 마지막 성공이 오래된 기업부터)
 * @param intervalDays "출처/도메인" → 마지막 성공 뒤 다시 수집할 날 수. 없는 도메인(국민연금 등)은 일수로 갱신하지 않는다
 * @param npsDay       국민연금 사업장은 매월 이 날짜 이후 1회(공식 "매월 15일 이후" + 이틀 여유)
 */
@ConfigurationProperties(prefix = "sai42.profile-refresh")
public record ProfileRefreshProperties(int maxCompanies, Map<String, Integer> intervalDays, int npsDay) {

	static final Map<String, Integer> DEFAULT_INTERVAL_DAYS = Map.of(
		"NTS/BUSINESS_STATUS", 7, "G2B/SANCTION", 7,
		"G2B/AWARD", 30, "NTIS/PROJECT", 30, "KIPRIS/PATENT", 30,
		"G2B/VENDOR", 90, "FSC/CORP_OUTLINE", 90);

	public ProfileRefreshProperties {
		maxCompanies = maxCompanies <= 0 ? 200 : maxCompanies;
		Map<String, Integer> merged = new HashMap<>(DEFAULT_INTERVAL_DAYS);
		if (intervalDays != null) {
			merged.putAll(intervalDays);
		}
		intervalDays = Map.copyOf(merged);
		npsDay = npsDay <= 0 ? 17 : npsDay;
	}
}
