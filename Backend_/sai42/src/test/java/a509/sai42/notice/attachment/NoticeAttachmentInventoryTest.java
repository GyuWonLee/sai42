package a509.sai42.notice.attachment;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.notice.attachment.NoticeAttachmentInventory.Issue;
import a509.sai42.notice.attachment.NoticeAttachmentInventory.IssueCode;
import a509.sai42.notice.attachment.NoticeAttachmentInventory.Result;
import a509.sai42.notice.version.NoticeInputComponents;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.json.JsonMapper;

/**
 * 첨부 목록 해석 완료 판정(DB-02 F5a)을 실제 DB로 확인한다. 041 원문·003 list_item 해시·006 행을 직접 만든다.
 */
@IntegrationTest
class NoticeAttachmentInventoryTest {

	private static final Instant T = Instant.parse("2026-11-04T00:00:00Z");

	@Autowired
	NoticeAttachmentInventory inventory;

	@Autowired
	NoticeDocumentRegistrar registrar;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	JsonMapper jsonMapper;

	@Test
	void 등록_대상_규격서가_모두_006에_있으면_완료이고_슬롯이_없으면_정상_첨부_0건이다() {
		Map<String, Object> two = item();
		two.put("ntceSpecDocUrl1", "https://www.g2b.go.kr/file?seq=1");
		two.put("ntceSpecFileNm1", "과업지시서.hwp");
		two.put("ntceSpecDocUrl2", "https://www.g2b.go.kr/file?seq=2");
		two.put("ntceSpecFileNm2", "제안요청서.pdf");
		Fixture registered = fixture(two, 1);
		register(registered, two);
		Fixture none = fixture(item(), 0);

		assertThat(inventory.check(registered.revisionId()))
			.isEqualTo(new Result(registered.revisionId(), true, 2, List.of()));
		assertThat(inventory.check(none.revisionId())).isEqualTo(new Result(none.revisionId(), true, 0, List.of()));
	}

	@Test
	void 건너뛴_슬롯이_있거나_규격서_표준_공고서_등록이_빠지면_미완료다() {
		Map<String, Object> raw = item();
		raw.put("ntceSpecDocUrl1", "https://www.g2b.go.kr/file?seq=1");
		raw.put("ntceSpecFileNm1", "과업지시서.hwp");
		raw.put("ntceSpecFileNm2", "이름만.pdf");
		raw.put("stdNtceDocUrl", "https://www.g2b.go.kr/std?seq=9");
		Fixture fixture = fixture(raw, 0);

		Result result = inventory.check(fixture.revisionId());

		assertThat(result.complete()).isFalse();
		assertThat(result.expectedDocuments()).isEqualTo(2);
		assertThat(result.issues()).containsExactly(new Issue(IssueCode.PARTIAL_SPEC_SLOT, "ntceSpecDocUrl2"),
			new Issue(IssueCode.STANDARD_NOTICE_NOT_REGISTERED, "stdNtceDocUrl"),
			new Issue(IssueCode.SPEC_NOT_REGISTERED, "ntceSpecDocUrl1"));
	}

	@Test
	void 표준_공고서와_규격서가_모두_등록되면_완료이고_표준_공고서만_있는_공고도_완료다() {
		Map<String, Object> both = item();
		both.put("ntceSpecDocUrl1", "https://www.g2b.go.kr/file?seq=1");
		both.put("ntceSpecFileNm1", "과업지시서.hwp");
		both.put("stdNtceDocUrl", "https://www.g2b.go.kr/std?seq=1");
		Fixture withSpec = fixture(both, 0);
		register(withSpec, both);
		Map<String, Object> onlyStandard = item();
		onlyStandard.put("stdNtceDocUrl", "https://www.g2b.go.kr/std?seq=2");
		Fixture standardOnly = fixture(onlyStandard, 0);
		register(standardOnly, onlyStandard);

		assertThat(inventory.check(withSpec.revisionId()))
			.isEqualTo(new Result(withSpec.revisionId(), true, 2, List.of()));
		assertThat(inventory.check(standardOnly.revisionId()))
			.isEqualTo(new Result(standardOnly.revisionId(), true, 1, List.of()));
	}

