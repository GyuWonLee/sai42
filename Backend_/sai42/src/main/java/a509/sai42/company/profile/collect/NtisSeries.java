package a509.sai42.company.profile.collect;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

import a509.sai42.company.api.PerformanceRecord.Completeness;
import a509.sai42.company.api.PerformanceRecord.HoldReason;
import a509.sai42.company.api.PerformanceRecord.LinkStatus;
import a509.sai42.company.api.PerformanceRecord.PeriodStatus;
import a509.sai42.integration.ntis.NtisProjectClient.ProjectRecord;

/**
 * NTIS 기준년도 행을 연속 과제 묶음으로 만들고 금액을 정한다(규칙 ntis-series-v1). DB를 쓰지 않는다.
 * <ul>
 *   <li>묶음: 행의 과제번호·PrePjtId·SeriesProject(before·after)로 이은 연결 요소. 같은 과제번호가 여러 번 오면 1건만 쓰고,
 *       값이 다르면 OBSERVATION_CONFLICT</li>
 *   <li>연결 상태: 연결 있는 행만 있고 행마다 연결 집합이 같으면 LINKED, 다르면 CONFLICT, 연결 있는 행과 없는 행이 섞이면
 *       UNKNOWN, 연결 없는 단독 행은 SINGLE(같은 과제명·총 기간인 다른 단독 행이 있으면 POSSIBLE_DUPLICATE)</li>
 *   <li>보류 사유가 하나라도 있으면 금액을 내지 않는다(amount null, completeness UNKNOWN). LINKED가 아니면 LINK_SCOPE_UNKNOWN</li>
 *   <li>보류가 없으면 연도별 TotalFunds(원) 합계. 연결 번호를 모두 받고 모든 행에 금액이 있고 원천 총 기간(TotalEnd)이 끝났으면 COMPLETE,
 *       아니면 확인된 부분 합계 PARTIAL(금액이 하나도 없으면 null). 진행 중 과제는 남은 연도가 있어 PARTIAL이다</li>
 *   <li>키는 연결 번호 중 가장 작은 번호(길이 → 문자열 비교, 앞자리 0 유지)</li>
 * </ul>
 */
final class NtisSeries {

	static final String POLICY = "ntis-series-v1";
	static final String KEY_PREFIX = "NTIS:";
	private static final String CONFLICT_SUFFIX = ":CONFLICT";

	private NtisSeries() {
	}

	/**
	 * 받은 행 1건. 날짜·연도·금액은 만들 때 한 번만 읽는다.
	 *
	 * @param callId     그 행을 받은 NTIS 호출
	 * @param totalStart 총 기간 시작(없으면 당해 시작). 표시·수집 범위용
	 * @param totalEnd   총 기간 종료(없으면 당해 종료). 표시·수집 범위용
	 * @param declaredTotalEnd 원천이 준 총 기간 종료(TotalEnd). 없으면 null. 기간 상태(종료 여부)는 이것으로만 정한다
	 * @param amount     TotalFunds(원, 원 미만 버림). 없거나 숫자가 아니면 null
	 * @param links      자기 번호와 이 행이 가리키는 연결 번호
	 */
	record Row(UUID callId, ProjectRecord record, int year, LocalDate start, LocalDate end, LocalDate totalStart,
			   LocalDate totalEnd, LocalDate declaredTotalEnd, Long amount, Set<String> links) {

		/**
		 * 과제번호·연도가 있는 행만 받는다(수집기의 matches 뒤).
		 */
		static Row of(UUID callId, ProjectRecord record) {
			LocalDate start = NtisProjectCollector.date(record.start());
			LocalDate end = NtisProjectCollector.date(record.end());
			LocalDate totalStart = NtisProjectCollector.date(record.totalStart());
			LocalDate totalEnd = NtisProjectCollector.date(record.totalEnd());
			Set<String> links = new LinkedHashSet<>();
			links.add(record.projectNumber());
			if (record.prePjtId() != null) {
				links.add(record.prePjtId());
			}
			links.addAll(record.seriesBefore());
			links.addAll(record.seriesAfter());
			return new Row(callId, record, NtisProjectCollector.year(record.projectYear()), start, end,
				totalStart != null ? totalStart : start, totalEnd != null ? totalEnd : end, totalEnd,
				wonAmount(record.totalFunds()), Set.copyOf(links));
		}

		String number() {
			return record.projectNumber();
		}

		boolean hasLinks() {
			return links.size() > 1;
		}
	}

