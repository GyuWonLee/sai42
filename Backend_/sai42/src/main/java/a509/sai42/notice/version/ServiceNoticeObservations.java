package a509.sai42.notice.version;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import a509.sai42.integration.procurement.notice.dto.ServiceNoticeItem;

/**
 * 한 번의 목록 조회 응답 안에서 같은 공고·같은 차수가 여러 번 나온 경우를 정리한다(동일 공고 재수집의 중복 방지).
 *
 * <ul>
 *   <li>같은 키·같은 내용(매핑한 필드가 모두 같음)은 한 건으로 합친다.</li>
 *   <li>같은 키·다른 내용은 어느 쪽이 맞는지 정하지 않고 {@link #conflicts()}로 따로 돌려준다. 한쪽을 골라 저장하지 않는다.</li>
 *   <li>식별 키를 읽을 수 없는 항목은 {@link #rejected()}로 돌려준다. 버리지 않고 사유와 함께 남긴다.</li>
 * </ul>
 *
 * <p>여러 조회·여러 날짜에 걸친 동일 차수 재수집의 동일성(정정 수집본 여부)은 003 {@code input_hash} 정의가 정해진 뒤 판단한다.</p>
 *
 * <p><b>응답 안 원래 위치</b>: 식별 키 거절·중복 합치기 뒤에도 각 항목이 응답 {@code /response/body/items/{i}}의 몇 번째였는지
 * ({@code i}, 0부터)를 {@link #located()}·{@link #locatedConflicts()}·{@link Rejected#index()}로 보존한다. 원천 위치 계약
 * (fn_check_source_ref_json {@code record_locator})에 그대로 쓰는 값이며, 합쳐진 같은 내용 항목은 모든 위치를 오름차순으로 갖고
 * 대표 위치는 첫 위치다.</p>
 */
public record ServiceNoticeObservations(
		List<ObservedServiceNotice> unique,
		List<List<ObservedServiceNotice>> conflicts,
		List<Rejected> rejected,
		List<LocatedNotice> located,
		List<List<LocatedNotice>> locatedConflicts
) {

	public ServiceNoticeObservations {
		unique = List.copyOf(unique);
		conflicts = conflicts.stream().map(List::copyOf).toList();
		rejected = List.copyOf(rejected);
		located = List.copyOf(located);
		locatedConflicts = locatedConflicts.stream().map(List::copyOf).toList();
	}

	public static ServiceNoticeObservations of(List<ServiceNoticeItem> items) {
		Map<ObservedServiceNotice.OrderKey, List<LocatedNotice>> byKey = new LinkedHashMap<>();
		List<Rejected> rejected = new ArrayList<>();
		for (int i = 0; i < items.size(); i++) {
			ServiceNoticeItem item = items.get(i);
			try {
				ObservedServiceNotice observed = ObservedServiceNotice.from(item);
				byKey.computeIfAbsent(observed.orderKey(), key -> new ArrayList<>())
					.add(new LocatedNotice(observed, List.of(i)));
			} catch (ObservedServiceNotice.InvalidSourceNoticeException e) {
				rejected.add(new Rejected(i, item, e.getMessage()));
			}
		}
		List<ObservedServiceNotice> unique = new ArrayList<>();
		List<LocatedNotice> located = new ArrayList<>();
		List<List<ObservedServiceNotice>> conflicts = new ArrayList<>();
		List<List<LocatedNotice>> locatedConflicts = new ArrayList<>();
		for (List<LocatedNotice> group : byKey.values()) {
			boolean sameContent = group.stream().map(l -> l.notice().item()).distinct().count() == 1;
			if (sameContent) {
				// 같은 내용은 한 건으로 합치되 응답 안의 모든 위치를 남긴다(대표 위치 = 첫 위치)
				List<Integer> indexes = group.stream().flatMap(l -> l.itemIndexes().stream()).sorted().toList();
				unique.add(group.getFirst().notice());
				located.add(new LocatedNotice(group.getFirst().notice(), indexes));
			} else {
				conflicts.add(group.stream().map(LocatedNotice::notice).toList());
				locatedConflicts.add(group);
			}
		}
		return new ServiceNoticeObservations(unique, conflicts, rejected, located, locatedConflicts);
	}

	/**
	 * 응답 안 원래 위치를 가진 관측 1건.
	 *
	 * @param itemIndexes 응답 {@code /response/body/items} 안의 위치(0부터, 오름차순, 1개 이상). 같은 내용 중복을 합친 경우 여러 개
	 */
	public record LocatedNotice(ObservedServiceNotice notice, List<Integer> itemIndexes) {

		public LocatedNotice {
			Objects.requireNonNull(notice, "notice");
			itemIndexes = List.copyOf(itemIndexes);
			if (itemIndexes.isEmpty() || itemIndexes.stream().anyMatch(i -> i < 0)) {
				throw new IllegalArgumentException("itemIndexes는 0 이상 위치를 1개 이상 가져야 합니다.");
			}
		}

		/** 원천 위치 계약에 쓸 대표 위치(첫 위치). */
		public int itemIndex() {
			return itemIndexes.getFirst();
		}
	}

	/**
	 * @param index 응답 items 안의 위치(0부터)
	 */
	public record Rejected(int index, ServiceNoticeItem item, String reason) {
	}
}
