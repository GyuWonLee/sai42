package a509.sai42.notice.basic;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.integration.procurement.notice.BidNoticeApiClient;
import a509.sai42.integration.procurement.notice.dto.ServiceNoticeItem;
import a509.sai42.notice.version.ObservedServiceNotice;
import tools.jackson.databind.json.JsonMapper;

/**
 * 나라장터 용역 공고 1건의 기관·금액 원천 값을 공고 버전(003 DRAFT)의 하위 행으로 저장한다(ERD 023·024·025).
 *
 * <p><b>확정 매핑만 쓴다</b>(docs/backend/service-rules.md 6-1, ERD 2.4·024·025):</p>
 * <ul>
 *   <li>024 NOTICE_AGENCY ← {@code ntceInsttCd}·{@code ntceInsttNm}, DEMAND_AGENCY ← {@code dminsttCd}·{@code dminsttNm}.
 *       원천 코드·이름 원문을 024에 보존한다. 코드가 있으면 기관 원장 023((source_system, organization_code) 공유)에
 *       연결하고, 코드가 없으면 원장 없이 이름만 저장한다(V202611032000_02, ERD 담당 수용 2026-11-03). 임의 코드는 만들지 않는다.</li>
 *   <li>025 ESTIMATED_PRICE ← {@code presmptPrce}(추정가격), ALLOCATED_BUDGET ← {@code asignBdgtAmt}(배정예산),
 *       VAT ← {@code VAT}(부가가치세). 세 금액을 합치거나 서로 대체하지 않고 원문은 {@code amount_raw}에 보존한다.</li>
 * </ul>
 *
 * <p><b>하지 않는 것</b>: 응답의 "기관"·"추정금액"이 위 중 무엇인지 고르지 않는다(7.1·7.2 미합의). 통화는 원천이 알려 주지
 * 않으므로 추정하지 않는다(currency NULL). 원천 값이 비었거나 기관 이름이 없으면 행을 만들지 않고 결과에 그 사유를 남긴다.
 * 행이 없다는 사실만으로 "없음"이 확인된 것은 아니다. VAT "0"은 0원으로 저장되며 VAT 필드 없음·빈 값과 구분된다.</p>
 *
 * <p><b>버전 보호</b>: 하위 행은 003이 DRAFT일 때만 쓴다(ERD 1.2: 부모 FOR SHARE 후 상태 확인, FINALIZED 하위 쓰기 거절).
 * 공고 버전 생성과 같은 트랜잭션 안에서 불러야 하므로 트랜잭션이 없으면 거절한다. 같은 버전에 다시 쓰면 같은 값은 그대로 두고,
 * 다른 값은 덮어쓰지 않고 거절한다.</p>
 *
 * <p>{@code canonical_item_id}는 BE2 잠정 키({@code organization/역할}, {@code amount/종류})다. 003 canonical 계약이
 * 합의되면 그 항목 ID와 맞춘다.</p>
 */
@Component
public class NoticeBasicDataWriter {

	static final String RECORD_LOCATOR_PREFIX = "/response/body/items/";
	/** 대표 마감 정책 v1(BE2 잠정, 2026-11-05): 입찰 마감 일시 하나를 필수 마감으로 본다. */
	public static final String DEADLINE_POLICY_VERSION = "notice-deadline/v1";
	static final String G2B_DATETIME_PATTERN = "yyyy-MM-dd HH:mm:ss";
	static final DateTimeFormatter G2B_DATETIME = DateTimeFormatter.ofPattern(G2B_DATETIME_PATTERN);
	static final ZoneId G2B_ZONE = ZoneId.of("Asia/Seoul");

	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper jsonMapper;
	private final NoticeRestrictionWriter restrictions;

	public NoticeBasicDataWriter(NamedParameterJdbcTemplate jdbc, JsonMapper jsonMapper,
		NoticeRestrictionWriter restrictions) {
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
		this.restrictions = restrictions;
	}

