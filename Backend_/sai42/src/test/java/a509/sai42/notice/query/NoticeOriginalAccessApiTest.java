package a509.sai42.notice.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 공고 원문 접근(ORG-001)을 실제 DB(002·003·006·007)와 테스트 저장소로 확인한다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class NoticeOriginalAccessApiTest {

	private static final Instant T = Instant.parse("2026-11-05T01:00:00Z");
	private static final String HASH = "1ba41741faa1245aec409550f2a36266f5073e0e075f0e708fa2706d797f76cf";

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	JdbcTemplate jdbc;

	UUID user;

	@BeforeEach
	void setUp() {
		user = users.save(User.signUp("orig-" + UUID.randomUUID() + "@sai42.co.kr", "회원", "{bcrypt}not-used",
			Instant.now())).getId();
	}

	@Test
	void 원문_링크와_저장된_첨부의_서명_URL을_주고_같은_파일과_못_받은_첨부를_구분한다() throws Exception {
		UUID notice = opportunity();
		UUID version = revision(notice, "NOT_READY", "https://www.g2b.go.kr/link/PNPE027_01/single/?bidPbancNo=X");
		UUID spec = document(version, "ntceSpecDocUrl1", "SPECIFICATION_ATTACHMENT", "공고문.pdf", "DOWNLOADED",
			storedObject(HASH));
		UUID standard = document(version, "stdNtceDocUrl", "STANDARD_NOTICE", "표준공고서", "DOWNLOADED",
			storedObject(HASH));
		UUID pending = document(version, "ntceSpecDocUrl2", "SPECIFICATION_ATTACHMENT", "과업지시서.hwp", "PENDING", null);

		call(notice).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.noticeVersionId").value(version.toString()))
			.andExpect(jsonPath("$.data.sourceUrl").value(Matchers.startsWith("https://www.g2b.go.kr/")))
			// 표준 공고서가 먼저
			.andExpect(jsonPath("$.data.attachments[0].documentId").value(standard.toString()))
			.andExpect(jsonPath("$.data.attachments[0].available").value(true))
			.andExpect(jsonPath("$.data.attachments[0].downloadUrl").value(Matchers.containsString("disposition=attachment")))
			.andExpect(jsonPath("$.data.attachments[0].sha256").value(HASH))
			.andExpect(jsonPath("$.data.attachments[0].expiresAt").value(Matchers.notNullValue()))
			// 같은 바이트의 규격서는 먼저 나온 표준 공고서를 가리킨다
			.andExpect(jsonPath("$.data.attachments[1].documentId").value(spec.toString()))
			.andExpect(jsonPath("$.data.attachments[1].sameContentAs").value(standard.toString()))
			.andExpect(jsonPath("$.data.attachments[2].documentId").value(pending.toString()))
			.andExpect(jsonPath("$.data.attachments[2].available").value(false))
			.andExpect(jsonPath("$.data.attachments[2].downloadUrl").doesNotExist())
			.andExpect(jsonPath("$.data.attachments[2].unavailableReason").value("NOT_DOWNLOADED"))
			.andExpect(jsonPath("$.data.attachments[2].sourceUrl").value("https://www.g2b.go.kr/f"));
	}

	@Test
	void 품질_BLOCKED면_저장된_첨부도_내려주지_않는다() throws Exception {
		UUID notice = opportunity();
		UUID version = revision(notice, "BLOCKED", null);
		document(version, "ntceSpecDocUrl1", "SPECIFICATION_ATTACHMENT", "공고문.pdf", "DOWNLOADED", storedObject(HASH));

		call(notice).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.sourceUrl").doesNotExist())
			.andExpect(jsonPath("$.data.attachments[0].available").value(false))
			.andExpect(jsonPath("$.data.attachments[0].unavailableReason").value("QUALITY_BLOCKED"))
			.andExpect(jsonPath("$.data.attachments[0].downloadUrl").doesNotExist());
	}

	@Test
	void 없는_공고는_404_공개_버전이_없으면_409다() throws Exception {
		call(IdGenerator.newId()).andExpect(status().isNotFound());
		// 공고는 있지만 공개(FINALIZED) 버전이 없음
		call(opportunity()).andExpect(status().isConflict());
	}

	@Test
	void 내려받기_불가_사유_매핑() {
		assertThat(NoticeOriginalAccessService.unavailableReason("ACTIVE", "DOWNLOADED", "STORED", false)).isNull();
		assertThat(NoticeOriginalAccessService.unavailableReason("DELETED", "DOWNLOADED", "STORED", false))
			.isEqualTo("DELETED");
		assertThat(NoticeOriginalAccessService.unavailableReason("ACTIVE", "DOWNLOADED", "DELETED", false))
			.isEqualTo("DELETED");
		assertThat(NoticeOriginalAccessService.unavailableReason("ACTIVE", "FAILED", null, false))
			.isEqualTo("DOWNLOAD_FAILED");
		assertThat(NoticeOriginalAccessService.unavailableReason("ACTIVE", "DOWNLOADED", "DELETE_PENDING", false))
			.isEqualTo("STORAGE_UNAVAILABLE");
	}

	// ---- 도우미 ----

	private ResultActions call(UUID notice) throws Exception {
		return mockMvc.perform(get(NoticeOriginalAccessController.PATH, notice)
			.header(DevAuthenticationFilter.HEADER, user.toString()));
	}

	private UUID opportunity() {
		UUID id = IdGenerator.newId();
		String key = "R26OA" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", id, key, Timestamp.from(T), Timestamp.from(T), key);
		return id;
	}

	private UUID revision(UUID opportunityId, String overall, String detailUrl) {
		UUID id = IdGenerator.newId();
		String review = "BLOCKED".equals(overall) ? "REJECTED" : "UNREVIEWED";
		String payload = detailUrl == null ? "{}"
			: "{\"link/NOTICE_DETAIL\":{\"value\":\"" + detailUrl + "\",\"parse_status\":\"SUCCEEDED\"}}";
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status, finalized_at)
			VALUES (?, ?, 1, '000', '원문 테스트', 'test', 'test', ?, ?, CAST(? AS jsonb), '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        CAST(? AS jsonb), ?, 1, 'UNKNOWN', 'FINALIZED', ?)
			""", id, opportunityId, "in-" + id, "cn-" + id, payload,
			"{\"collection_status\":\"SUCCEEDED\",\"extraction_status\":\"NOT_STARTED\",\"normalization_status\":\"NOT_STARTED\",\"review_status\":\"" + review + "\"}",
			overall, Timestamp.from(T));
		return id;
	}

	private UUID storedObject(String hash) {
		UUID id = IdGenerator.newId();
		String key = "2026/11/" + UUID.randomUUID() + ".pdf";
		jdbc.update("""
			INSERT INTO stored_object (id, content_hash, hash_algorithm, byte_size, storage_status, retention_class,
			                           storage_uri, mime_type)
			VALUES (?, ?, 'SHA-256', 85519, 'STORED', 'notice-attachment-v1', ?, 'application/pdf')
			""", id, hash, "notice-attachments/" + key);
		return id;
	}

	private UUID document(UUID revisionId, String key, String role, String name, String downloadStatus, UUID objectId) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO document (id, opportunity_revision_id, source_document_key, document_role, original_name, source_url,
			                      source_refs_json, download_status, extraction_status, document_status, stored_object_id,
			                      content_hash)
			VALUES (?, ?, ?, ?, ?, 'https://www.g2b.go.kr/f', '[]'::jsonb, ?, 'NOT_STARTED', 'ACTIVE', ?, ?)
			""", id, revisionId, key, role, name, downloadStatus, objectId, objectId == null ? null : HASH);
		return id;
	}
}