	@Test
	void 원천_슬롯으로_설명되지_않는_006_문서가_있으면_미완료다() {
		Fixture fixture = fixture(item(), 0);
		jdbc.update("""
			INSERT INTO document (id, opportunity_revision_id, source_document_key, document_role, original_name, source_url,
			                      source_refs_json, download_status, extraction_status, document_status)
			VALUES (?, ?, 'ntceSpecDocUrl5', 'SPECIFICATION_ATTACHMENT', '엉뚱.pdf', 'https://x', '[]'::jsonb,
			        'PENDING', 'NOT_STARTED', 'ACTIVE')
			""", IdGenerator.newId(), fixture.revisionId());

		assertThat(inventory.check(fixture.revisionId()).issues())
			.containsExactly(new Issue(IssueCode.UNEXPECTED_DOCUMENT, "ntceSpecDocUrl5"));
	}

	@Test
	void 원문이_없거나_item이_list_item_해시와_다르거나_출처가_없으면_완료로_보지_않는다() {
		Map<String, Object> raw = item();
		Fixture noText = fixture(raw, 0, null, true);
		Map<String, Object> changed = new LinkedHashMap<>(raw);
		changed.put("ntceSpecDocUrl1", "https://www.g2b.go.kr/file?seq=1");
		changed.put("ntceSpecFileNm1", "나중에.hwp");
		Fixture mismatch = fixture(raw, 0, changed, true);
		Fixture noRef = fixture(raw, 0, null, false);

		assertThat(inventory.check(noText.revisionId()).issues()).extracting(Issue::code)
			.containsExactly(IssueCode.RAW_ITEM_MISSING);
		assertThat(inventory.check(mismatch.revisionId()).issues()).extracting(Issue::code)
			.containsExactly(IssueCode.LIST_ITEM_HASH_MISMATCH);
		assertThat(inventory.check(noRef.revisionId()).issues()).extracting(Issue::code)
			.containsExactly(IssueCode.SOURCE_REF_MISSING);
	}

	@Autowired
	a509.sai42.notice.query.NoticeJointContractReader jointContracts;

	@Test
	void 공동수급은_봉인된_041_원문의_원천_값을_그대로_주고_원문이_없으면_available_false다() {
		Map<String, Object> raw = item();
		raw.put("cmmnSpldmdMethdCd", "2");
		raw.put("cmmnSpldmdMethdNm", "공동이행 또는 분담이행");
		raw.put("cmmnSpldmdAgrmntClseDt", "2026-11-10 18:00:00");
		raw.put("cmmnSpldmdCorpRgnLmtYn", "N");
		raw.put("jntcontrctDutyRgnNm1", "서울특별시");
		raw.put("jntcontrctDutyRgnNm2", "");
		Fixture withRaw = fixture(raw, 0);
		Fixture noText = fixture(item(), 0, null, true);

		Map<String, Object> joint = jointContracts.read(withRaw.revisionId());

		assertThat(joint).containsEntry("available", true).containsEntry("methodCode", "2")
			.containsEntry("methodName", "공동이행 또는 분담이행").containsEntry("agreementCloseAt", "2026-11-10 18:00:00")
			.containsEntry("memberRegionLimited", "N").containsEntry("memberCount", null)
			.containsEntry("dutyRegions", List.of("서울특별시"));
		assertThat(jointContracts.read(noText.revisionId())).isEqualTo(Map.of("available", false));

		// 코드가 빈 공고의 "(없음)공동수급불허"는 맨 앞 "(없음)"만 떼고 준다
		Map<String, Object> none = item();
		none.put("cmmnSpldmdMethdCd", "");
		none.put("cmmnSpldmdMethdNm", "(없음)공동수급불허");
		assertThat(jointContracts.read(fixture(none, 0).revisionId()))
			.containsEntry("methodCode", null).containsEntry("methodName", "공동수급불허");
	}

	// ---- 도우미 ----

	private record Fixture(UUID revisionId, UUID apiCallId, int itemIndex) {
	}

	private static Map<String, Object> item() {
		Map<String, Object> item = new LinkedHashMap<>();
		item.put("bidNtceNo", "R26INV" + UUID.randomUUID().toString().substring(0, 8));
		item.put("bidNtceOrd", "000");
		item.put("bidNtceNm", "재고 판정 테스트");
		return item;
	}