	/**
	 * 묶음 1건.
	 *
	 * @param rows           받은 행(기준년도·과제번호 순, 같은 번호는 1건)
	 * @param linkedNumbers  연결 번호 전체(받지 못한 번호 포함, 번호 순)
	 * @param missingNumbers 연결됐지만 받지 못한 번호
	 * @param amount         합계(원). 보류이거나 금액이 하나도 없으면 null
	 * @param totalStart     총 기간 시작(행 중 가장 이른 날)
	 * @param totalEnd       총 기간 종료(행 중 가장 늦은 날)
	 */
	record Group(String key, List<Row> rows, LinkStatus linkStatus, List<String> linkedNumbers,
				 List<String> missingNumbers, List<HoldReason> holdReasons, Long amount, Completeness completeness,
				 PeriodStatus periodStatus, LocalDate totalStart, LocalDate totalEnd) {

		boolean held() {
			return !holdReasons.isEmpty();
		}

		// 제목·기관은 가장 최근 기준년도 행 것을 쓴다
		Row latest() {
			return rows.getLast();
		}

		// 이전 수집의 묶음 과제 키를 다시 쓴다(내부 ID 고정)
		Group withKey(String key) {
			return new Group(key, rows, linkStatus, linkedNumbers, missingNumbers, holdReasons, amount, completeness,
				periodStatus, totalStart, totalEnd);
		}

		// 이전 수집의 묶음 과제 여럿과 겹침: 연결 범위를 확정할 수 없어 금액을 보류하고, 어느 과제의 내부 ID도 다시 쓰지 않는다
		// (같은 충돌이 다음 수집에도 나오면 같은 키라 같은 ID)
		Group asConflict() {
			Set<HoldReason> holds = EnumSet.of(HoldReason.LINK_SCOPE_UNKNOWN);
			holds.addAll(holdReasons);
			return new Group(key + CONFLICT_SUFFIX, rows, LinkStatus.CONFLICT, linkedNumbers, missingNumbers,
				List.copyOf(holds), null, Completeness.UNKNOWN, periodStatus, totalStart, totalEnd);
		}
	}

	static List<Group> group(List<Row> received, LocalDate today) {
		// 같은 과제번호는 처음 받은 행만 쓰고, 값이 다르면 충돌로 표시한다
		Map<String, Row> byNumber = new LinkedHashMap<>();
		Set<String> conflicted = new HashSet<>();
		for (Row row : received) {
			Row first = byNumber.putIfAbsent(row.number(), row);
			if (first != null && !sameValues(first.record(), row.record())) {
				conflicted.add(row.number());
			}
		}
		// 연결 없는 행 중 과제명·총 기간이 같은 행이 둘 이상이면 중복 의심
		Map<List<Object>, Long> twins = byNumber.values().stream().filter(row -> !row.hasLinks())
			.collect(Collectors.groupingBy(NtisSeries::titleAndPeriod, Collectors.counting()));
		return components(byNumber).stream()
			.map(rows -> build(rows, twins, conflicted, today)).toList();
	}

	// 연결 번호로 이어지는 받은 행의 묶음(받지 못한 번호도 연결 고리로 쓴다)
	private static List<List<Row>> components(Map<String, Row> byNumber) {
		Map<String, Set<String>> edges = new HashMap<>();
		byNumber.values().forEach(row -> row.links().forEach(number -> {
			edges.computeIfAbsent(row.number(), key -> new HashSet<>()).add(number);
			edges.computeIfAbsent(number, key -> new HashSet<>()).add(row.number());
		}));
		Set<String> visited = new HashSet<>();
		List<List<Row>> components = new ArrayList<>();
		for (String start : byNumber.keySet()) {
			if (!visited.add(start)) {
				continue;
			}
			List<Row> rows = new ArrayList<>();
			Deque<String> queue = new ArrayDeque<>(List.of(start));
			while (!queue.isEmpty()) {
				String number = queue.poll();
				if (byNumber.containsKey(number)) {
					rows.add(byNumber.get(number));
				}
				edges.getOrDefault(number, Set.of()).stream().filter(visited::add).forEach(queue::add);
			}
			components.add(rows);
		}
		return components;
	}

