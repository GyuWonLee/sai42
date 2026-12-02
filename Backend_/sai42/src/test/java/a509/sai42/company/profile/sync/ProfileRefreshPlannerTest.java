package a509.sai42.company.profile.sync;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;

import org.junit.jupiter.api.Test;

import a509.sai42.company.profile.collect.SourceRecords;

/**
 * 정기 갱신 주기 판단.
 */
class ProfileRefreshPlannerTest {

	private static final ProfileRefreshProperties PROPERTIES = new ProfileRefreshProperties(0, null, 0);

	@Test
	void 기본_주기는_국세청_제재_7일_실적_NTIS_KIPRIS_30일_업체_금융위_90일이다() {
		assertThat(PROPERTIES.intervalDays()).containsEntry("NTS/BUSINESS_STATUS", 7).containsEntry("G2B/SANCTION", 7)
			.containsEntry("G2B/AWARD", 30).containsEntry("NTIS/PROJECT", 30).containsEntry("KIPRIS/PATENT", 30)
			.containsEntry("G2B/VENDOR", 90).containsEntry("FSC/CORP_OUTLINE", 90)
			.doesNotContainKey("NPS/WORKPLACE");
		assertThat(PROPERTIES.maxCompanies()).isEqualTo(200);
		assertThat(PROPERTIES.npsDay()).isEqualTo(17);
	}

	@Test
	void 주기는_KST_날짜로_세고_주기가_된_날부터_수집한다() {
		Instant successOnFirst = kst(2026, 11, 1, 23, 50);

		assertThat(due("NTS/BUSINESS_STATUS", successOnFirst, LocalDate.of(2026, 11, 7))).isFalse();
		assertThat(due("NTS/BUSINESS_STATUS", successOnFirst, LocalDate.of(2026, 11, 8))).isTrue();
		assertThat(due("G2B/VENDOR", successOnFirst, LocalDate.of(2027, 1, 29))).isFalse();
		assertThat(due("G2B/VENDOR", successOnFirst, LocalDate.of(2027, 1, 30))).isTrue();
	}

	@Test
	void 성공한_적이_없으면_수집하고_주기가_없는_도메인은_수집하지_않는다() {
		assertThat(due("KIPRIS/PATENT", null, LocalDate.of(2026, 11, 4))).isTrue();
		assertThat(due("DART/FINANCE", null, LocalDate.of(2026, 11, 4))).isFalse();
	}

	@Test
	void 국민연금은_매월_17일_이후_그달_처음_한_번만_수집한다() {
		Instant lastMonth = kst(2026, 10, 20, 4, 0);

		assertThat(due("NPS/WORKPLACE", lastMonth, LocalDate.of(2026, 11, 16))).isFalse();
		assertThat(due("NPS/WORKPLACE", lastMonth, LocalDate.of(2026, 11, 17))).isTrue();
		assertThat(due("NPS/WORKPLACE", kst(2026, 11, 17, 3, 30), LocalDate.of(2026, 11, 18))).isFalse();
		// 17일 전에 받은 자료는 그달 공개분이 아니라서 17일 이후 다시 받는다
		assertThat(due("NPS/WORKPLACE", kst(2026, 11, 16, 23, 0), LocalDate.of(2026, 11, 17))).isTrue();
		assertThat(due("NPS/WORKPLACE", null, LocalDate.of(2026, 11, 5))).isFalse();
		assertThat(due("NPS/WORKPLACE", null, LocalDate.of(2026, 11, 20))).isTrue();
	}

	private static boolean due(String key, Instant lastSuccess, LocalDate today) {
		return ProfileRefreshPlanner.due(key, lastSuccess, today, PROPERTIES);
	}

	private static Instant kst(int year, int month, int day, int hour, int minute) {
		return LocalDateTime.of(year, month, day, hour, minute).atZone(SourceRecords.KST).toInstant();
	}
}
