package a509.sai42.company.profile.collect;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import a509.sai42.company.api.PerformanceRecord.Completeness;
import a509.sai42.company.api.PerformanceRecord.HoldReason;
import a509.sai42.company.api.PerformanceRecord.LinkStatus;
import a509.sai42.company.api.PerformanceRecord.PeriodStatus;
import a509.sai42.company.profile.collect.NtisSeries.Group;
import a509.sai42.company.profile.collect.NtisSeries.Row;
import a509.sai42.integration.ntis.NtisProjectClient.ProjectRecord;

/**
 * 연속 과제 묶기·금액 규칙. 실호출 행은 2026-11-04 포티투마루 응답(29행)에서 과제번호·연도·기간·금액·연결 정보만 옮겼다(제목은 앞부분).
 */
class NtisSeriesTest {

	private static final LocalDate TODAY = LocalDate.of(2026, 11, 4);
	private static final UUID CALL = UUID.randomUUID();

	private static final List<Row> REAL = List.of(
		row("1425122040", "2018", "MRC 기반의 딥", "20181101", "20190531", "2017-11-01 00:00:00.0", "2019-10-31 00:00:00.0", "230000000", "1425114685", "before=1425114685after=1425130821"),
		row("1415184252", "2023", "병원 업무 프로세스의", "20230101", "20231231", "2021-04-01 00:00:00.0", "2024-12-31 00:00:00.0", "922379000", "1415178325", "before=1415178325,1415174107after=2410004726"),
		row("1711094481", "2019", "딥러닝 기반 시맨틱", "20190401", "20191231", "2019-04-01 00:00:00.0", "2020-12-31 00:00:00.0", "400000000", null, "after=1711103380"),
		row("1711159735", "2022", "인공지능 기반 NL2SQL", "20220101", "20221231", "2020-07-01 00:00:00.0", "2022-12-31 00:00:00.0", "250000000", "1711126009", "before=1711126009,1711120142"),
		row("1711120142", "2020", "인공지능 기반 NL2SQL", "20200701", "20201231", "2020-07-01 00:00:00.0", "2022-12-31 00:00:00.0", "125000000", null, "after=1711159735,1711126009"),
		row("1711103380", "2020", "딥러닝 기반 시맨틱", "20200101", "20201231", "2019-04-01 00:00:00.0", "2020-12-31 00:00:00.0", "533334000", "1711094481", "before=1711094481"),
		row("1465034225", "2021", "어르신 대화 맥락", "20210401", "20211231", "2021-04-01 00:00:00.0", "2023-12-31 00:00:00.0", "93500000", null, "after=1465039109,1465037053"),
		row("1415178325", "2022", "병원 업무 프로세스의", "20220101", "20221231", "2021-04-01 00:00:00.0", "2024-12-31 00:00:00.0", "890050000", "1415174107", "before=1415174107after=2410004726,1415184252"),
		row("1711152518", "2022", "AI기반 법률 문서", "20220101", "20221231", "2021-07-01 00:00:00.0", "2023-12-31 00:00:00.0", "750000000", "1711139164", "before=1711139164"),
		row("1465037053", "2022", "어르신 대화 맥락", "20220101", "20221231", "2021-04-01 00:00:00.0", "2023-12-31 00:00:00.0", "129500000", "1465034225", "before=1465034225after=1465039109"),
		row("2410004726", "2024", "병원 업무 프로세스의", "20240101", "20241231", "2021-04-01 00:00:00.0", "2024-12-31 00:00:00.0", "1001410000", "1415184252", "before=1415184252,1415178325,1415174107"),
		row("2710070185", "2024", "핵심 무기체계 가동률", "20240701", "20241231", "2024-07-01 00:00:00.0", "2026-12-31 00:00:00.0", "1006070000", null, "after=2710094777,2710075036"),
		row("1425135733", "2019", "인공지능 기반 생성요약", "20191001", "20191231", "2019-10-01 00:00:00.0", "2021-09-30 00:00:00.0", "149500000", null, "after=1425138261"),
		row("2710094777", "2026", "핵심 무기체계 가동률", "20260101", "20261231", "2024-07-01 00:00:00.0", "2026-12-31 00:00:00.0", "1411400000", "2710075036", "before=2710075036,2710070185"),
		row("1711139164", "2021", "AI기반 법률 문서", "20210701", "20211231", "2021-07-01 00:00:00.0", "2023-12-31 00:00:00.0", "375000000", null, "after=1711152518"),
		row("1415174107", "2021", "병원 업무 프로세스의", "20210401", "20211231", "2021-04-01 00:00:00.0", "2024-12-31 00:00:00.0", "741625000", null, "after=2410004726,1415184252,1415178325"),
		row("2710094198", "2026", "산업융합형 멀티모달 생성", "20260101", "20261231", "2024-04-01 00:00:00.0", "2027-12-31 00:00:00.0", "2800000000", "2710087076", "before=2710087076,2710008244"),
		row("1425174230", "2023", "Unified Answering AI", "20230324", "20230623", "2023-03-24 00:00:00.0", "2023-06-23 00:00:00.0", "40000000", null, null),
		row("2710008244", "2024", "산업융합형 멀티모달 생성", "20240401", "20241231", "2024-04-01 00:00:00.0", "2027-12-31 00:00:00.0", "1883340000", null, "after=2710094198,2710087076"),
		row("1425121285", "2018", "AI 기술 기반", "20180921", "20190920", "2018-09-21 00:00:00.0", "2020-09-20 00:00:00.0", "170000000", null, "after=1425139919,1425129833"),
		row("1425139919", "2020", "AI 기술 기반", "20200101", "20200920", "2018-09-21 00:00:00.0", "2020-09-20 00:00:00.0", "170000000", "1425129833", "before=1425129833,1425121285"),
		row("1425138261", "2020", "인공지능 기반 생성요약", "20200101", "20200930", "2019-10-01 00:00:00.0", "2021-09-30 00:00:00.0", "374563000", "1425135733", "before=1425135733"),
		row("1425130821", "2019", "MRC 기반의 딥", "20190601", "20191031", "2017-11-01 00:00:00.0", "2019-10-31 00:00:00.0", "214750000", "1425122040", "before=1425122040,1425114685"),
		row("1425114685", "2017", "MRC 기반의 딥", "20171101", "20181031", "2017-11-01 00:00:00.0", "2019-10-31 00:00:00.0", "203750000", null, "after=1425130821,1425122040"),
		row("1465039109", "2023", "어르신 대화 맥락", "20230101", "20231231", "2021-04-01 00:00:00.0", "2023-12-31 00:00:00.0", "97334000", "1465037053", "before=1465037053,1465034225"),
		row("2710087076", "2025", "산업융합형 멀티모달 생성", "20250101", "20251231", "2024-04-01 00:00:00.0", "2027-12-31 00:00:00.0", "2800000000", "2710008244", "before=2710008244after=2710094198"),
		row("1425129833", "2019", "AI 기술 기반", "20190921", "20191231", "2018-09-21 00:00:00.0", "2020-09-20 00:00:00.0", "340000000", "1425121285", "before=1425121285after=1425139919"),
		row("1711126009", "2021", "인공지능 기반 NL2SQL", "20210101", "20211231", "2020-07-01 00:00:00.0", "2022-12-31 00:00:00.0", "250000000", "1711120142", "before=1711120142after=1711159735"),
		row("2710075036", "2025", "핵심 무기체계 가동률", "20250101", "20251231", "2024-07-01 00:00:00.0", "2026-12-31 00:00:00.0", "1793340000", "2710070185", "before=2710070185after=2710094777"));

