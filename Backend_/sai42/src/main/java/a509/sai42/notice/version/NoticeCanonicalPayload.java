package a509.sai42.notice.version;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 003 {@code canonical_payload}와 {@code canonical_hash}(structure_version {@value #STRUCTURE_G2B_SERVC_V1}).
 *
 * <p><b>확정 범위만 담는다.</b> 항목은 원천 매핑이 확정된 기관·금액 다섯 개(ERD 024·025, 저장기와 같은 항목 ID)뿐이다.
 * 공고명·일정·계약방법 등은 canonical 매핑이 확정되지 않아 넣지 않는다(확정 후 structure_version을 올려 추가). 값은 정규화하지 않고
 * 원문을 그대로 둔다(일시·금액 정규화 규칙 미확정).</p>
 *
 * <ul>
 *   <li>항목: {@code {"value", "parse_status", "raw", "source_refs"}}. 원천 필드 없음(JSON null·요소 없음) → value·raw null,
 *       NOT_COLLECTED. 빈 문자열 → raw "", value null, SUCCEEDED. 그 밖 → value = raw, SUCCEEDED.</li>
 *   <li>기관 값은 {@code {"code", "name"}}(각 원문, 없으면 null). 코드·이름이 모두 원천에 없을 때만 NOT_COLLECTED.</li>
 *   <li>{@code canonical_hash} = {@code {"schema": structure_version, "items": {항목 ID: {"parse_status", "value"}}}}의
 *       {@link NoticeCanonicalJson} SHA-256(raw·source_refs 제외 — BE3 11-04 수용 정의).</li>
 *   <li>source_refs 원소는 공통 원천 위치 형식(schema_version 1, api_call_id, record_locator, source_field_path, source_system,
 *       operation_name, item_index).</li>
 * </ul>
 */
public final class NoticeCanonicalPayload {

	public static final String STRUCTURE_G2B_SERVC_V1 = "notice-canonical.g2b-servc.v1";
	/**
	 * v1 + 일정 세 항목(입찰서 제출 시작 {@code bidBeginDt}·입찰 마감 {@code bidClseDt}·개찰 {@code opengDt})과 공고 상세 원문 링크
	 * {@code bidNtceDtlUrl}(2026-11-05). 값은 v1과 같이 원문 그대로다(일시 해석은 123 opportunity_deadlines에서 한다).
	 */
	public static final String STRUCTURE_G2B_SERVC_V2 = "notice-canonical.g2b-servc.v2";
	public static final String SCHEDULE_BID_BEGIN = "schedule/BID_BEGIN";
	public static final String SCHEDULE_BID_CLOSE = "schedule/BID_CLOSE";
	public static final String SCHEDULE_OPENING = "schedule/OPENING";
	public static final String LINK_NOTICE_DETAIL = "link/NOTICE_DETAIL";
	static final String LIST_OPERATION = "getBidPblancListInfoServc";

	private final Map<String, Object> payload;
	private final String canonicalHash;

	private NoticeCanonicalPayload(Map<String, Object> payload, String canonicalHash) {
		this.payload = payload;
		this.canonicalHash = canonicalHash;
	}

	/**
	 * @param rawItem   응답 item 원문 객체(Jackson 일반 값). 필드 없음과 빈 문자열을 구분하려고 DTO 대신 원문을 쓴다
	 * @param apiCallId 항목을 받은 041 호출
	 * @param itemIndex 응답 {@code /response/body/items/{i}} 위치
	 */
	public static NoticeCanonicalPayload v1(Map<String, Object> rawItem, UUID apiCallId, int itemIndex) {
		Objects.requireNonNull(rawItem, "rawItem");
		Objects.requireNonNull(apiCallId, "apiCallId");
		Map<String, Object> items = new LinkedHashMap<>();
		Source source = new Source(apiCallId, itemIndex);
		items.put("organization/NOTICE_AGENCY", organization(rawItem, source, "ntceInsttCd", "ntceInsttNm"));
		items.put("organization/DEMAND_AGENCY", organization(rawItem, source, "dminsttCd", "dminsttNm"));
		items.put("amount/ESTIMATED_PRICE", text(rawItem, source, "presmptPrce"));
		items.put("amount/ALLOCATED_BUDGET", text(rawItem, source, "asignBdgtAmt"));
		items.put("amount/VAT", text(rawItem, source, "VAT"));
		return new NoticeCanonicalPayload(items, hash(STRUCTURE_G2B_SERVC_V1, items));
	}

	/** {@value #STRUCTURE_G2B_SERVC_V2}: v1 다섯 항목 + 일정 세 항목 + 공고 상세 원문 링크. 수집 경로가 쓰는 현재 구조다. */
	public static NoticeCanonicalPayload v2(Map<String, Object> rawItem, UUID apiCallId, int itemIndex) {
		Map<String, Object> items = new LinkedHashMap<>(v1(rawItem, apiCallId, itemIndex).payload);
		Source source = new Source(apiCallId, itemIndex);
		items.put(SCHEDULE_BID_BEGIN, text(rawItem, source, "bidBeginDt"));
		items.put(SCHEDULE_BID_CLOSE, text(rawItem, source, "bidClseDt"));
		items.put(SCHEDULE_OPENING, text(rawItem, source, "opengDt"));
		items.put(LINK_NOTICE_DETAIL, text(rawItem, source, "bidNtceDtlUrl"));
		return new NoticeCanonicalPayload(items, hash(STRUCTURE_G2B_SERVC_V2, items));
	}

	public Map<String, Object> payload() {
		return payload;
	}

	public String canonicalHash() {
		return canonicalHash;
	}

	static String hash(String structureVersion, Map<String, Object> items) {
		Map<String, Object> hashItems = new LinkedHashMap<>();
		items.forEach((id, item) -> {
			@SuppressWarnings("unchecked")
			Map<String, Object> fields = (Map<String, Object>) item;
			Map<String, Object> target = new LinkedHashMap<>();
			target.put("parse_status", fields.get("parse_status"));
			target.put("value", fields.get("value"));
			hashItems.put(id, target);
		});
		Map<String, Object> target = new LinkedHashMap<>();
		target.put("schema", structureVersion);
		target.put("items", hashItems);
		return NoticeCanonicalJson.sha256Hex(target);
	}

	private static Map<String, Object> text(Map<String, Object> rawItem, Source source, String field) {
		Object raw = rawItem.get(field);
		String status = raw == null ? "NOT_COLLECTED" : "SUCCEEDED";
		Object value = raw == null || "".equals(raw) ? null : raw;
		List<Object> refs = raw == null ? List.of() : List.of(source.ref(field));
		return item(value, status, raw, refs);
	}

	private static Map<String, Object> organization(Map<String, Object> rawItem, Source source, String codeField,
		String nameField) {
		Object code = rawItem.get(codeField);
		Object name = rawItem.get(nameField);
		if (code == null && name == null) {
			return item(null, "NOT_COLLECTED", null, List.of());
		}
		Map<String, Object> raw = new LinkedHashMap<>();
		raw.put("code", code);
		raw.put("name", name);
		Map<String, Object> value = new LinkedHashMap<>();
		value.put("code", "".equals(code) ? null : code);
		value.put("name", "".equals(name) ? null : name);
		List<Object> refs = new ArrayList<>();
		if (code != null) {
			refs.add(source.ref(codeField));
		}
		if (name != null) {
			refs.add(source.ref(nameField));
		}
		return item(value, "SUCCEEDED", raw, refs);
	}

	private static Map<String, Object> item(Object value, String status, Object raw, List<Object> refs) {
		Map<String, Object> item = new LinkedHashMap<>();
		item.put("value", value);
		item.put("parse_status", status);
		item.put("raw", raw);
		item.put("source_refs", refs);
		return item;
	}

	private record Source(UUID apiCallId, int itemIndex) {

		Map<String, Object> ref(String field) {
			Map<String, Object> ref = new LinkedHashMap<>();
			ref.put("schema_version", 1);
			ref.put("api_call_id", apiCallId.toString());
			ref.put("record_locator", "/response/body/items/" + itemIndex);
			ref.put("source_field_path", "/" + field);
			ref.put("source_system", ObservedServiceNotice.SOURCE_SYSTEM);
			ref.put("operation_name", LIST_OPERATION);
			ref.put("item_index", itemIndex);
			return ref;
		}
	}
}
