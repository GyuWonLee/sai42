package a509.sai42.notice.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 공고 차수·버전 목록(NTC-001)·정정 전후(NTC-006)·첨부 목록(NTC-004)을 실제 DB로 확인한다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class NoticeHistoryApiTest {

	private static final Instant T = Instant.parse("2026-11-06T01:00:00Z");

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	JdbcTemplate jdbc;

	UUID user;

	@BeforeEach
	void setUp() {
		user = users.save(User.signUp("hist-" + UUID.randomUUID() + "@sai42.co.kr", "회원", "{bcrypt}not-used",
			Instant.now())).getId();
	}

	@Test
	void 버전_목록은_공개_버전만_최신순이고_현재_버전을_표시한다() throws Exception {
		UUID notice = opportunity();
		UUID v1 = revision(notice, 1, "000", "용역 공고", payload("1000000", "202611101000", "조달청"), "FINALIZED");
		UUID v2 = revision(notice, 2, "001", "용역 공고(정정)", payload("1200000", "202611121000", "조달청"), "FINALIZED");
		revision(notice, 3, "002", "작성 중", payload("1300000", "202611131000", "조달청"), "DRAFT");

		call(get(NoticeHistoryController.BASE + "/versions", notice)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.length()").value(2))
			.andExpect(jsonPath("$.data[0].versionId").value(v2.toString()))
			.andExpect(jsonPath("$.data[0].order").value("001"))
			.andExpect(jsonPath("$.data[0].current").value(true))
			.andExpect(jsonPath("$.data[1].versionId").value(v1.toString()))
			.andExpect(jsonPath("$.data[1].current").value(false));
	}

	@Test
	void 정정_전후는_바뀐_항목만_원문_값으로_주고_변경_이력_행을_붙인다() throws Exception {
		UUID notice = opportunity();
		UUID v1 = revision(notice, 1, "000", "용역 공고", payload("1000000", "202611101000", "조달청"), "FINALIZED");
		UUID v2 = revision(notice, 2, "001", "용역 공고(정정)", payload("1200000", "202611121000", "조달청"), "FINALIZED");
		jdbc.update("""
			INSERT INTO notice_change_history (id, opportunity_revision_id, changed_at, changed_item_name, before_value,
			                                   after_value, change_division_name, canonical_item_id)
			VALUES (?, ?, ?, '입찰마감일시', '2026-11-10 10:00', '2026-11-12 10:00', '정정', 'change/1')
			""", IdGenerator.newId(), v2, Timestamp.from(T));

		call(get(NoticeHistoryController.BASE + "/changes", notice)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.length()").value(1))
			.andExpect(jsonPath("$.data[0].fromVersionId").value(v1.toString()))
			.andExpect(jsonPath("$.data[0].toVersionId").value(v2.toString()))
			.andExpect(jsonPath("$.data[0].fields.length()").value(3))
			.andExpect(jsonPath("$.data[0].fields[0].itemId").value("title"))
			.andExpect(jsonPath("$.data[0].fields[0].after").value("용역 공고(정정)"))
			.andExpect(jsonPath("$.data[0].fields[?(@.itemId == 'amount/ESTIMATED_PRICE')].before").value("1000000"))
			.andExpect(jsonPath("$.data[0].fields[?(@.itemId == 'amount/ESTIMATED_PRICE')].after").value("1200000"))
			.andExpect(jsonPath("$.data[0].fields[?(@.itemId == 'schedule/BID_CLOSE')].label").value("입찰 마감"))
			.andExpect(jsonPath("$.data[0].sourceHistory[0].changedItemName").value("입찰마감일시"));
	}

	@Test
	void 첨부_목록은_현재_버전_기본이고_과거_공개_버전도_볼_수_있으며_다른_공고_버전은_404다() throws Exception {
		UUID notice = opportunity();
		UUID v1 = revision(notice, 1, "000", "용역 공고", payload("1", "1", "조달청"), "FINALIZED");
		UUID v2 = revision(notice, 2, "001", "용역 공고(정정)", payload("2", "2", "조달청"), "FINALIZED");
		UUID old = document(v1, "stdNtceDocUrl", "STANDARD_NOTICE", "옛 공고서", "FAILED");
		failed(old, "ACCESS_DENIED");
		UUID spec = document(v2, "ntceSpecDocUrl1", "SPECIFICATION_ATTACHMENT", "과업지시서.hwp", "PENDING");
		failed(spec, "URL_MISSING");
		document(v2, "stdNtceDocUrl", "STANDARD_NOTICE", "표준공고서", "PENDING");

		call(get(NoticeHistoryController.BASE + "/documents", notice)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.length()").value(2))
			.andExpect(jsonPath("$.data[0].role").value("STANDARD_NOTICE"))
			.andExpect(jsonPath("$.data[0].versionId").value(v2.toString()))
			.andExpect(jsonPath("$.data[0].available").value(false))
			.andExpect(jsonPath("$.data[0].unavailableReason").value("NOT_DOWNLOADED"))
			.andExpect(jsonPath("$.data[0].downloadStatus").value("PENDING"))
			.andExpect(jsonPath("$.data[0].failureReason").doesNotExist())
			.andExpect(jsonPath("$.data[1].failureReason").value("URL_MISSING"));
		call(get(NoticeHistoryController.BASE + "/documents", notice).param("versionId", v1.toString()))
			.andExpect(jsonPath("$.data.length()").value(1))
			.andExpect(jsonPath("$.data[0].unavailableReason").value("DOWNLOAD_FAILED"))
			.andExpect(jsonPath("$.data[0].failureReason").value("ACCESS_DENIED"));
		UUID other = revision(opportunity(), 1, "000", "다른 공고", payload("1", "1", "x"), "FINALIZED");
		call(get(NoticeHistoryController.BASE + "/documents", notice).param("versionId", other.toString()))
			.andExpect(status().isNotFound());
	}

	@Test
	void 이전_버전_첨부는_현재_버전에_내용이_같은_첨부가_있으면_그_첨부_id를_sameContentAs로_준다() throws Exception {
		UUID notice = opportunity();
		UUID v1 = revision(notice, 1, "000", "용역 공고", payload("1", "1", "조달청"), "FINALIZED");
		UUID v2 = revision(notice, 2, "001", "용역 공고(정정)", payload("2", "2", "조달청"), "FINALIZED");
		String same = "a".repeat(64);
		UUID oldSame = downloaded(v1, "stdNtceDocUrl", "STANDARD_NOTICE", "공고서.pdf", same);
		UUID oldChanged = downloaded(v1, "ntceSpecDocUrl1", "SPECIFICATION_ATTACHMENT", "과업지시서.pdf", "b".repeat(64));
		UUID currentSame = downloaded(v2, "stdNtceDocUrl", "STANDARD_NOTICE", "공고서.pdf", same);
		downloaded(v2, "ntceSpecDocUrl1", "SPECIFICATION_ATTACHMENT", "과업지시서.pdf", "c".repeat(64));

		tools.jackson.databind.JsonNode previous = new tools.jackson.databind.ObjectMapper().readTree(call(get(NoticeHistoryController.BASE + "/documents", notice).param("versionId", v1.toString()))
			.andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).at("/data");
		java.util.Map<String, tools.jackson.databind.JsonNode> byId = new java.util.HashMap<>();
		previous.forEach(d -> byId.put(d.get("documentId").asText(), d));
		assertThat(byId.get(oldSame.toString()).get("sameContentAs").asText()).isEqualTo(currentSame.toString());
		assertThat(byId.get(oldChanged.toString()).get("sameContentAs").isNull()).isTrue();
		// 현재 버전 조회에는 넣지 않는다
		tools.jackson.databind.JsonNode current = new tools.jackson.databind.ObjectMapper().readTree(call(get(NoticeHistoryController.BASE + "/documents", notice))
			.andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).at("/data");
		current.forEach(d -> assertThat(d.get("sameContentAs").isNull()).isTrue());
	}

	private UUID downloaded(UUID revisionId, String key, String role, String name, String hash) {
		UUID object = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO stored_object (id, content_hash, hash_algorithm, byte_size, storage_status, retention_class, storage_uri, mime_type)
			VALUES (?, ?, 'SHA-256', 100, 'STORED', 'notice-attachment-v1', ?, 'application/pdf')
			""", object, hash, "notice-attachments/2026/11/" + UUID.randomUUID() + ".pdf");
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO document (id, opportunity_revision_id, source_document_key, document_role, original_name, source_url,
			                      source_refs_json, download_status, extraction_status, document_status, stored_object_id, content_hash)
			VALUES (?, ?, ?, ?, ?, 'https://www.g2b.go.kr/f', '[]'::jsonb, 'DOWNLOADED', 'NOT_STARTED', 'ACTIVE', ?, ?)
			""", id, revisionId, key, role, name, object, hash);
		return id;
	}

	@Test
	void 없는_공고는_404_공개_버전이_없으면_409다() throws Exception {
		call(get(NoticeHistoryController.BASE + "/versions", IdGenerator.newId())).andExpect(status().isNotFound());
		call(get(NoticeHistoryController.BASE + "/changes", opportunity())).andExpect(status().isConflict());
	}

	// ---- 도우미 ----

	private ResultActions call(MockHttpServletRequestBuilder request) throws Exception {
		return mockMvc.perform(request.header(DevAuthenticationFilter.HEADER, user.toString()));
	}

	private static String payload(String price, String close, String agency) {
		return """
			{"amount/ESTIMATED_PRICE":{"value":"%s","parse_status":"SUCCEEDED"},
			 "schedule/BID_CLOSE":{"value":"%s","parse_status":"SUCCEEDED"},
			 "organization/NOTICE_AGENCY":{"value":{"code":"1230000","name":"%s"},"parse_status":"SUCCEEDED"}}
			""".formatted(price, close, agency);
	}

	private UUID opportunity() {
		UUID id = IdGenerator.newId();
		String key = "R26HS" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", id, key, Timestamp.from(T), Timestamp.from(T), key);
		return id;
	}

	private UUID revision(UUID opportunityId, int no, String order, String title, String payload, String status) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status, finalized_at)
			VALUES (?, ?, ?, ?, ?, 'test', 'test', ?, ?, CAST(? AS jsonb), '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', ?, ?)
			""", id, opportunityId, no, order, title, "in-" + id, "cn-" + id, payload, status,
			"FINALIZED".equals(status) ? Timestamp.from(T.plusSeconds(no)) : null);
		return id;
	}

	private UUID document(UUID revisionId, String key, String role, String name, String downloadStatus) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO document (id, opportunity_revision_id, source_document_key, document_role, original_name, source_url,
			                      source_refs_json, download_status, extraction_status, document_status)
			VALUES (?, ?, ?, ?, ?, 'https://www.g2b.go.kr/f', '[]'::jsonb, ?, 'NOT_STARTED', 'ACTIVE')
			""", id, revisionId, key, role, name, downloadStatus);
		return id;
	}

	private void failed(UUID documentId, String errorCode) {
		jdbc.update("""
			UPDATE document SET download_attempt_count = 1, last_download_attempted_at = ?, last_download_error_code = ?
			WHERE id = ?
			""", Timestamp.from(T), errorCode, documentId);
	}
}