	/**
	 * 조건 조회 결과의 면허 제한·참가 가능 지역 저장({@link NoticeRestrictionWriter}). {@link #write}와 같은 TX에서 DRAFT일 때 부른다.
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public NoticeRestrictionWriter.Result writeRestrictions(UUID revisionId,
		a509.sai42.notice.version.NoticeDraftInputs.Lookups lookups) {
		return restrictions.write(revisionId, lookups);
	}

	/**
	 * @param revisionId 같은 공고·차수의 DRAFT 003
	 * @param item       그 버전을 만든 원천 응답 항목
	 * @param source     항목을 받은 호출(041)과 응답 안 위치
	 * @throws IllegalArgumentException 버전이 없거나 공고번호·차수가 원천과 다름
	 * @throws IllegalStateException    버전이 DRAFT가 아님, 또는 이미 저장된 값과 다른 값
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public Result write(UUID revisionId, ServiceNoticeItem item, SourceRecord source) {
		Objects.requireNonNull(revisionId, "revisionId");
		Objects.requireNonNull(item, "item");
		Objects.requireNonNull(source, "source");
		lockDraft(revisionId, item);
		List<ItemResult> results = new ArrayList<>();
		results.add(organization(revisionId, OrganizationRole.NOTICE_AGENCY, item.ntceInsttCd(), item.ntceInsttNm(),
			source));
		results.add(organization(revisionId, OrganizationRole.DEMAND_AGENCY, item.dminsttCd(), item.dminsttNm(),
			source));
		results.add(amount(revisionId, AmountType.ESTIMATED_PRICE, item.presmptPrce()));
		results.add(amount(revisionId, AmountType.ALLOCATED_BUDGET, item.asignBdgtAmt()));
		results.add(amount(revisionId, AmountType.VAT, item.vat()));
		results.add(schedule(revisionId, Schedule.BID_BEGIN, item.bidBeginDt()));
		results.add(schedule(revisionId, Schedule.BID_CLOSE, item.bidClseDt()));
		results.add(schedule(revisionId, Schedule.OPENING, item.opengDt()));
		results.add(schedule(revisionId, Schedule.REGISTRATION, item.bidQlfctRgstDt()));
		return new Result(revisionId, results);
	}

	/**
	 * 123 opportunity_deadlines 한 행. 원문은 {@code schedule_raw}에 그대로 두고, {@value #G2B_DATETIME_PATTERN} 형식이면
	 * Asia/Seoul로 해석해 SUCCEEDED, 아니면 시각 없이 FAILED로 남긴다(임의 보정 없음). 빈 값·필드 없음은 행을 만들지 않는다.
	 * 대표 마감 정책 {@value #DEADLINE_POLICY_VERSION}: 입찰 마감({@code bidClseDt})만 필수(is_required TRUE) 마감 후보이고,
	 * 시작·개찰은 참고 일정이라 필수 여부를 판정하지 않는다(NULL).
	 */
	private ItemResult schedule(UUID revisionId, Schedule schedule, String raw) {
		String itemId = schedule.itemId;
		if (isBlank(raw)) {
			return new ItemResult(itemId, absent(raw, null));
		}
		Optional<Instant> at = parseG2bDateTime(raw);
		Instant startsAt = schedule.endsAt ? null : at.orElse(null);
		Instant endsAt = schedule.endsAt ? at.orElse(null) : null;
		int inserted = jdbc.update("""
			INSERT INTO opportunity_deadlines (id, opportunity_revision_id, item_id, source_schedule_key, schedule_type,
			    starts_at, ends_at, timezone_name, is_required, requirement_policy_version, source_field, canonical_path,
			    schedule_raw, interpretation_status)
			VALUES (:id, :rev, :itemId, :key, :type, :startsAt, :endsAt, :zone, :required, :policy, :field, :path, :raw,
			        :status)
			ON CONFLICT (opportunity_revision_id, source_schedule_key) DO NOTHING
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("rev", revisionId)
			.addValue("itemId", itemId).addValue("key", schedule.sourceField).addValue("type", schedule.scheduleType)
			.addValue("startsAt", startsAt == null ? null : Timestamp.from(startsAt))
			.addValue("endsAt", endsAt == null ? null : Timestamp.from(endsAt))
			.addValue("zone", G2B_ZONE.getId()).addValue("required", schedule.required)
			.addValue("policy", schedule.required == null ? null : DEADLINE_POLICY_VERSION)
			.addValue("field", "/" + schedule.sourceField).addValue("path", "/" + itemId).addValue("raw", raw)
			.addValue("status", at.isPresent() ? "SUCCEEDED" : "FAILED"));
		if (inserted == 1) {
			return new ItemResult(itemId, at.isPresent() ? Outcome.STORED : Outcome.STORED_RAW_ONLY);
		}
		String existing = jdbc.queryForObject("""
			SELECT schedule_raw FROM opportunity_deadlines
			WHERE opportunity_revision_id = :rev AND source_schedule_key = :key
			""", new MapSqlParameterSource().addValue("rev", revisionId).addValue("key", schedule.sourceField),
			String.class);
		if (!raw.equals(existing)) {
			throw new IllegalStateException("이미 저장된 일정과 다릅니다: " + revisionId + " " + itemId);
		}
		return new ItemResult(itemId, Outcome.ALREADY_STORED);
	}

	/** 나라장터 일시 원문({@value #G2B_DATETIME_PATTERN}, 한국 시간). 형식이 다르면 empty(보정하지 않음). */
	public static Optional<Instant> parseG2bDateTime(String raw) {
		try {
			return Optional.of(LocalDateTime.parse(raw.strip(), G2B_DATETIME).atZone(G2B_ZONE).toInstant());
		} catch (DateTimeParseException e) {
			return Optional.empty();
		}
	}

	private void lockDraft(UUID revisionId, ServiceNoticeItem item) {
		List<Map<String, Object>> rows = jdbc.queryForList("""
			SELECT r.revision_status, r.source_notice_order, o.notice_no, o.source_system
			FROM opportunity_revision r JOIN opportunity o ON o.id = r.opportunity_id
			WHERE r.id = :id
			FOR SHARE OF r
			""", new MapSqlParameterSource("id", revisionId));
		if (rows.isEmpty()) {
			throw new IllegalArgumentException("공고 버전이 없습니다: " + revisionId);
		}
		Map<String, Object> row = rows.getFirst();
		if (!ObservedServiceNotice.SOURCE_SYSTEM.equals(row.get("source_system"))
			|| !Objects.equals(row.get("notice_no"), item.bidNtceNo())
			|| !Objects.equals(row.get("source_notice_order"), item.bidNtceOrd())) {
			throw new IllegalArgumentException("공고 버전과 원천 항목의 공고번호·차수가 다릅니다: " + revisionId);
		}
		if (!"DRAFT".equals(row.get("revision_status"))) {
			throw new IllegalStateException("확정된 공고 버전에는 기본 데이터를 쓸 수 없습니다: " + revisionId);
		}
	}

	private ItemResult organization(UUID revisionId, OrganizationRole role, String codeRaw, String nameRaw,
		SourceRecord source) {
		String itemId = "organization/" + role.name();
		boolean hasCode = !isBlank(codeRaw);
		boolean hasName = !isBlank(nameRaw);
		if (!hasCode && !hasName) {
			return new ItemResult(itemId, absent(codeRaw, nameRaw));
		}
		if (!hasName) {
			return new ItemResult(itemId, Outcome.NOT_STORED_NAME_MISSING);
		}
		// 코드가 있으면 원장 연결, 없으면 원장 없이 이름만(임의 코드 발급 금지)
		String sourceCode = hasCode ? codeRaw : null;
		UUID organizationId = hasCode ? publicOrganization(codeRaw.strip(), nameRaw, role, source) : null;
		int inserted = jdbc.update("""
			INSERT INTO notice_organization (id, public_organization_id, opportunity_revision_id, role,
			                                 source_organization_name, source_organization_code, canonical_item_id)
			VALUES (:id, :org, :rev, :role, :name, :code, :itemId)
			ON CONFLICT (opportunity_revision_id, canonical_item_id) DO NOTHING
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("org", organizationId)
			.addValue("rev", revisionId).addValue("role", role.name()).addValue("name", nameRaw)
			.addValue("code", sourceCode).addValue("itemId", itemId));
		Outcome stored = hasCode ? Outcome.STORED : Outcome.STORED_WITHOUT_REGISTRY;
		if (inserted == 1) {
			return new ItemResult(itemId, stored);
		}
		Map<String, Object> existing = jdbc.queryForMap("""
			SELECT public_organization_id, role, source_organization_name, source_organization_code
			FROM notice_organization
			WHERE opportunity_revision_id = :rev AND canonical_item_id = :itemId
			""", new MapSqlParameterSource().addValue("rev", revisionId).addValue("itemId", itemId));
		if (!Objects.equals(organizationId, existing.get("public_organization_id"))
			|| !role.name().equals(existing.get("role"))
			|| !nameRaw.equals(existing.get("source_organization_name"))
			|| !Objects.equals(sourceCode, existing.get("source_organization_code"))) {
			throw new IllegalStateException("이미 저장된 기관과 다릅니다: " + revisionId + " " + itemId);
		}
		return new ItemResult(itemId, Outcome.ALREADY_STORED);
	}

