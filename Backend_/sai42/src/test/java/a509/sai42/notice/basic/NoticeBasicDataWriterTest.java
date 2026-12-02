package a509.sai42.notice.basic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.InputStream;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.integration.procurement.notice.dto.ServiceNoticeItem;
import a509.sai42.notice.basic.NoticeBasicDataReader.StoredAmount;
import a509.sai42.notice.basic.NoticeBasicDataReader.StoredBasicData;
import a509.sai42.notice.basic.NoticeBasicDataReader.StoredOrganization;
import a509.sai42.notice.basic.NoticeBasicDataWriter.AmountType;
import a509.sai42.notice.basic.NoticeBasicDataWriter.OrganizationRole;
import a509.sai42.notice.basic.NoticeBasicDataWriter.Outcome;
import a509.sai42.notice.basic.NoticeBasicDataWriter.Result;
import a509.sai42.notice.basic.NoticeBasicDataWriter.SourceRecord;
import a509.sai42.support.IntegrationTest;

/**
 * 공고 기관·금액 저장(023·024·025)을 실호출 고정 자료(service-notice-list-*.json)와 실제 마이그레이션으로 검증한다.
 * 공고번호는 다른 테스트와 겹치지 않도록 테스트마다 새로 붙인다(원천 값은 그대로).
 */
@IntegrationTest
class NoticeBasicDataWriterTest {

	private static final ObjectMapper MAPPER = new ObjectMapper();
	private static final Instant T = Instant.parse("2026-11-03T09:00:00Z");
	private static final String ORG = "organization/";
	private static final String AMT = "amount/";

	@Autowired
	NoticeBasicDataWriter writer;

	@Autowired
	NoticeBasicDataReader reader;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate tx;

	UUID apiCallId;

	@BeforeEach
	void setUp() {
		apiCallId = apiCall();
	}

