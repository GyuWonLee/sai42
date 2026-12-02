package a509.sai42.recommendation.service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import a509.sai42.company.api.PerformanceRecord;
import a509.sai42.company.api.PerformanceRecord.LinkStatus;

/**
 * 8.1 "유사 실적 건수"에서 같은 NTIS 과제를 두 번 세지 않게 실적을 묶는다(BE1 권장).
 * BE1 연결 상태 정의를 따른다.
 * <ul>
 *   <li>{@code POSSIBLE_DUPLICATE}: 연결 정보 없이 과제명·총 기간이 같은 행 여럿 → 과제명(공백 정리)·시작일·종료일이 같으면 한 과제.
 * 둘 다 원본 총 기간이 없는 행이면(기간을 연도 기간으로 채움) 과제명만 같아도 한 과제(BE1 묶음 키와 같게).</li>
 *   <li>{@code CONFLICT}: 연결 집합이 다르거나 겹침 → 연결 과제번호가 하나라도 겹치거나 과제명·총 기간이 같으면 한 과제.</li>
 * </ul>
 * 그 밖의 실적(나라장터·회원 입력·{@code LINKED}·{@code SINGLE}·{@code UNKNOWN})은 각자 한 건이다. 기간을 모르면 과제명만으로 묶지 않는다.
 */
final class RelatedProjectGroups {

	private RelatedProjectGroups() {
	}

	/** 실적 ID → 대표 실적 ID. 묶이지 않은 실적은 자기 자신이고, 목록에 없는 ID는 지도에 없다. */
	static Map<UUID, UUID> representatives(List<PerformanceRecord> records) {
		Map<UUID, UUID> parent = new HashMap<>();
		List<PerformanceRecord> candidates = new ArrayList<>();
		for (var record : records) {
			parent.put(record.recordId(), record.recordId());
			if (record.linkStatus() == LinkStatus.POSSIBLE_DUPLICATE || record.linkStatus() == LinkStatus.CONFLICT) candidates.add(record);
		}
		for (int i = 0; i < candidates.size(); i++) {
			for (int j = i + 1; j < candidates.size(); j++) {
				if (sameProject(candidates.get(i), candidates.get(j))) union(parent, candidates.get(i).recordId(), candidates.get(j).recordId());
			}
		}
		Map<UUID, UUID> result = new HashMap<>();
		for (UUID id : parent.keySet()) result.put(id, find(parent, id));
		return result;
	}

	static boolean sameProject(PerformanceRecord a, PerformanceRecord b) {
		if (!Objects.equals(a.sourceType(), b.sourceType())) return false;
		if (samePeriodAndTitle(a, b)) return true;
		// 원본에 총 기간이 없는 행끼리는 BE1이 과제명·"총 기간 없음"으로 묶어 POSSIBLE_DUPLICATE로 내지만,
		// 실적 시작·종료일은 각 행의 연도 기간으로 채워져(NtisSeries.Row.of) 날짜 비교로는 따로 센다. 둘 다 총 기간 없음이면 과제명만 본다
		if (a.linkStatus() == LinkStatus.POSSIBLE_DUPLICATE && b.linkStatus() == LinkStatus.POSSIBLE_DUPLICATE
			&& withoutDeclaredTotalPeriod(a) && withoutDeclaredTotalPeriod(b) && title(a) != null && title(a).equals(title(b))) return true;
		if (a.linkStatus() != LinkStatus.CONFLICT && b.linkStatus() != LinkStatus.CONFLICT) return false;
		var left = linked(a);
		return !left.isEmpty() && linked(b).stream().anyMatch(left::contains);
	}

	private static boolean samePeriodAndTitle(PerformanceRecord a, PerformanceRecord b) {
		LocalDate start = a.startDate(), end = a.endDate();
		return start != null && end != null && start.equals(b.startDate()) && end.equals(b.endDate())
			&& title(a) != null && title(a).equals(title(b));
	}

	/**
	 * 원본 총 기간이 없어 실적 기간을 그 행 하나의 연도 기간으로 채운 단독 행인지. BE1 단독 행은 금액 구성 줄이 정확히 하나이고,
	 * 총 기간이 없으면 실적 시작·종료일이 그 줄의 기간과 같다(기간을 아예 모르면 둘 다 null). 한 해짜리 과제의 실제 총 기간도 같은 모양이지만,
	 * 그 경우 BE1 묶음 키(원본 총 기간)도 날짜가 같아 이미 날짜 비교로 묶인다.
	 */
	static boolean withoutDeclaredTotalPeriod(PerformanceRecord record) {
		if (record.startDate() == null && record.endDate() == null) return true;
		var composition = record.amountComposition();
		if (composition == null || composition.lines().size() != 1) return false;
		var line = composition.lines().getFirst();
		return Objects.equals(record.startDate(), line.periodStart()) && Objects.equals(record.endDate(), line.periodEnd());
	}

	private static String title(PerformanceRecord record) {
		return record.title() == null || record.title().isBlank() ? null : record.title().strip().replaceAll("\\s+", " ");
	}

	private static List<String> linked(PerformanceRecord record) {
		return record.amountComposition() == null ? List.of() : record.amountComposition().linkedProjectNumbers();
	}

	private static UUID find(Map<UUID, UUID> parent, UUID id) {
		UUID root = id;
		while (!parent.get(root).equals(root)) root = parent.get(root);
		return root;
	}

	private static void union(Map<UUID, UUID> parent, UUID a, UUID b) {
		UUID ra = find(parent, a), rb = find(parent, b);
		if (!ra.equals(rb)) parent.put(rb.compareTo(ra) < 0 ? ra : rb, rb.compareTo(ra) < 0 ? rb : ra);
	}
}
