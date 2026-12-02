package a509.sai42.notice.basic;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.notice.version.NoticeDraftInputs.Lookups;
import tools.jackson.databind.json.JsonMapper;

/**
 * 조건 조회 결과 중 면허 제한(ERD 028·029·030)·참가 가능 지역(020)을 공고 버전(003 DRAFT)의 하위 행으로 저장한다
 * (2026-11-05 보완). 기초금액(017)은 이번 범위가 아니다.
 *
 * <ul>
 *   <li><b>면허 제한</b>: {@code lmtGrpNo}마다 그룹 1행(028 {@code notice_license_limit_group}, 그룹 안 결합 OR — API 명세
 *       "그룹 내 OR, 그룹 간 AND"), 그룹 안 {@code lmtSno}마다 제한 항목 1행(029 {@code notice_license_limit}, 원문
 *       {@code lcnsLmtNm}·등록일시·원천 필드 전체를 {@code raw_values_json}에 보존), 항목마다 허용 업종 행(030
 *       {@code notice_allowed_industry}): 순서 0은 {@code lcnsLmtNm} 자신, 1부터는 {@code permsnIndstrytyList}
 *       ({@code [업종명/코드],[...]})의 각 업종. 한 항목 안의 허용 업종끼리도 OR이다.
 *       "업종명/코드"를 마지막 '/'로 나눠 이름·코드를 넣고, 형식이 다르면 이름·코드 없이 원문({@code source_token})만 두고 FAILED.
 *       그룹 번호가 비면 그룹을 확정할 수 없어 {@code UNKNOWN} 그룹에 넣고 {@code review_required = true}.
 *       {@code indstrytyMfrcFldList}(주력 분야)는 쪼개지 않고 029 {@code raw_values_json}에만 둔다.</li>
 *   <li><b>참가 가능 지역</b>: {@code lmtSno}마다 1행(020 {@code notice_region_limit}). 지역 이름이 비면 행을 만들지 않는다.
 *       지역 코드는 원천에 없어 NULL.</li>
 *   <li><b>DRAFT만</b>: 호출자({@code NoticeCollectionService})가 DRAFT일 때만 같은 TX에서 부른다. 같은 키는 값만 갱신하고, 이번
 *       조회에 없는 키는 지운다(조건 조회 결과만 바뀐 DRAFT 갱신 경로). 같은 입력을 다시 쓰면 행은 그대로다. FK가 RESTRICT라
 *       030 → 029 → 028 순으로 지운다.</li>
 *   <li>조회가 EMPTY(정상 0건)면 그 종류의 행이 없다. 행이 없다는 것만으로 "제한 없음"이 확인된 것은 아니며, 구분은 003
 *       {@code input_components_json}의 상태(COLLECTED·EMPTY)로 한다.</li>
 * </ul>
 */
@org.springframework.stereotype.Component
public class NoticeRestrictionWriter {

	public static final String LICENSE_OPERATION = "getBidPblancListInfoLicenseLimit";
	public static final String REGION_OPERATION = "getBidPblancListInfoPrtcptPsblRgn";
	static final String UNKNOWN_GROUP = "UNKNOWN";

	private static final Pattern BRACKETED = Pattern.compile("\\[([^\\]]*)]");

	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper jsonMapper;
	private final NoticeBaseAmountWriter baseAmounts;

	public NoticeRestrictionWriter(NamedParameterJdbcTemplate jdbc, JsonMapper jsonMapper,
		NoticeBaseAmountWriter baseAmounts) {
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
		this.baseAmounts = baseAmounts;
	}

	@Transactional(propagation = Propagation.MANDATORY)
	public Result write(UUID revisionId, Lookups lookups) {
		Objects.requireNonNull(revisionId, "revisionId");
		Objects.requireNonNull(lookups, "lookups");
		String status = jdbc.queryForObject("SELECT revision_status FROM opportunity_revision WHERE id = :id FOR SHARE",
			new MapSqlParameterSource("id", revisionId), String.class);
		if (!"DRAFT".equals(status)) {
			throw new IllegalStateException("확정된 공고 버전에는 제한 조건을 쓸 수 없습니다: " + revisionId);
		}
		int limits = writeLicenses(revisionId, lookups.licenseLimit().items());
		int regions = writeRegions(revisionId, lookups.participationRegion().items());
		int amounts = baseAmounts.write(revisionId, lookups.basisAmount().items());
		return new Result(limits, regions, amounts);
	}

