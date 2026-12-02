package a509.sai42.notice.version;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import a509.sai42.notice.quality.QualityState;
import a509.sai42.notice.version.NoticeRevisionWriter.DraftRevision;

/**
 * 목록 응답 항목 1건으로 003 DRAFT 입력을 만든다(수집 경로용).
 *
 * <ul>
 *   <li>input_components_json: 목록 항목 COLLECTED(원문 item 해시) + 호출자가 받은 조건 조회 3종 상태(COLLECTED·EMPTY).
 *       schema_version {@value NoticeInputComponents#SCHEMA_G2B_SERVC_V1}.</li>
 *   <li>canonical_payload·canonical_hash: {@link NoticeCanonicalPayload#v2}(기관·금액 다섯 항목 + 일정 세 항목 + 원문 링크, 원문 값).</li>
 *   <li>input_source_refs_json: 목록 항목 위치({@code /response/body/items/{i}})의 식별 필드 {@code /bidNtceNo}·{@code /bidNtceOrd},
 *       그리고 조건 조회 페이지 호출마다 {@code record_locator /response/body}·{@code source_field_path /totalCount}·
 *       {@code page_no}(공통 원천 위치 형식은 필드 경로가 필수라 응답 전체를 가리킬 수 없어 전체 건수 필드를 가리킨다).</li>
 *   <li>notice_title ← {@code bidNtceNm} 원문(003 필수 컬럼). 공백이면 003을 만들지 않는다(빈 Optional).
 *       unified_notice_no·business_division_name은 원천 매핑이 문서로 확정되지 않아 NULL로 둔다.</li>
 *   <li>notice_published_at ← {@code bidNtceDt}(서울 시각, 형식이 다르면 NULL). 2026-11-11 BE3 합의로 이 차수 게시일로 쓴다.</li>
 *   <li>초기 품질 {@link QualityState#initialCollecting()}(collection RUNNING).</li>
 * </ul>
 */
public final class NoticeDraftInputs {

	private NoticeDraftInputs() {
	}

	/**
	 * @param rawItem   응답 item 원문 객체(Jackson 일반 값)
	 * @param apiCallId 응답을 받은 041 호출
	 * @param itemIndex 응답 안 위치
	 * @return 공고명이 비어 003을 만들 수 없으면 empty
	 */
	public static Optional<DraftRevision> fromListItem(UUID opportunityId, ObservedServiceNotice notice,
		Map<String, Object> rawItem, UUID apiCallId, int itemIndex, Lookups lookups, Instant occurredAt) {
		Objects.requireNonNull(lookups, "lookups");
		Objects.requireNonNull(notice, "notice");
		Objects.requireNonNull(rawItem, "rawItem");
		Object title = rawItem.get("bidNtceNm");
		if (!(title instanceof String text) || text.isBlank()) {
			return Optional.empty();
		}
		NoticeInputComponents components = NoticeInputComponents.of(NoticeInputComponents.SCHEMA_G2B_SERVC_V1,
			NoticeInputComponents.listItemSha256(rawItem), lookups.basisAmount().component(),
			lookups.licenseLimit().component(), lookups.participationRegion().component());
		NoticeCanonicalPayload canonical = NoticeCanonicalPayload.v2(rawItem, apiCallId, itemIndex);
		List<Map<String, Object>> refs = new java.util.ArrayList<>(List.of(ref(apiCallId, itemIndex, "bidNtceNo"),
			ref(apiCallId, itemIndex, "bidNtceOrd")));
		for (Lookup lookup : List.of(lookups.basisAmount(), lookups.licenseLimit(), lookups.participationRegion())) {
			for (LookupPage page : lookup.pages()) {
				refs.add(lookupRef(page, lookup.operationName()));
			}
		}
		// 게시일(BE3 11-11 확정: 이 차수 게시일 = bidNtceDt). 버전에 고정해 원문 보관 만료와 관계없이 같은 값을 준다.
		// 형식이 다르면 NULL(원문은 목록 원문·canonical에 남음). 목록 원문이 같으면 같은 값이라 버전 식별(input_hash)에 영향 없다
		// 해석 규칙은 원문 읽기(NoticeBidInfoReader)와 같다 — 예전 버전 채우기(NoticePublishedAtBackfillRunner)와 값이 같게
		Instant published = rawItem.get("bidNtceDt") instanceof String raw
			? a509.sai42.notice.query.NoticeBidInfoReader.seoulInstant(raw) : null;
		return Optional.of(new DraftRevision(opportunityId, notice.sourceNoticeOrder(), null, null, text, published,
			components, NoticeCanonicalPayload.STRUCTURE_G2B_SERVC_V2, canonical.canonicalHash(), canonical.payload(),
			refs, QualityState.initialCollecting(), occurredAt));
	}