	@Test
	void 실호출_29행은_연속_과제_11개로_묶인다() {
		Map<String, Group> groups = byKey(NtisSeries.group(REAL, TODAY));

		assertThat(groups).hasSize(11);
		assertThat(groups.values().stream().mapToInt(group -> group.rows().size()).sum()).isEqualTo(29);
		assertThat(groups.values().stream().filter(group -> group.linkStatus() == LinkStatus.LINKED)).hasSize(10);
	}

	@Test
	void 끝난_과제를_모두_받으면_연도별_합계_COMPLETE다() {
		Group mrc = byKey(NtisSeries.group(REAL, TODAY)).get("NTIS:1425114685");

		assertThat(mrc.linkStatus()).isEqualTo(LinkStatus.LINKED);
		assertThat(mrc.rows()).extracting(Row::number).containsExactly("1425114685", "1425122040", "1425130821");
		assertThat(mrc.amount()).isEqualTo(203_750_000L + 230_000_000L + 214_750_000L);
		assertThat(mrc.completeness()).isEqualTo(Completeness.COMPLETE);
		assertThat(mrc.periodStatus()).isEqualTo(PeriodStatus.PERIOD_ENDED);
		assertThat(mrc.holdReasons()).isEmpty();
		assertThat(mrc.missingNumbers()).isEmpty();
	}