	@Test
	void 실호출_고정_자료를_DRAFT_버전에_저장하고_다시_읽으면_원천_값과_같다() throws Exception {
		ServiceNoticeItem item = fixtureItem("service-notice-list-multiple.json", 0, null);
		UUID revisionId = draftRevision(item);

		Result result = write(revisionId, item, 0);

		assertThat(result.items()).extracting(NoticeBasicDataWriter.ItemResult::outcome).containsOnly(Outcome.STORED);
		StoredBasicData stored = reader.findByRevision(revisionId);
		assertThat(item.vat()).isEqualTo("18181818");
		assertThat(stored.organizations()).containsExactly(
			new StoredOrganization(ORG + "DEMAND_AGENCY", OrganizationRole.DEMAND_AGENCY, "1741000", "개인정보보호위원회",
				"1741000", "개인정보보호위원회"),
			new StoredOrganization(ORG + "NOTICE_AGENCY", OrganizationRole.NOTICE_AGENCY, "1230001", "조달청 서울지방조달청",
				"1230001", "조달청 서울지방조달청"));
		// 추정가격·배정예산·VAT는 각각 다른 행이다. 합치거나 대체하지 않는다(181,818,182 + 18,181,818 != 201,830,000)
		assertThat(stored.amounts()).containsExactly(
			new StoredAmount(AMT + "ALLOCATED_BUDGET", AmountType.ALLOCATED_BUDGET, new BigDecimal("201830000.0000"),
				"201830000", null),
			new StoredAmount(AMT + "ESTIMATED_PRICE", AmountType.ESTIMATED_PRICE, new BigDecimal("181818182.0000"),
				"181818182", null),
			new StoredAmount(AMT + "VAT", AmountType.VAT, new BigDecimal("18181818.0000"), "18181818", null));
		// 023 원천 위치는 공통 원천 위치 계약(fn_check_source_ref_json)을 만족하고 응답 항목·코드 필드를 가리킨다.
		// 023은 공고끼리 공유하므로 처음 만든 호출의 위치가 남는다(다른 테스트가 먼저 만들었을 수 있어 호출 id는 비교하지 않음)
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FILTER (WHERE fn_check_source_ref_json(ref) IS TRUE
			                          AND ref->>'record_locator' = '/response/body/items/0'
			                          AND ref->>'source_field_path' IN ('/ntceInsttCd', '/dminsttCd')
			                          AND ref->>'operation_name' = 'getBidPblancListInfoServc')
			       = count(*) AND count(*) = 2
			FROM public_organization p CROSS JOIN LATERAL jsonb_array_elements(p.source_refs_json) ref
			WHERE p.source_system = 'G2B' AND p.organization_code IN ('1230001', '1741000')
			""", Boolean.class)).isTrue();
	}

	@Test
	void 원천_위치는_공통_원천_위치_계약을_만족한다() {
		UUID id = IdGenerator.newId();
		String ref = MAPPER.valueToTree(new SourceRecord(id, 3).ref("/dminsttCd")).toString();

		assertThat(jdbc.queryForObject("SELECT fn_check_source_ref_json(?::jsonb)", Boolean.class, ref)).isTrue();
		assertThat(ref).contains("\"record_locator\":\"/response/body/items/3\"", "\"api_call_id\":\"" + id + "\"");
	}

	@Test
	void 같은_버전에_같은_원천을_다시_쓰면_행이_늘지_않고_값이_그대로다() throws Exception {
		ServiceNoticeItem item = fixtureItem("service-notice-list-multiple.json", 0, null);
		UUID revisionId = draftRevision(item);
		write(revisionId, item, 0);
		StoredBasicData first = reader.findByRevision(revisionId);

		Result again = write(revisionId, item, 0);

		assertThat(again.items()).extracting(NoticeBasicDataWriter.ItemResult::outcome)
			.containsOnly(Outcome.ALREADY_STORED);
		assertThat(reader.findByRevision(revisionId)).isEqualTo(first);
		assertThat(count("notice_organization", revisionId)).isEqualTo(2);
		assertThat(count("notice_amount", revisionId)).isEqualTo(3);
	}

	@Test
	void 기관_코드가_없는_원천은_원장_없이_공고별_원문_이름으로_저장하고_다시_읽는다() throws Exception {
		// 실호출 자료 두 번째 공고: 기관 이름은 있으나 ntceInsttCd·dminsttCd·VAT 필드가 응답에 없다
		ServiceNoticeItem item = fixtureItem("service-notice-list-multiple.json", 1, null);
		UUID revisionId = draftRevision(item);
		// 시험 DB는 다른 시험과 함께 쓴다: 이 공고의 기관 이름 원장 행만 센다
		String agencyName = "한국해양수산개발원";
		int registryBefore = jdbc.queryForObject("SELECT count(*) FROM public_organization WHERE organization_name = ?",
			Integer.class, agencyName);

		Result result = write(revisionId, item, 1);

		assertThat(result.outcome(ORG + "NOTICE_AGENCY")).isEqualTo(Outcome.STORED_WITHOUT_REGISTRY);
		assertThat(result.outcome(ORG + "DEMAND_AGENCY")).isEqualTo(Outcome.STORED_WITHOUT_REGISTRY);
		assertThat(result.outcome(AMT + "ESTIMATED_PRICE")).isEqualTo(Outcome.STORED);
		assertThat(result.outcome(AMT + "ALLOCATED_BUDGET")).isEqualTo(Outcome.STORED);
		assertThat(result.outcome(AMT + "VAT")).isEqualTo(Outcome.SOURCE_FIELD_MISSING);
		assertThat(reader.findByRevision(revisionId).organizations()).containsExactly(
			new StoredOrganization(ORG + "DEMAND_AGENCY", OrganizationRole.DEMAND_AGENCY, null, "한국해양수산개발원", null,
				null),
			new StoredOrganization(ORG + "NOTICE_AGENCY", OrganizationRole.NOTICE_AGENCY, null, "한국해양수산개발원", null,
				null));
		// 임의 기관 코드를 만들지 않는다(원장 행이 늘지 않음)
		assertThat(jdbc.queryForObject("SELECT count(*) FROM public_organization WHERE organization_name = ?", Integer.class,
			agencyName)).isEqualTo(registryBefore);
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM notice_organization
			WHERE opportunity_revision_id = ? AND public_organization_id IS NULL AND source_organization_code IS NULL
			""", Integer.class, revisionId)).isEqualTo(2);
		assertThat(reader.findByRevision(revisionId).amounts()).hasSize(2);

		// 같은 버전 재기록은 그대로, 코드가 생긴 다른 값은 덮어쓰지 않고 거절한다
		assertThat(write(revisionId, item, 1).outcome(ORG + "DEMAND_AGENCY")).isEqualTo(Outcome.ALREADY_STORED);
		ServiceNoticeItem withCode = withNoticeNo(fixtureItem("service-notice-list-multiple.json", 1,
			node -> node.put("dminsttCd", "9999999")), item.bidNtceNo());
		assertThatThrownBy(() -> write(revisionId, withCode, 1)).isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("이미 저장된 기관과 다릅니다");
		assertThat(demandAgency(revisionId).sourceCode()).isNull();
	}

	@Test
	void 코드만_있고_이름이_없는_기관은_저장하지_않는다() throws Exception {
		ServiceNoticeItem item = fixtureItem("service-notice-list-multiple.json", 0,
			node -> node.put("dminsttNm", ""));
		UUID revisionId = draftRevision(item);

		Result result = write(revisionId, item, 0);

		assertThat(result.outcome(ORG + "DEMAND_AGENCY")).isEqualTo(Outcome.NOT_STORED_NAME_MISSING);
		assertThat(result.outcome(ORG + "NOTICE_AGENCY")).isEqualTo(Outcome.STORED);
		assertThat(reader.findByRevision(revisionId).organizations()).extracting(StoredOrganization::role)
			.containsExactly(OrganizationRole.NOTICE_AGENCY);
	}

	@Test
	void VAT_0은_0원으로_저장하고_필드_없음과_빈_값은_행을_만들지_않는다() throws Exception {
		ServiceNoticeItem zero = fixtureItem("service-notice-list-multiple.json", 0, node -> node.put("VAT", "0"));
		ServiceNoticeItem missing = fixtureItem("service-notice-list-multiple.json", 0, node -> node.remove("VAT"));
		ServiceNoticeItem empty = fixtureItem("service-notice-list-multiple.json", 0, node -> node.put("VAT", ""));
		UUID zeroRevision = draftRevision(zero);
		UUID missingRevision = draftRevision(missing);
		UUID emptyRevision = draftRevision(empty);

		assertThat(write(zeroRevision, zero, 0).outcome(AMT + "VAT")).isEqualTo(Outcome.STORED);
		assertThat(write(missingRevision, missing, 0).outcome(AMT + "VAT")).isEqualTo(Outcome.SOURCE_FIELD_MISSING);
		assertThat(write(emptyRevision, empty, 0).outcome(AMT + "VAT")).isEqualTo(Outcome.SOURCE_EMPTY);

		StoredAmount zeroVat = vat(zeroRevision).orElseThrow();
		assertThat(zeroVat.amount()).isEqualByComparingTo(BigDecimal.ZERO);
		assertThat(zeroVat.raw()).isEqualTo("0");
		assertThat(vat(missingRevision)).isEmpty();
		assertThat(vat(emptyRevision)).isEmpty();
		// VAT가 없어도 추정가격·배정예산은 그대로 저장된다(VAT로 다른 금액을 만들지 않음)
		assertThat(reader.findByRevision(missingRevision).amounts()).extracting(StoredAmount::type)
			.containsExactly(AmountType.ALLOCATED_BUDGET, AmountType.ESTIMATED_PRICE);
	}

	@Test
	void DB는_코드가_있는데_원장이_없는_기관과_공백_코드를_거절하고_VAT_금액_종류를_받는다() throws Exception {
		ServiceNoticeItem item = fixtureItem("service-notice-list-multiple.json", 0, null);
		UUID revisionId = draftRevision(item);
		write(revisionId, item, 0);
		UUID registryId = jdbc.queryForObject(
			"SELECT id FROM public_organization WHERE source_system = 'G2B' AND organization_code = '1741000'", UUID.class);

		assertThatThrownBy(() -> jdbc.update("""
			INSERT INTO notice_organization (id, public_organization_id, opportunity_revision_id, role,
			                                 source_organization_name, source_organization_code, canonical_item_id)
			VALUES (?, NULL, ?, 'DEMAND_AGENCY', '이름', '1741000', 'x')
			""", IdGenerator.newId(), revisionId)).hasMessageContaining("ck_notice_organization_code_requires_registry");
		assertThatThrownBy(() -> jdbc.update("""
			INSERT INTO notice_organization (id, public_organization_id, opportunity_revision_id, role,
			                                 source_organization_name, source_organization_code, canonical_item_id)
			VALUES (?, ?, ?, 'DEMAND_AGENCY', '이름', ' ', 'y')
			""", IdGenerator.newId(), registryId, revisionId))
			.hasMessageContaining("ck_notice_organization_source_code_not_blank");
		jdbc.update("""
			INSERT INTO notice_amount (id, opportunity_revision_id, amount_type, amount, amount_raw, canonical_item_id)
			VALUES (?, ?, 'VAT', 0, '0', 'z')
			""", IdGenerator.newId(), revisionId);
		assertThatThrownBy(() -> jdbc.update("""
			INSERT INTO notice_amount (id, opportunity_revision_id, amount_type, amount, amount_raw, canonical_item_id)
			VALUES (?, ?, 'VAT_INCLUDED_PRICE', 0, '0', 'w')
			""", IdGenerator.newId(), revisionId)).hasMessageContaining("d_notice_amount_amount_type");
	}

	@Test
	void 필드가_없는_원천과_빈_값을_보낸_원천을_구분하고_둘_다_행을_만들지_않는다() throws Exception {
		// 실호출 단건 자료: 기관·금액 필드가 응답에 없다
		ServiceNoticeItem missing = fixtureItem("service-notice-list-single.json", 0, null);
		UUID missingRevision = draftRevision(missing);
		Result missingResult = write(missingRevision, missing, 0);

		ServiceNoticeItem empty = fixtureItem("service-notice-list-multiple.json", 0, node -> {
			node.put("ntceInsttCd", "").put("ntceInsttNm", " ").put("dminsttCd", "").put("dminsttNm", "");
			node.put("presmptPrce", "").put("asignBdgtAmt", "  ").put("VAT", "");
		});
		UUID emptyRevision = draftRevision(empty);
		Result emptyResult = write(emptyRevision, empty, 0);

		// 기관·금액 항목만 본다(일정은 아래 일정 테스트에서 따로 확인)
		assertThat(missingResult.items()).filteredOn(i -> !i.canonicalItemId().startsWith("schedule/"))
			.extracting(NoticeBasicDataWriter.ItemResult::outcome).containsOnly(Outcome.SOURCE_FIELD_MISSING);
		assertThat(emptyResult.items()).filteredOn(i -> !i.canonicalItemId().startsWith("schedule/"))
			.extracting(NoticeBasicDataWriter.ItemResult::outcome).containsOnly(Outcome.SOURCE_EMPTY);
		for (UUID revisionId : new UUID[] {missingRevision, emptyRevision}) {
			assertThat(count("notice_organization", revisionId)).isZero();
			assertThat(count("notice_amount", revisionId)).isZero();
		}
	}

	@Test
	void 일정_네_개를_원문과_함께_123에_저장하고_입찰_마감만_대표_마감_v1_필수_후보다() throws Exception {
		ServiceNoticeItem item = fixtureItem("service-notice-list-multiple.json", 0, node -> {
			node.put("bidBeginDt", "2026-11-10 09:00:00").put("bidClseDt", "2026-11-17 10:00:00")
				.put("opengDt", "2026/11/17 11시").put("bidQlfctRgstDt", "2026-11-16 18:00:00");
		});
		UUID revisionId = draftRevision(item);

		Result result = write(revisionId, item, 0);

		assertThat(result.outcome("schedule/BID_BEGIN")).isEqualTo(Outcome.STORED);
		assertThat(result.outcome("schedule/BID_CLOSE")).isEqualTo(Outcome.STORED);
		// 형식이 다른 원문은 보정하지 않고 시각 없이 FAILED로 남긴다
		assertThat(result.outcome("schedule/OPENING")).isEqualTo(Outcome.STORED_RAW_ONLY);
		Map<String, Object> close = jdbc.queryForMap(
			"SELECT * FROM opportunity_deadlines WHERE opportunity_revision_id = ? AND source_schedule_key = 'bidClseDt'",
			revisionId);
		assertThat(close).containsEntry("schedule_type", "APPLICATION").containsEntry("is_required", true)
			.containsEntry("requirement_policy_version", NoticeBasicDataWriter.DEADLINE_POLICY_VERSION)
			.containsEntry("schedule_raw", "2026-11-17 10:00:00").containsEntry("interpretation_status", "SUCCEEDED")
			.containsEntry("timezone_name", "Asia/Seoul").containsEntry("item_id", "schedule/BID_CLOSE");
		assertThat(((java.sql.Timestamp) close.get("ends_at")).toInstant())
			.isEqualTo(java.time.Instant.parse("2026-11-17T01:00:00Z"));
		Map<String, Object> begin = jdbc.queryForMap(
			"SELECT * FROM opportunity_deadlines WHERE opportunity_revision_id = ? AND source_schedule_key = 'bidBeginDt'",
			revisionId);
		assertThat(begin.get("is_required")).isNull();
		assertThat(begin.get("ends_at")).isNull();
		assertThat(((java.sql.Timestamp) begin.get("starts_at")).toInstant())
			.isEqualTo(java.time.Instant.parse("2026-11-10T00:00:00Z"));
		Map<String, Object> opening = jdbc.queryForMap(
			"SELECT * FROM opportunity_deadlines WHERE opportunity_revision_id = ? AND source_schedule_key = 'opengDt'",
			revisionId);
		assertThat(opening).containsEntry("interpretation_status", "FAILED").containsEntry("schedule_raw", "2026/11/17 11시");
		assertThat(opening.get("starts_at")).isNull();
		// 입찰참가자격 등록 마감(BE3 인증 판정 기준일): REGISTRATION, 참고 일정이라 필수 판정 없음
		Map<String, Object> registration = jdbc.queryForMap(
			"SELECT * FROM opportunity_deadlines WHERE opportunity_revision_id = ? AND source_schedule_key = 'bidQlfctRgstDt'",
			revisionId);
		assertThat(registration).containsEntry("schedule_type", "REGISTRATION")
			.containsEntry("item_id", "schedule/BID_QUALIFICATION_REGISTRATION").containsEntry("interpretation_status", "SUCCEEDED");
		assertThat(registration.get("is_required")).isNull();
		assertThat(((java.sql.Timestamp) registration.get("ends_at")).toInstant())
			.isEqualTo(java.time.Instant.parse("2026-11-16T09:00:00Z"));

		// 같은 값 재기록은 그대로 두고 행을 늘리지 않는다
		assertThat(write(revisionId, item, 0).outcome("schedule/BID_CLOSE")).isEqualTo(Outcome.ALREADY_STORED);
		assertThat(count("opportunity_deadlines", revisionId)).isEqualTo(4);
	}

	@Test
	void 숫자로_읽지_못한_금액은_추정하지_않고_원문만_남긴다() throws Exception {
		ServiceNoticeItem item = fixtureItem("service-notice-list-multiple.json", 0, node -> {
			node.put("presmptPrce", "181,818,182원");
			node.put("asignBdgtAmt", "-1");
		});
		UUID revisionId = draftRevision(item);

		Result result = write(revisionId, item, 0);

		assertThat(result.outcome(AMT + "ESTIMATED_PRICE")).isEqualTo(Outcome.STORED_RAW_ONLY);
		assertThat(result.outcome(AMT + "ALLOCATED_BUDGET")).isEqualTo(Outcome.STORED_RAW_ONLY);
		assertThat(reader.findByRevision(revisionId).amounts().stream().filter(a -> a.type() != AmountType.VAT))
			.extracting(StoredAmount::amount, StoredAmount::raw)
			.containsExactlyInAnyOrder(org.assertj.core.groups.Tuple.tuple(null, "181,818,182원"),
				org.assertj.core.groups.Tuple.tuple(null, "-1"));
		assertThat(NoticeBasicDataWriter.parseAmount("181818182.5")).contains(new BigDecimal("181818182.5"));
		assertThat(NoticeBasicDataWriter.parseAmount("1.23456")).isEmpty();
	}

	@Test
	void 이미_저장된_값과_다른_원천은_덮어쓰지_않고_거절한다() throws Exception {
		ServiceNoticeItem item = fixtureItem("service-notice-list-multiple.json", 0, null);
		UUID revisionId = draftRevision(item);
		write(revisionId, item, 0);
		StoredBasicData before = reader.findByRevision(revisionId);
		ServiceNoticeItem changed = withNoticeNo(fixtureItem("service-notice-list-multiple.json", 0,
			node -> node.put("presmptPrce", "190000000")), item.bidNtceNo());

		assertThatThrownBy(() -> write(revisionId, changed, 0)).isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("이미 저장된 금액과 다릅니다");
		assertThat(reader.findByRevision(revisionId)).isEqualTo(before);
	}

	@Test
	void 확정_버전이나_공고번호가_다른_버전에는_쓰지_않는다() throws Exception {
		ServiceNoticeItem item = fixtureItem("service-notice-list-multiple.json", 0, null);
		UUID finalized = draftRevision(item);
		jdbc.update("UPDATE opportunity_revision SET revision_status = 'FINALIZED', finalized_at = ? WHERE id = ?",
			Timestamp.from(T), finalized);
		ServiceNoticeItem other = fixtureItem("service-notice-list-multiple.json", 0, null);
		UUID otherRevision = draftRevision(other);

		assertThatThrownBy(() -> write(finalized, item, 0)).isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("확정된 공고 버전");
		assertThatThrownBy(() -> write(otherRevision, item, 0)).isInstanceOf(IllegalArgumentException.class)
			.hasMessageContaining("공고번호·차수");
		assertThatThrownBy(() -> write(IdGenerator.newId(), item, 0)).isInstanceOf(IllegalArgumentException.class);
		assertThat(count("notice_organization", finalized) + count("notice_amount", finalized)
			+ count("notice_organization", otherRevision) + count("notice_amount", otherRevision)).isZero();
	}

	@Test
	void 트랜잭션_밖에서_부르면_거절한다() throws Exception {
		ServiceNoticeItem item = fixtureItem("service-notice-list-multiple.json", 0, null);
		UUID revisionId = draftRevision(item);

		assertThatThrownBy(() -> writer.write(revisionId, item, new SourceRecord(apiCallId, 0)))
			.isInstanceOf(IllegalTransactionStateException.class);
		assertThat(count("notice_amount", revisionId)).isZero();
	}

	@Test
	void 기관_원장은_공고끼리_공유하고_공고별_원문_이름은_따로_남긴다() throws Exception {
		String code = "T" + UUID.randomUUID().toString().substring(0, 8);
		ServiceNoticeItem first = fixtureItem("service-notice-list-multiple.json", 0,
			node -> node.put("dminsttCd", code).put("dminsttNm", "처음 이름"));
		ServiceNoticeItem second = fixtureItem("service-notice-list-multiple.json", 0,
			node -> node.put("dminsttCd", code).put("dminsttNm", "바뀐 이름"));
		UUID firstRevision = draftRevision(first);
		UUID secondRevision = draftRevision(second);

		write(firstRevision, first, 0);
		write(secondRevision, second, 0);

		assertThat(jdbc.queryForObject(
			"SELECT count(*) FROM public_organization WHERE source_system = 'G2B' AND organization_code = ?",
			Integer.class, code)).isEqualTo(1);
		assertThat(demandAgency(firstRevision)).extracting(StoredOrganization::sourceCode, StoredOrganization::sourceName,
			StoredOrganization::registryCode, StoredOrganization::registryName)
			.containsExactly(code, "처음 이름", code, "처음 이름");
		assertThat(demandAgency(secondRevision)).extracting(StoredOrganization::sourceCode,
			StoredOrganization::sourceName, StoredOrganization::registryCode, StoredOrganization::registryName)
			.containsExactly(code, "바뀐 이름", code, "처음 이름");
	}

	private java.util.Optional<StoredAmount> vat(UUID revisionId) {
		return reader.findByRevision(revisionId).amounts().stream().filter(a -> a.type() == AmountType.VAT).findFirst();
	}

	private StoredOrganization demandAgency(UUID revisionId) {
		return reader.findByRevision(revisionId).organizations().stream()
			.filter(o -> o.role() == OrganizationRole.DEMAND_AGENCY).findFirst().orElseThrow();
	}

	private Result write(UUID revisionId, ServiceNoticeItem item, int itemIndex) {
		return tx.execute(status -> writer.write(revisionId, item, new SourceRecord(apiCallId, itemIndex)));
	}

	private int count(String table, UUID revisionId) {
		return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE opportunity_revision_id = ?",
			Integer.class, revisionId);
	}

	/** 고정 자료의 항목. 공고번호만 테스트마다 새로 붙이고 나머지 원천 값은 그대로 둔다(edit로 바꾼 경우 제외). */
	private static ServiceNoticeItem fixtureItem(String file, int index, Consumer<ObjectNode> edit) throws Exception {
		JsonNode root;
		try (InputStream in = NoticeBasicDataWriterTest.class.getResourceAsStream("/procurement/notice/" + file)) {
			root = MAPPER.readTree(in);
		}
		ObjectNode node = ((ObjectNode) root.at("/response/body/items/" + index)).deepCopy();
		node.put("bidNtceNo", "T26" + UUID.randomUUID().toString().replace("-", "").substring(0, 10).toUpperCase());
		if (edit != null) {
			edit.accept(node);
		}
		return MAPPER.convertValue(node, ServiceNoticeItem.class);
	}

	private static ServiceNoticeItem withNoticeNo(ServiceNoticeItem item, String noticeNo) {
		ObjectNode node = MAPPER.valueToTree(item);
		node.put("bidNtceNo", noticeNo);
		return MAPPER.convertValue(node, ServiceNoticeItem.class);
	}

	/** 원천 항목과 같은 공고번호·차수의 002 + DRAFT 003 1건. 003 해시·canonical 값은 테스트 전용이다. */
	private UUID draftRevision(ServiceNoticeItem item) {
		UUID opportunityId = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", opportunityId, item.bidNtceNo(), Timestamp.from(T), Timestamp.from(T), item.bidNtceNo());
		UUID revisionId = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload,
			    input_source_refs_json, input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status)
			VALUES (?, ?, 1, ?, ?, 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb, '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', 'DRAFT')
			""", revisionId, opportunityId, item.bidNtceOrd(), "테스트 공고 " + item.bidNtceNo(), "in-" + revisionId,
			"cn-" + revisionId);
		return revisionId;
	}

	private UUID apiCall() {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO api_call (id, source_system, service_name, operation_name, schema_version, adapter_version,
			                      mapping_version, policy_version, request_params_json, request_scope_json,
			                      requested_at, call_status, response_availability, response_metadata_json)
			VALUES (?, 'G2B', 'BidPublicInfoService', 'getBidPblancListInfoServc', 'v1', 'v1', 'v1', 'v1',
			        '{}'::jsonb, '{}'::jsonb, now(), 'IN_PROGRESS', 'NOT_STORED', '{}'::jsonb)
			""", id);
		return id;
	}
}