	// 023은 공고들이 공유한다. 이미 있으면 그 행을 쓰고 이름을 바꾸지 않는다(공고별 원문 이름은 024에 남는다)
	private UUID publicOrganization(String code, String name, OrganizationRole role, SourceRecord source) {
		MapSqlParameterSource params = new MapSqlParameterSource().addValue("id", IdGenerator.newId())
			.addValue("system", ObservedServiceNotice.SOURCE_SYSTEM).addValue("code", code).addValue("name", name)
			.addValue("refs", jsonMapper.writeValueAsString(List.of(source.ref(role.codeField()))));
		jdbc.update("""
			INSERT INTO public_organization (id, source_system, organization_code, organization_name, source_refs_json)
			VALUES (:id, :system, :code, :name, CAST(:refs AS jsonb))
			ON CONFLICT (source_system, organization_code) DO NOTHING
			""", params);
		return jdbc.queryForObject("""
			SELECT id FROM public_organization WHERE source_system = :system AND organization_code = :code
			""", params, UUID.class);
	}

	private ItemResult amount(UUID revisionId, AmountType type, String raw) {
		String itemId = "amount/" + type.name();
		if (isBlank(raw)) {
			return new ItemResult(itemId, absent(raw, null));
		}
		Optional<BigDecimal> parsed = parseAmount(raw);
		int inserted = jdbc.update("""
			INSERT INTO notice_amount (id, opportunity_revision_id, amount_type, amount, amount_raw, currency,
			                           canonical_item_id)
			VALUES (:id, :rev, :type, :amount, :raw, NULL, :itemId)
			ON CONFLICT (opportunity_revision_id, canonical_item_id) DO NOTHING
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("rev", revisionId)
			.addValue("type", type.name()).addValue("amount", parsed.orElse(null)).addValue("raw", raw)
			.addValue("itemId", itemId));
		Outcome stored = parsed.isPresent() ? Outcome.STORED : Outcome.STORED_RAW_ONLY;
		if (inserted == 1) {
			return new ItemResult(itemId, stored);
		}
		Map<String, Object> existing = jdbc.queryForMap("""
			SELECT amount_type, amount, amount_raw FROM notice_amount
			WHERE opportunity_revision_id = :rev AND canonical_item_id = :itemId
			""", new MapSqlParameterSource().addValue("rev", revisionId).addValue("itemId", itemId));
		BigDecimal existingAmount = (BigDecimal) existing.get("amount");
		boolean sameAmount = existingAmount == null ? parsed.isEmpty()
			: parsed.isPresent() && existingAmount.compareTo(parsed.get()) == 0;
		if (!type.name().equals(existing.get("amount_type")) || !raw.equals(existing.get("amount_raw")) || !sameAmount) {
			throw new IllegalStateException("이미 저장된 금액과 다릅니다: " + revisionId + " " + itemId);
		}
		return new ItemResult(itemId, Outcome.ALREADY_STORED);
	}

	/**
	 * 원문이 부호 없는 십진수(소수 4자리 이하, numeric(24,4) 범위)일 때만 금액으로 읽는다. 쉼표·단위·음수 등은 바꾸지 않고
	 * 금액 NULL로 둔다(원문은 amount_raw에 남는다).
	 */
	static Optional<BigDecimal> parseAmount(String raw) {
		String text = raw.strip();
		if (!text.matches("\\d{1,20}(\\.\\d{1,4})?")) {
			return Optional.empty();
		}
		return Optional.of(new BigDecimal(text));
	}

	private static Outcome absent(String first, String second) {
		return first == null && second == null ? Outcome.SOURCE_FIELD_MISSING : Outcome.SOURCE_EMPTY;
	}

	private static boolean isBlank(String text) {
		return text == null || text.isBlank();
	}

	/** 024 역할(DOMAIN d_organization_role). */
	public enum OrganizationRole {
		NOTICE_AGENCY("/ntceInsttCd"),
		DEMAND_AGENCY("/dminsttCd");

		private final String codeField;

		OrganizationRole(String codeField) {
			this.codeField = codeField;
		}

		String codeField() {
			return codeField;
		}
	}

	/** 025 금액 종류(DOMAIN d_notice_amount_amount_type). */
	public enum AmountType {
		/** 추정가격({@code presmptPrce}) */
		ESTIMATED_PRICE,
		/** 배정예산({@code asignBdgtAmt}) */
		ALLOCATED_BUDGET,
		/** 부가가치세(원천 {@code VAT}). 다른 금액과 합치지 않는다 */
		VAT
	}

	/** 123 일정(원천 필드 → 일정 종류). 항목 ID는 canonical v2 일정 항목과 같다. */
	public enum Schedule {
		/** 입찰서 제출 시작. 참고 일정(필수 판정 안 함) */
		BID_BEGIN("schedule/BID_BEGIN", "bidBeginDt", "OTHER", false, null),
		/** 입찰 마감. 대표 마감 v1의 유일한 필수 마감 후보 */
		BID_CLOSE("schedule/BID_CLOSE", "bidClseDt", "APPLICATION", true, Boolean.TRUE),
		/** 개찰. 참고 일정(필수 판정 안 함) */
		OPENING("schedule/OPENING", "opengDt", "OTHER", false, null),
		/**
		 * 입찰참가자격 등록 마감(BE3 11-11: 인증 판정 기준일). 참고 일정이라 대표 마감 후보가 아니고 필수 여부를 판정하지 않는다(NULL).
		 * 003 정규 페이로드에는 넣지 않는다(넣으면 모든 공고의 내용 해시가 바뀐다). 정정은 차수가 바뀌어 새 버전으로 따라간다
		 */
		REGISTRATION("schedule/BID_QUALIFICATION_REGISTRATION", "bidQlfctRgstDt", "REGISTRATION", true, null);

		final String itemId;
		final String sourceField;
		final String scheduleType;
		final boolean endsAt;
		final Boolean required;

		Schedule(String itemId, String sourceField, String scheduleType, boolean endsAt, Boolean required) {
			this.itemId = itemId;
			this.sourceField = sourceField;
			this.scheduleType = scheduleType;
			this.endsAt = endsAt;
			this.required = required;
		}

		public String itemId() {
			return itemId;
		}

		public String sourceField() {
			return sourceField;
		}
	}

	/** 항목별 저장 결과. 행이 없는 결과끼리도 이유가 다르다. */
	public enum Outcome {
		/** 새로 저장(기관은 원장 023 연결 포함) */
		STORED,
		/** 기관 코드가 원천에 없어 원장 연결 없이 공고별 원문 이름만 저장 */
		STORED_WITHOUT_REGISTRY,
		/** 금액 원문은 저장했으나 숫자로 읽지 못해 amount NULL */
		STORED_RAW_ONLY,
		/** 같은 버전에 같은 값이 이미 있음 */
		ALREADY_STORED,
		/** 원천 응답에 필드 자체가 없음(JSON null·요소 없음). 미수신이지 "없음" 확인이 아니다 */
		SOURCE_FIELD_MISSING,
		/** 원천이 빈 값을 보냄. 원천이 비운 사실만 알 수 있다 */
		SOURCE_EMPTY,
		/** 기관 코드는 있으나 이름이 없어 024에 둘 수 없음 */
		NOT_STORED_NAME_MISSING
	}

	public record ItemResult(String canonicalItemId, Outcome outcome) {
	}

	public record Result(UUID revisionId, List<ItemResult> items) {

		public Result {
			items = List.copyOf(items);
		}

		public Outcome outcome(String canonicalItemId) {
			return items.stream().filter(i -> i.canonicalItemId().equals(canonicalItemId)).findFirst()
				.map(ItemResult::outcome).orElseThrow();
		}
	}

	/**
	 * 원천 위치. fn_check_source_ref_json 형식으로 023 source_refs_json에 남긴다.
	 *
	 * @param apiCallId 공고 목록 호출(041)
	 * @param itemIndex 응답 {@code /response/body/items} 안의 위치(0부터)
	 */
	public record SourceRecord(UUID apiCallId, int itemIndex) {

		public SourceRecord {
			Objects.requireNonNull(apiCallId, "apiCallId");
			if (itemIndex < 0) {
				throw new IllegalArgumentException("itemIndex");
			}
		}

		Map<String, Object> ref(String sourceFieldPath) {
			Map<String, Object> ref = new LinkedHashMap<>();
			ref.put("schema_version", 1);
			ref.put("api_call_id", apiCallId.toString());
			ref.put("record_locator", RECORD_LOCATOR_PREFIX + itemIndex);
			ref.put("source_field_path", sourceFieldPath);
			ref.put("source_system", ObservedServiceNotice.SOURCE_SYSTEM);
			ref.put("operation_name", BidNoticeApiClient.SERVICE_NOTICE_LIST_OPERATION);
			ref.put("item_index", itemIndex);
			return ref;
		}
	}
}