	private static Map<String, Object> lookupRef(LookupPage page, String operationName) {
		Map<String, Object> ref = new LinkedHashMap<>();
		ref.put("schema_version", 1);
		ref.put("api_call_id", page.apiCallId().toString());
		ref.put("record_locator", "/response/body");
		ref.put("source_field_path", "/totalCount");
		ref.put("source_system", ObservedServiceNotice.SOURCE_SYSTEM);
		ref.put("operation_name", operationName);
		ref.put("page_no", page.pageNo());
		return ref;
	}

	/**
	 * 조건 조회 1종: 구성 요소 값, 오퍼레이션, 근거 041 페이지 호출들, 받은 항목 원문(페이지 순, 필드명 → 원천 문자열).
	 * 항목은 제한 조건 저장(2026-11-05)에 쓴다. 입력 해시는 {@code component}가 이미 담고 있어 항목은 해시에 영향을 주지 않는다.
	 */
	public record Lookup(NoticeInputComponents.Component component, String operationName, List<LookupPage> pages,
						 List<Map<String, String>> items) {

		public Lookup {
			Objects.requireNonNull(component, "component");
			Objects.requireNonNull(operationName, "operationName");
			pages = List.copyOf(pages);
			if (pages.isEmpty()) {
				throw new IllegalArgumentException("조건 조회 근거 041 호출이 없습니다.");
			}
			// 원천 요소가 없으면 값이 null일 수 있어 Map.copyOf(null 거부) 대신 순서 보존 복사본을 쓴다
			items = items == null ? List.of() : items.stream()
				.map(item -> java.util.Collections.unmodifiableMap(new LinkedHashMap<>(item))).toList();
		}

		/** 항목을 넘기지 않는 기존 호출(테스트 등): 항목 없음. */
		public Lookup(NoticeInputComponents.Component component, String operationName, List<LookupPage> pages) {
			this(component, operationName, pages, List.of());
		}
	}

	public record LookupPage(UUID apiCallId, int pageNo) {
	}

	/** 조건 조회 3종(모두 필요, v1). */
	public record Lookups(Lookup basisAmount, Lookup licenseLimit, Lookup participationRegion) {

		public Lookups {
			Objects.requireNonNull(basisAmount, "basisAmount");
			Objects.requireNonNull(licenseLimit, "licenseLimit");
			Objects.requireNonNull(participationRegion, "participationRegion");
		}
	}

	private static Map<String, Object> ref(UUID apiCallId, int itemIndex, String field) {
		Map<String, Object> ref = new LinkedHashMap<>();
		ref.put("schema_version", 1);
		ref.put("api_call_id", apiCallId.toString());
		ref.put("record_locator", "/response/body/items/" + itemIndex);
		ref.put("source_field_path", "/" + field);
		ref.put("source_system", ObservedServiceNotice.SOURCE_SYSTEM);
		ref.put("operation_name", NoticeCanonicalPayload.LIST_OPERATION);
		ref.put("item_index", itemIndex);
		return ref;
	}
}