	@Test
	void 진행_중_과제는_받은_연도_합계_PARTIAL이다() {
		Group multimodal = byKey(NtisSeries.group(REAL, TODAY)).get("NTIS:2710008244");

		assertThat(multimodal.linkStatus()).isEqualTo(LinkStatus.LINKED);
		assertThat(multimodal.amount()).isEqualTo(1_883_340_000L + 2_800_000_000L + 2_800_000_000L);
		assertThat(multimodal.completeness()).isEqualTo(Completeness.PARTIAL);
		assertThat(multimodal.periodStatus()).isEqualTo(PeriodStatus.IN_PROGRESS);
		assertThat(multimodal.totalEnd()).isEqualTo(LocalDate.of(2027, 12, 31));
	}

	@Test
	void 연결_정보_없는_단독_과제는_금액을_보류한다() {
		Group single = byKey(NtisSeries.group(REAL, TODAY)).get("NTIS:1425174230");

		assertThat(single.linkStatus()).isEqualTo(LinkStatus.SINGLE);
		assertThat(single.holdReasons()).containsExactly(HoldReason.LINK_SCOPE_UNKNOWN);
		assertThat(single.amount()).isNull();
		assertThat(single.completeness()).isEqualTo(Completeness.UNKNOWN);
	}

	@Test
	void 받지_못한_연결_번호가_있으면_부분_합계_PARTIAL이고_키는_가장_작은_연결_번호다() {
		Group group = only(NtisSeries.group(List.of(
			row("0900000002", "2021", "과제", "20210101", "20211231", "2020-01-01", "2021-12-31", "100", null,
				"before=0900000001")), TODAY));

		assertThat(group.key()).isEqualTo("NTIS:0900000001");
		assertThat(group.missingNumbers()).containsExactly("0900000001");
		assertThat(group.amount()).isEqualTo(100L);
		assertThat(group.completeness()).isEqualTo(Completeness.PARTIAL);
	}

	@Test
	void 금액이_모두_없으면_null_PARTIAL이고_정상_0원은_합계에_들어간다() {
		Group noAmount = only(NtisSeries.group(series(null, null), TODAY));
		Group zero = only(NtisSeries.group(series("0", "50"), TODAY));

		assertThat(noAmount.amount()).isNull();
		assertThat(noAmount.completeness()).isEqualTo(Completeness.PARTIAL);
		assertThat(noAmount.holdReasons()).isEmpty();
		assertThat(zero.amount()).isEqualTo(50L);
		assertThat(zero.completeness()).isEqualTo(Completeness.COMPLETE);
	}

	@Test
	void 보류_사유가_있으면_합산하지_않는다() {
		List<Row> sameYear = new ArrayList<>(series("10", "20"));
		sameYear.add(row("0900000003", "2021", "과제", "20210101", "20210630", "2020-01-01", "2021-12-31", "30", null,
			"before=0900000001"));
		List<Row> overlap = List.of(
			row("0900000001", "2020", "과제", "20200101", "20201231", "2020-01-01", "2021-12-31", "10", null,
				"after=0900000002"),
			row("0900000002", "2021", "과제", "20201201", "20211231", "2020-01-01", "2021-12-31", "20", "0900000001",
				"before=0900000001"));
		List<Row> noPeriod = List.of(
			row("0900000001", "2020", "과제", null, null, "2020-01-01", "2021-12-31", "10", null, "after=0900000002"),
			row("0900000002", "2021", "과제", "20210101", "20211231", "2020-01-01", "2021-12-31", "20", "0900000001",
				"before=0900000001"));
		List<Row> conflict = new ArrayList<>(series("10", "20"));
		conflict.add(row("0900000002", "2021", "과제", "20210101", "20211231", "2020-01-01", "2021-12-31", "99",
			"0900000001", "before=0900000001"));

		assertThat(only(NtisSeries.group(sameYear, TODAY)).holdReasons())
			.contains(HoldReason.SAME_YEAR_MULTIPLE_ROWS);
		assertThat(only(NtisSeries.group(overlap, TODAY)).holdReasons()).containsExactly(HoldReason.PERIOD_OVERLAP);
		assertThat(only(NtisSeries.group(noPeriod, TODAY)).holdReasons()).containsExactly(HoldReason.PERIOD_UNKNOWN);
		Group conflicted = only(NtisSeries.group(conflict, TODAY));
		assertThat(conflicted.holdReasons()).containsExactly(HoldReason.OBSERVATION_CONFLICT);
		assertThat(conflicted.amount()).isNull();
		assertThat(conflicted.completeness()).isEqualTo(Completeness.UNKNOWN);
		// 같은 값으로 두 번 온 행은 충돌이 아니다
		List<Row> duplicate = new ArrayList<>(series("10", "20"));
		duplicate.add(series("10", "20").getLast());
		assertThat(only(NtisSeries.group(duplicate, TODAY)).amount()).isEqualTo(30L);
	}