	/**
	 * 이 저장이 생기기 전에 확정된 FINALIZED 버전에 제한 행을 채운다(2026-11-05). 호출자가 다시 받은 조건 조회의 해시가 버전에 봉인된
	 * 구성 요소 해시와 같음을 확인한 뒤 부른다 — 봉인된 입력에서 나온 파생 행만 넣고 봉인 값(003)은 바꾸지 않는다.
	 * <b>그 종류의 행이 하나도 없을 때만</b> 넣고, 있으면 건드리지 않는다(갱신·삭제 없음). 종류별로 따로 판단한다.
	 *
	 * @param licenseItems 면허 제한 항목 원문(채우지 않으면 null)
	 * @param regionItems  참가 가능 지역 항목 원문(채우지 않으면 null)
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public Result fillSealed(UUID revisionId, List<Map<String, String>> licenseItems,
		List<Map<String, String>> regionItems) {
		return fillSealed(revisionId, licenseItems, regionItems, null);
	}

	/** {@link #fillSealed(UUID, List, List)} + 기초금액(017). @param baseItems 기초금액 항목 원문(채우지 않으면 null) */
	@Transactional(propagation = Propagation.MANDATORY)
	public Result fillSealed(UUID revisionId, List<Map<String, String>> licenseItems,
		List<Map<String, String>> regionItems, List<Map<String, String>> baseItems) {
		Objects.requireNonNull(revisionId, "revisionId");
		String status = jdbc.queryForObject("SELECT revision_status FROM opportunity_revision WHERE id = :id FOR UPDATE",
			new MapSqlParameterSource("id", revisionId), String.class);
		if (!"FINALIZED".equals(status)) {
			throw new IllegalStateException("확정 버전만 채울 수 있습니다: " + revisionId);
		}
		MapSqlParameterSource rev = new MapSqlParameterSource("rev", revisionId);
		int limits = 0;
		if (licenseItems != null && !exists("notice_license_limit_group", rev)) {
			limits = writeLicenses(revisionId, licenseItems);
		}
		int regions = 0;
		if (regionItems != null && !exists("notice_region_limit", rev)) {
			regions = writeRegions(revisionId, regionItems);
		}
		int amounts = 0;
		if (baseItems != null && !baseAmounts.exists(revisionId)) {
			amounts = baseAmounts.write(revisionId, baseItems);
		}
		return new Result(limits, regions, amounts);
	}

	private boolean exists(String table, MapSqlParameterSource rev) {
		return Boolean.TRUE.equals(jdbc.queryForObject(
			"SELECT EXISTS (SELECT 1 FROM " + table + " WHERE opportunity_revision_id = :rev)", rev, Boolean.class));
	}

