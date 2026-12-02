package a509.sai42.notice.version;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 003 {@code input_components_json} 값과 그 해시 {@code input_hash}(ERD 2026-11-04 003 계약, 보고서 13-3).
 *
 * <ul>
 *   <li>모양: {@code {"schema": schema_version, "components": {구성 요소: {"status", "content_sha256"}}}}</li>
 *   <li>구성 요소 키(BE2 매핑): {@value #LIST_ITEM}(목록 항목)·{@value #BASIS_AMOUNT}(기초금액)·{@value #LICENSE_LIMIT}(면허제한)·
 *       {@value #PARTICIPATION_REGION}(참가가능지역). 첨부 목록은 넣지 않는다(ERD).</li>
 *   <li>status: COLLECTED(content_sha256 = 64자 소문자 16진) / EMPTY·NOT_COLLECTED·FAILED(content_sha256 = JSON null)</li>
 *   <li>{@code input_hash} = 이 객체 전체의 {@link NoticeCanonicalJson} SHA-256. 저장된 값으로 다시 계산해 검증할 수 있다.</li>
 * </ul>
 *
 * <p>구성 요소 원문 해시: 목록 항목은 응답 item 객체 1건을 {@code [item]}으로 감싼 정규 JSON의 해시({@link #listItemSha256}).
 * 조건 조회는 모든 페이지의 {@code <item>} 직계 자식 {요소명: 텍스트} 원문 맵을 모아 각 원소의 정규 JSON 바이트 오름차순으로 정렬한
 * 배열(중복 유지)의 해시({@link #lookupSha256}, 2026-11-04 사용자 결정 — 13-3 규칙을 XML에 적용). 정상 0건은 EMPTY(해시 null).</p>
 */
public record NoticeInputComponents(String schema, Map<String, Component> components) {

	/** 나라장터 용역 공고 입력 v1 schema_version. */
	public static final String SCHEMA_G2B_SERVC_V1 = "notice-input.g2b-servc.v1";
	public static final String LIST_ITEM = "list_item";
	public static final String BASIS_AMOUNT = "basis_amount";
	public static final String LICENSE_LIMIT = "license_limit";
	public static final String PARTICIPATION_REGION = "participation_region";
	public static final List<String> KEYS = List.of(LIST_ITEM, BASIS_AMOUNT, LICENSE_LIMIT, PARTICIPATION_REGION);

	private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

	public NoticeInputComponents {
		if (schema == null || schema.isBlank()) {
			throw new IllegalArgumentException("schema는 비어 있을 수 없습니다.");
		}
		Objects.requireNonNull(components, "components");
		if (!components.keySet().equals(java.util.Set.copyOf(KEYS))) {
			throw new IllegalArgumentException("구성 요소는 " + KEYS + " 네 개여야 합니다: " + components.keySet());
		}
		Map<String, Component> ordered = new LinkedHashMap<>();
		for (String key : KEYS) {
			ordered.put(key, Objects.requireNonNull(components.get(key), key));
		}
		components = java.util.Collections.unmodifiableMap(ordered);
	}

	/** 목록 항목만 받은 시점(조건 조회 3종 미수집). */
	public static NoticeInputComponents listItemOnly(String schema, String listItemSha256) {
		Map<String, Component> components = new LinkedHashMap<>();
		components.put(LIST_ITEM, Component.collected(listItemSha256));
		components.put(BASIS_AMOUNT, Component.of(Status.NOT_COLLECTED));
		components.put(LICENSE_LIMIT, Component.of(Status.NOT_COLLECTED));
		components.put(PARTICIPATION_REGION, Component.of(Status.NOT_COLLECTED));
		return new NoticeInputComponents(schema, components);
	}

	/** 목록 항목과 조건 조회 3종 상태로 만든다. */
	public static NoticeInputComponents of(String schema, String listItemSha256, Component basisAmount,
		Component licenseLimit, Component participationRegion) {
		Map<String, Component> components = new LinkedHashMap<>();
		components.put(LIST_ITEM, Component.collected(listItemSha256));
		components.put(BASIS_AMOUNT, basisAmount);
		components.put(LICENSE_LIMIT, licenseLimit);
		components.put(PARTICIPATION_REGION, participationRegion);
		return new NoticeInputComponents(schema, components);
	}

	/**
	 * 조건 조회 1종의 원문 해시. 모든 페이지 item을 모아 각 원소의 정규 JSON 바이트로 오름차순 정렬하고(같은 내용 중복은 유지)
	 * 그 배열의 정규 JSON SHA-256. 페이지·응답 순서와 무관하다.
	 */
	public static String lookupSha256(List<Map<String, String>> allItems) {
		Objects.requireNonNull(allItems, "allItems");
		if (allItems.isEmpty()) {
			throw new IllegalArgumentException("정상 0건은 해시 없이 EMPTY로 둔다.");
		}
		List<Map<String, String>> sorted = new java.util.ArrayList<>(allItems);
		sorted.sort((a, b) -> java.util.Arrays.compareUnsigned(NoticeCanonicalJson.serialize(a),
			NoticeCanonicalJson.serialize(b)));
		return NoticeCanonicalJson.sha256Hex(sorted);
	}

	/** 목록 항목 구성 요소 값. */
	public Component listItem() {
		return components.get(LIST_ITEM);
	}

	/** 응답 item 객체(Jackson 일반 값) 1건의 목록 항목 원문 해시. */
	public static String listItemSha256(Map<String, Object> rawItem) {
		Objects.requireNonNull(rawItem, "rawItem");
		return NoticeCanonicalJson.sha256Hex(List.of(rawItem));
	}

	/** 저장·해시 대상 JSON 값. */
	public Map<String, Object> toJson() {
		Map<String, Object> componentJson = new LinkedHashMap<>();
		components.entrySet().stream().sorted(Comparator.comparing(Map.Entry::getKey)).forEach(entry -> {
			Map<String, Object> value = new LinkedHashMap<>();
			value.put("status", entry.getValue().status().name());
			value.put("content_sha256", entry.getValue().contentSha256());
			componentJson.put(entry.getKey(), value);
		});
		Map<String, Object> json = new LinkedHashMap<>();
		json.put("schema", schema);
		json.put("components", componentJson);
		return json;
	}

	/** input_hash. */
	public String inputHash() {
		return NoticeCanonicalJson.sha256Hex(toJson());
	}

	public enum Status {
		COLLECTED, EMPTY, NOT_COLLECTED, FAILED
	}

	public record Component(Status status, String contentSha256) {

		public Component {
			Objects.requireNonNull(status, "status");
			if (status == Status.COLLECTED) {
				if (contentSha256 == null || !SHA256.matcher(contentSha256).matches()) {
					throw new IllegalArgumentException("COLLECTED는 64자 소문자 16진 content_sha256이 필요합니다.");
				}
			} else if (contentSha256 != null) {
				throw new IllegalArgumentException(status + "의 content_sha256은 null이어야 합니다.");
			}
		}

		public static Component collected(String contentSha256) {
			return new Component(Status.COLLECTED, contentSha256);
		}

		public static Component of(Status status) {
			return new Component(status, null);
		}
	}
}