	@Test
	void 연결_집합이_다르면_CONFLICT_연결_있는_행과_없는_행이_섞이면_UNKNOWN_같은_이름_기간_단독_행은_중복_의심이다() {
		List<Row> differ = List.of(
			row("0900000001", "2020", "과제", "20200101", "20201231", "2020-01-01", "2022-12-31", "10", null,
				"after=0900000002"),
			row("0900000002", "2021", "과제", "20210101", "20211231", "2020-01-01", "2022-12-31", "20", "0900000001",
				"before=0900000001after=0900000003"));
		List<Row> mixed = List.of(
			row("0900000001", "2020", "과제", "20200101", "20201231", "2020-01-01", "2021-12-31", "10", null,
				"after=0900000002"),
			row("0900000002", "2021", "과제", "20210101", "20211231", "2020-01-01", "2021-12-31", "20", null, null));
		List<Row> twins = List.of(
			row("0900000001", "2020", "같은 과제", "20200101", "20201231", "2020-01-01", "2021-12-31", "10", null, null),
			row("0900000002", "2021", "같은 과제", "20210101", "20211231", "2020-01-01", "2021-12-31", "20", null, null));

		assertThat(only(NtisSeries.group(differ, TODAY)).linkStatus()).isEqualTo(LinkStatus.CONFLICT);
		assertThat(only(NtisSeries.group(mixed, TODAY)).linkStatus()).isEqualTo(LinkStatus.UNKNOWN);
		assertThat(NtisSeries.group(twins, TODAY)).hasSize(2)
			.allSatisfy(group -> {
				assertThat(group.linkStatus()).isEqualTo(LinkStatus.POSSIBLE_DUPLICATE);
				assertThat(group.holdReasons()).containsExactly(HoldReason.LINK_SCOPE_UNKNOWN);
			});
	}

	@Test
	void 원천_총_기간이_없으면_당해_기간이_끝났어도_종료로_보지_않고_COMPLETE가_아니다() {
		Group group = only(NtisSeries.group(List.of(
			row("0900000001", "2020", "과제", "20200101", "20201231", null, null, "10", null, "after=0900000002"),
			row("0900000002", "2021", "과제", "20210101", "20211231", null, null, "20", "0900000001",
				"before=0900000001")), TODAY));

		assertThat(group.periodStatus()).isEqualTo(PeriodStatus.UNKNOWN);
		assertThat(group.completeness()).isEqualTo(Completeness.PARTIAL);
		assertThat(group.amount()).isEqualTo(30L);
		// 표시용 기간은 당해 기간으로 채운다
		assertThat(group.totalEnd()).isEqualTo(LocalDate.of(2021, 12, 31));
	}

	@Test
	void 과제번호는_길이_다음_문자열_순으로_비교하고_금액은_원_미만을_버린다() {
		assertThat(NtisSeries.compareNumbers("999", "0001")).isNegative();
		assertThat(NtisSeries.compareNumbers("0012", "0011")).isPositive();
		assertThat(NtisSeries.wonAmount("1,000.9")).isEqualTo(1000L);
		assertThat(NtisSeries.wonAmount("-1")).isNull();
		assertThat(NtisSeries.wonAmount("abc")).isNull();
	}

	// 2020·2021 두 해, 2020-01-01~2021-12-31(끝난 과제)
	private static List<Row> series(String first, String second) {
		return List.of(
			row("0900000001", "2020", "과제", "20200101", "20201231", "2020-01-01", "2021-12-31", first, null,
				"after=0900000002"),
			row("0900000002", "2021", "과제", "20210101", "20211231", "2020-01-01", "2021-12-31", second, "0900000001",
				"before=0900000001"));
	}

	private static Row row(String number, String year, String title, String start, String end, String totalStart,
		String totalEnd, String totalFunds, String prePjtId, String seriesProject) {
		return Row.of(CALL, new ProjectRecord(0, number, year, null, title, null, null, null, null, null, null, null,
			"5628800151", start, end, totalStart, totalEnd, null, null, totalFunds, prePjtId,
			ProjectRecord.series(seriesProject, "before="), ProjectRecord.series(seriesProject, "after="), null, null,
			null, null, null));
	}

	private static Map<String, Group> byKey(List<Group> groups) {
		return groups.stream().collect(Collectors.toMap(Group::key, Function.identity()));
	}

	private static Group only(List<Group> groups) {
		assertThat(groups).hasSize(1);
		return groups.getFirst();
	}
}