	private int writeLicenses(UUID revisionId, List<Map<String, String>> items) {
		Map<String, List<Map<String, String>>> byGroup = new LinkedHashMap<>();
		for (Map<String, String> item : items) {
			if (isBlank(item.get("lcnsLmtNm"))) {
				continue;
			}
			String groupNo = blankToEmpty(item.get("lmtGrpNo"));
			byGroup.computeIfAbsent(groupNo.isEmpty() ? UNKNOWN_GROUP : groupNo, k -> new ArrayList<>()).add(item);
		}
		Set<String> keptGroups = new LinkedHashSet<>();
		int count = 0;
		for (Map.Entry<String, List<Map<String, String>>> group : byGroup.entrySet()) {
			String groupItemId = "license/" + group.getKey();
			keptGroups.add(groupItemId);
			UUID groupId = jdbc.queryForObject("""
				INSERT INTO notice_license_limit_group (id, opportunity_revision_id, source_group_no, logical_operator,
				                                        review_required, canonical_item_id)
				VALUES (:id, :rev, :groupNo, 'OR', :review, :itemId)
				ON CONFLICT (opportunity_revision_id, canonical_item_id) DO UPDATE SET review_required = EXCLUDED.review_required
				RETURNING id
				""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("rev", revisionId)
				.addValue("groupNo", group.getKey()).addValue("review", UNKNOWN_GROUP.equals(group.getKey()))
				.addValue("itemId", groupItemId), UUID.class);
			Set<String> keptLimits = new LinkedHashSet<>();
			int order = 0;
			for (Map<String, String> item : group.getValue()) {
				String serial = blankToEmpty(item.get("lmtSno"));
				String limitNo = serial.isEmpty() ? "order-" + order : serial;
				String limitItemId = groupItemId + "/" + limitNo;
				keptLimits.add(limitItemId);
				Instant registered = NoticeBasicDataWriter.parseG2bDateTime(blankToEmpty(item.get("rgstDt"))).orElse(null);
				UUID limitId = jdbc.queryForObject("""
					INSERT INTO notice_license_limit (id, notice_license_limit_group_id, source_limit_no, license_limit_name,
					                                  source_registered_at, canonical_item_id, raw_values_json)
					VALUES (:id, :group, :limitNo, :name, :registered, :itemId, CAST(:raw AS jsonb))
					ON CONFLICT (notice_license_limit_group_id, canonical_item_id) DO UPDATE SET
					    license_limit_name = EXCLUDED.license_limit_name, source_registered_at = EXCLUDED.source_registered_at,
					    raw_values_json = EXCLUDED.raw_values_json
					RETURNING id
					""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("group", groupId)
					.addValue("limitNo", limitNo).addValue("name", item.get("lcnsLmtNm").strip())
					.addValue("registered", registered == null ? null : Timestamp.from(registered))
					.addValue("itemId", limitItemId).addValue("raw", rawValues(item)), UUID.class);
				writeIndustries(limitId, item);
				order++;
				count++;
			}
			deleteLimitsExcept("notice_license_limit_group_id = :owner", new MapSqlParameterSource("owner", groupId),
				keptLimits);
		}
		// 이번 조회에 없는 그룹: 업종 → 항목 → 그룹 순으로 지운다
		String missingGroups = "SELECT id FROM notice_license_limit_group WHERE opportunity_revision_id = :rev"
			+ " AND NOT (canonical_item_id = ANY (CAST(:kept AS text[])))";
		MapSqlParameterSource params = new MapSqlParameterSource("rev", revisionId)
			.addValue("kept", keptGroups.toArray(String[]::new));
		deleteLimitsExcept("notice_license_limit_group_id IN (" + missingGroups + ")", params, Set.of());
		jdbc.update("DELETE FROM notice_license_limit_group WHERE id IN (" + missingGroups + ")", params);
		return count;
	}

	/** 순서 0: lcnsLmtNm, 1부터: permsnIndstrytyList의 각 [업종명/코드]. */
	private void writeIndustries(UUID limitId, Map<String, String> item) {
		List<String> tokens = new ArrayList<>();
		tokens.add(item.get("lcnsLmtNm").strip());
		tokens.addAll(permittedIndustries(item.get("permsnIndstrytyList")));
		Set<String> kept = new LinkedHashSet<>();
		for (int order = 0; order < tokens.size(); order++) {
			String raw = tokens.get(order);
			String itemId = order == 0 ? "license" : "permitted/" + order;
			kept.add(itemId);
			Optional<String[]> parsed = splitNameCode(raw);
			jdbc.update("""
				INSERT INTO notice_allowed_industry (id, notice_license_limit_id, item_order, industry_code, industry_name,
				                                     industry_field_name, parse_status, source_token, canonical_item_id)
				VALUES (:id, :limit, :order, :code, :name, NULL, :status, :raw, :itemId)
				ON CONFLICT (notice_license_limit_id, canonical_item_id) DO UPDATE SET item_order = EXCLUDED.item_order,
				    industry_code = EXCLUDED.industry_code, industry_name = EXCLUDED.industry_name,
				    parse_status = EXCLUDED.parse_status, source_token = EXCLUDED.source_token
				""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("limit", limitId)
				.addValue("order", order).addValue("code", parsed.map(p -> p[1]).orElse(null))
				.addValue("name", parsed.map(p -> p[0]).orElse(null))
				.addValue("status", parsed.isPresent() ? "SUCCEEDED" : "FAILED").addValue("raw", raw)
				.addValue("itemId", itemId));
		}
		jdbc.update("DELETE FROM notice_allowed_industry WHERE notice_license_limit_id = :limit"
				+ " AND NOT (canonical_item_id = ANY (CAST(:kept AS text[])))",
			new MapSqlParameterSource("limit", limitId).addValue("kept", kept.toArray(String[]::new)));
	}

	/** {@code ownerCondition}에 맞는 029 중 {@code kept}에 없는 항목을 하위 030부터 지운다. */
	private void deleteLimitsExcept(String ownerCondition, MapSqlParameterSource params, Set<String> kept) {
		String missing = "SELECT id FROM notice_license_limit WHERE " + ownerCondition
			+ " AND NOT (canonical_item_id = ANY (CAST(:keptLimits AS text[])))";
		params.addValue("keptLimits", kept.toArray(String[]::new));
		jdbc.update("DELETE FROM notice_allowed_industry WHERE notice_license_limit_id IN (" + missing + ")", params);
		jdbc.update("DELETE FROM notice_license_limit WHERE id IN (" + missing + ")", params);
	}

	private int writeRegions(UUID revisionId, List<Map<String, String>> items) {
		Set<String> kept = new LinkedHashSet<>();
		int order = 0;
		for (Map<String, String> item : items) {
			String name = item.get("prtcptPsblRgnNm");
			if (isBlank(name)) {
				order++;
				continue;
			}
			String serial = blankToEmpty(item.get("lmtSno"));
			String limitNo = serial.isEmpty() ? "order-" + order : serial;
			String itemId = "region/" + limitNo;
			kept.add(itemId);
			Instant registered = NoticeBasicDataWriter.parseG2bDateTime(blankToEmpty(item.get("rgstDt"))).orElse(null);
			jdbc.update("""
				INSERT INTO notice_region_limit (id, opportunity_revision_id, source_limit_no, region_code, region_name,
				                                 business_division_name, source_registered_at, parse_status, canonical_item_id)
				VALUES (:id, :rev, :limitNo, NULL, :name, :division, :registered, 'SUCCEEDED', :itemId)
				ON CONFLICT (opportunity_revision_id, canonical_item_id) DO UPDATE SET region_name = EXCLUDED.region_name,
				    business_division_name = EXCLUDED.business_division_name,
				    source_registered_at = EXCLUDED.source_registered_at
				""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("rev", revisionId)
				.addValue("limitNo", limitNo).addValue("name", name.strip())
				.addValue("division", isBlank(item.get("bsnsDivNm")) ? null : item.get("bsnsDivNm"))
				.addValue("registered", registered == null ? null : Timestamp.from(registered)).addValue("itemId", itemId));
			order++;
		}
		jdbc.update("DELETE FROM notice_region_limit WHERE opportunity_revision_id = :rev"
				+ " AND NOT (canonical_item_id = ANY (CAST(:kept AS text[])))",
			new MapSqlParameterSource("rev", revisionId).addValue("kept", kept.toArray(String[]::new)));
		return kept.size();
	}

	/** 029 raw_values_json(fn_check_raw_values_json 형식): 원천 필드 중 값이 있는 것만, 원문 문자열 그대로. */
	private String rawValues(Map<String, String> item) {
		Map<String, String> values = new LinkedHashMap<>();
		item.forEach((key, value) -> {
			if (key != null && value != null && !value.isBlank()) {
				values.put(key, value);
			}
		});
		Map<String, Object> doc = new LinkedHashMap<>();
		doc.put("schema_version", 1);
		doc.put("parse_status", "SUCCEEDED");
		doc.put("source_format", "XML");
		doc.put("values", values);
		return jsonMapper.writeValueAsString(doc);
	}

	/** {@code [업종명/코드],[...]} → 각 괄호 안 문자열(빈 것 제외). 괄호가 없으면 전체를 한 업종으로 본다. */
	static List<String> permittedIndustries(String list) {
		if (isBlank(list)) {
			return List.of();
		}
		List<String> result = new ArrayList<>();
		Matcher matcher = BRACKETED.matcher(list);
		while (matcher.find()) {
			String token = matcher.group(1).strip();
			if (!token.isEmpty()) {
				result.add(token);
			}
		}
		if (result.isEmpty() && !list.contains("[")) {
			result.add(list.strip());
		}
		return result;
	}

	/** "업종명/코드" → [이름, 코드]. 마지막 '/' 기준, 양쪽이 비면 empty(원문만 보존). */
	static Optional<String[]> splitNameCode(String raw) {
		String text = raw.strip();
		int slash = text.lastIndexOf('/');
		if (slash <= 0 || slash == text.length() - 1) {
			return Optional.empty();
		}
		String name = text.substring(0, slash).strip();
		String code = text.substring(slash + 1).strip();
		return name.isEmpty() || code.isEmpty() ? Optional.empty() : Optional.of(new String[] {name, code});
	}

	private static boolean isBlank(String value) {
		return value == null || value.isBlank();
	}

	private static String blankToEmpty(String value) {
		return value == null ? "" : value.strip();
	}

	/**
	 * @param licenseLimits 저장한 면허 제한 항목(029) 수
	 * @param regions       저장한 지역 행 수
	 * @param baseAmounts   저장한 기초금액(017) 행 수
	 */
	public record Result(int licenseLimits, int regions, int baseAmounts) {
	}
}