	private static Group build(List<Row> unsorted, Map<List<Object>, Long> twins, Set<String> conflicted,
		LocalDate today) {
		List<Row> rows = unsorted.stream()
			.sorted(Comparator.comparingInt(Row::year).thenComparing(Row::number, NtisSeries::compareNumbers)).toList();
		Set<String> linked = new TreeSet<>(NtisSeries::compareNumbers);
		rows.forEach(row -> linked.addAll(row.links()));
		LinkStatus status = linkStatus(rows, linked, twins);
		List<String> missing = linked.stream()
			.filter(number -> rows.stream().noneMatch(row -> row.number().equals(number))).toList();

		Set<HoldReason> holds = EnumSet.noneOf(HoldReason.class);
		if (status != LinkStatus.LINKED) {
			holds.add(HoldReason.LINK_SCOPE_UNKNOWN);
		}
		if (rows.stream().anyMatch(row -> conflicted.contains(row.number()))) {
			holds.add(HoldReason.OBSERVATION_CONFLICT);
		}
		if (rows.stream().anyMatch(row -> row.start() == null || row.end() == null)) {
			holds.add(HoldReason.PERIOD_UNKNOWN);
		} else if (overlaps(rows)) {
			holds.add(HoldReason.PERIOD_OVERLAP);
		}
		if (rows.stream().map(Row::year).distinct().count() < rows.size()) {
			holds.add(HoldReason.SAME_YEAR_MULTIPLE_ROWS);
		}

		LocalDate totalStart = rows.stream().map(Row::totalStart).filter(Objects::nonNull)
			.min(Comparator.naturalOrder()).orElse(null);
		LocalDate totalEnd = rows.stream().map(Row::totalEnd).filter(Objects::nonNull)
			.max(Comparator.naturalOrder()).orElse(null);
		// 종료 여부는 원천 총 기간(TotalEnd)으로만 정한다. 없으면 당해 종료일로 추정하지 않고 UNKNOWN(그래서 COMPLETE도 아님)
		LocalDate declaredEnd = rows.stream().map(Row::declaredTotalEnd).filter(Objects::nonNull)
			.max(Comparator.naturalOrder()).orElse(null);
		PeriodStatus period = declaredEnd == null ? PeriodStatus.UNKNOWN
			: declaredEnd.isBefore(today) ? PeriodStatus.PERIOD_ENDED : PeriodStatus.IN_PROGRESS;

		Long amount = null;
		Completeness completeness = Completeness.UNKNOWN;
		if (holds.isEmpty()) {
			List<Long> amounts = rows.stream().map(Row::amount).filter(Objects::nonNull).toList();
			amount = amounts.isEmpty() ? null : amounts.stream().mapToLong(Long::longValue).sum();
			// 진행 중이거나 기간을 모르면 앞으로 받을 연도가 남아 과제 전체 금액이 아니다
			completeness = missing.isEmpty() && amounts.size() == rows.size() && period == PeriodStatus.PERIOD_ENDED
				? Completeness.COMPLETE : Completeness.PARTIAL;
		}
		return new Group(KEY_PREFIX + linked.iterator().next(), rows, status, List.copyOf(linked), missing,
			List.copyOf(holds), amount, completeness, period, totalStart, totalEnd);
	}

	private static LinkStatus linkStatus(List<Row> rows, Set<String> linked, Map<List<Object>, Long> twins) {
		if (rows.size() == 1 && !rows.getFirst().hasLinks()) {
			return twins.getOrDefault(titleAndPeriod(rows.getFirst()), 0L) > 1 ? LinkStatus.POSSIBLE_DUPLICATE
				: LinkStatus.SINGLE;
		}
		if (rows.stream().anyMatch(row -> !row.hasLinks())) {
			return LinkStatus.UNKNOWN;
		}
		return rows.stream().allMatch(row -> row.links().equals(linked)) ? LinkStatus.LINKED : LinkStatus.CONFLICT;
	}

	// 당해 기간이 겹치는지(시작일 순으로 앞 행 종료일과 비교)
	private static boolean overlaps(List<Row> rows) {
		List<Row> byStart = rows.stream().sorted(Comparator.comparing(Row::start)).toList();
		for (int index = 1; index < byStart.size(); index++) {
			if (!byStart.get(index).start().isAfter(byStart.get(index - 1).end())) {
				return true;
			}
		}
		return false;
	}

	// 과제명이 없으면 중복 판단에서 빠지도록 행마다 다른 키
	private static List<Object> titleAndPeriod(Row row) {
		ProjectRecord record = row.record();
		return record.titleKorean() == null ? List.of(row.number())
			: List.of(record.titleKorean(), String.valueOf(record.totalStart()), String.valueOf(record.totalEnd()));
	}

	// 같은 과제번호 행이 금액·기간·연결까지 같은지(응답 위치만 다른 중복이면 같다)
	private static boolean sameValues(ProjectRecord a, ProjectRecord b) {
		return Objects.equals(a.projectYear(), b.projectYear()) && Objects.equals(a.start(), b.start())
			&& Objects.equals(a.end(), b.end()) && Objects.equals(a.totalStart(), b.totalStart())
			&& Objects.equals(a.totalEnd(), b.totalEnd()) && Objects.equals(a.totalFunds(), b.totalFunds())
			&& Objects.equals(a.prePjtId(), b.prePjtId()) && a.seriesBefore().equals(b.seriesBefore())
			&& a.seriesAfter().equals(b.seriesAfter());
	}

	// 과제번호 비교: 길이가 짧은 것이 앞, 같으면 문자열 순(앞자리 0 유지)
	static int compareNumbers(String a, String b) {
		return a.length() != b.length() ? Integer.compare(a.length(), b.length()) : a.compareTo(b);
	}

	// 원 단위 정수(원 미만 버림). 숫자가 아니거나 음수면 null
	static Long wonAmount(String raw) {
		BigDecimal value = SourceRecords.decimal(raw);
		try {
			return value == null || value.signum() < 0 ? null : value.setScale(0, RoundingMode.DOWN).longValueExact();
		} catch (ArithmeticException e) {
			return null;
		}
	}
}