	private Fixture fixture(Map<String, Object> raw, int itemIndex) {
		return fixture(raw, itemIndex, raw, true);
	}

	/**
	 * @param raw      003 list_item 해시를 만들 item
	 * @param stored   041 원문에 넣을 item(null이면 원문 없음)
	 * @param withRefs 003 입력 출처에 목록 항목 위치를 넣을지
	 */
	private Fixture fixture(Map<String, Object> raw, int itemIndex, Map<String, Object> stored, boolean withRefs) {
		UUID apiCallId = IdGenerator.newId();
		String text = null;
		if (stored != null) {
			List<Object> items = new java.util.ArrayList<>();
			for (int i = 0; i < itemIndex; i++) {
				items.add(Map.of("bidNtceNo", "OTHER" + i));
			}
			items.add(stored);
			text = jsonMapper.writeValueAsString(Map.of("response", Map.of("body", Map.of("items", items))));
		}
		jdbc.update("""
			INSERT INTO api_call (id, source_system, service_name, operation_name, schema_version, adapter_version,
			                      mapping_version, policy_version, request_params_json, request_scope_json, requested_at,
			                      completed_at, call_status, total_count, returned_count, response_availability, response_text,
			                      response_hash, response_metadata_json)
			VALUES (?, 'G2B', 'BidPublicInfoService', ?, 'v1', 'v1', 'v1', 'v1', '{}'::jsonb, '{}'::jsonb, ?, ?,
			        'SUCCESS_WITH_DATA', ?, ?, ?, ?, ?, ?::jsonb)
			""", apiCallId, NoticeDocumentRegistrar.LIST_OPERATION, Timestamp.from(T), Timestamp.from(T),
			itemIndex + 1, itemIndex + 1,
			text == null ? "NOT_STORED" : "AVAILABLE", text, text == null ? null : "h",
			text == null ? "{}" : "{\"hash_algorithm\":\"sha256\"}");

		UUID opportunityId = IdGenerator.newId();
		// 002 키는 fixture마다 새로 만든다(같은 item으로 여러 fixture를 만들 수 있음). 판정은 002 공고번호를 보지 않는다
		String noticeNo = "R26INV" + UUID.randomUUID().toString().substring(0, 8);
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", opportunityId, noticeNo, Timestamp.from(T), Timestamp.from(T), noticeNo);
		Map<String, Object> ref = new LinkedHashMap<>();
		ref.put("schema_version", 1);
		ref.put("api_call_id", apiCallId.toString());
		ref.put("record_locator", "/response/body/items/" + itemIndex);
		ref.put("source_field_path", "/bidNtceNo");
		ref.put("source_system", "G2B");
		ref.put("operation_name", NoticeDocumentRegistrar.LIST_OPERATION);
		ref.put("item_index", itemIndex);
		Map<String, Object> ordRef = new LinkedHashMap<>(ref);
		ordRef.put("source_field_path", "/bidNtceOrd");
		String refs = jsonMapper.writeValueAsString(withRefs ? List.of(ref, ordRef) : List.of());
		String sha = NoticeInputComponents.listItemSha256(raw);
		UUID revisionId = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, notice_title, schema_version,
			    structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status)
			VALUES (?, ?, 1, '테스트', 'test', 'test', ?, 'cn', '{}'::jsonb, ?::jsonb,
			        ?::jsonb,
			        '{"collection_status":"RUNNING","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', 'DRAFT')
			""", revisionId, opportunityId, "in-" + revisionId, refs,
			"{\"schema\":\"test\",\"components\":{\"list_item\":{\"status\":\"COLLECTED\",\"content_sha256\":\"" + sha
				+ "\"},\"basis_amount\":{\"status\":\"EMPTY\",\"content_sha256\":null},\"license_limit\":{\"status\":\"EMPTY\","
				+ "\"content_sha256\":null},\"participation_region\":{\"status\":\"EMPTY\",\"content_sha256\":null}}}");
		return new Fixture(revisionId, apiCallId, itemIndex);
	}

	private void register(Fixture fixture, Map<String, Object> raw) {
		tx.executeWithoutResult(status -> registrar.register(fixture.revisionId(), raw, fixture.apiCallId(),
			fixture.itemIndex()));
	}
}
