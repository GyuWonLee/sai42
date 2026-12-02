package a509.sai42.notice.read;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 공고 읽음 기록·조회를 실제 마이그레이션(002·003·140·149)으로 검증한다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class NoticeReadApiTest {

	private static final Instant T = Instant.parse("2026-11-05T01:00:00Z");

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	CompanyRepository companies;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	JdbcTemplate jdbc;

	UUID member;
	UUID company;

	@BeforeEach
	void setUp() {
		member = user();
		company = company();
		membership(member, company, "MEMBER", "CONNECTED");
	}

	@Test
	void 상세를_열면_읽음이_되고_정정_버전이_공개되면_다시_안_읽음이다() throws Exception {
		UUID notice = opportunity("ANNOUNCEMENT", "", "ACTIVE");
		UUID v1 = revision(notice, 1, "FINALIZED");

		as(member, get(path(NoticeReadController.READ_STATE_PATH, notice))).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.unread").value(true))
			.andExpect(jsonPath("$.data.lastSeenRevisionNo").doesNotExist());
		view(member, notice, v1).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.unread").value(false))
			.andExpect(jsonPath("$.data.lastSeenRevisionNo").value(1))
			.andExpect(jsonPath("$.data.companyId").value(company.toString()));

		// 정정 버전 공개 → 다시 안 읽음
		UUID v2 = revision(notice, 2, "FINALIZED");
		as(member, get(path(NoticeReadController.READ_STATE_PATH, notice)))
			.andExpect(jsonPath("$.data.latestRevisionNo").value(2)).andExpect(jsonPath("$.data.unread").value(true));
		view(member, notice, v2).andExpect(jsonPath("$.data.unread").value(false));
		// 예전 버전을 다시 열어도 줄지 않는다
		view(member, notice, v1).andExpect(jsonPath("$.data.lastSeenRevisionNo").value(2))
			.andExpect(jsonPath("$.data.unread").value(false));
	}

	@Test
	void 읽음_기록은_숨김을_바꾸지_않는다() throws Exception {
		UUID notice = opportunity("ANNOUNCEMENT", "", "ACTIVE");
		UUID v1 = revision(notice, 1, "FINALIZED");
		jdbc.update("""
			INSERT INTO user_notice_states (user_id, company_id, opportunity_id, is_hidden, hidden_at)
			VALUES (?, ?, ?, true, ?)
			""", member, company, notice, Timestamp.from(T));

		view(member, notice, v1).andExpect(status().isOk());

		assertThat(jdbc.queryForObject("""
			SELECT is_hidden FROM user_notice_states WHERE user_id = ? AND company_id = ? AND opportunity_id = ?
			""", Boolean.class, member, company, notice)).isTrue();
	}

	@Test
	void 관리자_후보는_기록할_수_있고_가입_승인_대기_연결_없음은_403이다() throws Exception {
		UUID notice = opportunity("ANNOUNCEMENT", "", "ACTIVE");
		UUID v1 = revision(notice, 1, "FINALIZED");
		UUID candidate = user();
		membership(candidate, company(), "ADMIN_CANDIDATE", "AFFILIATION_REQUIRED");
		UUID pending = user();
		membership(pending, company, "NONE", "JOIN_APPROVAL_PENDING");

		view(candidate, notice, v1).andExpect(status().isOk()).andExpect(jsonPath("$.data.unread").value(false));
		view(pending, notice, v1).andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("COMPANY_ACCESS_DENIED"));
		view(user(), notice, v1).andExpect(status().isForbidden());
	}

	@Test
	void 없는_공고는_404_다른_공고의_버전이나_DRAFT는_409다() throws Exception {
		UUID notice = opportunity("ANNOUNCEMENT", "", "ACTIVE");
		revision(notice, 1, "FINALIZED");
		UUID draft = revision(notice, 2, "DRAFT");
		UUID other = opportunity("ANNOUNCEMENT", "", "ACTIVE");
		UUID otherVersion = revision(other, 1, "FINALIZED");

		view(member, IdGenerator.newId(), otherVersion).andExpect(status().isNotFound());
		view(member, notice, draft).andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("STATE_CONFLICT"));
		view(member, notice, otherVersion).andExpect(status().isConflict());
		assertThat(jdbc.queryForObject("SELECT count(*) FROM user_notice_states WHERE opportunity_id = ?", Integer.class,
			notice)).isZero();
	}

	// ---- 도우미 ----

	private ResultActions view(UUID userId, UUID notice, UUID version) throws Exception {
		return as(userId, post(path(NoticeReadController.VIEWS_PATH, notice)).contentType(MediaType.APPLICATION_JSON)
			.content("{\"noticeVersionId\":\"" + version + "\"}"));
	}

	private static String path(String template, UUID notice) {
		return template.replace("{noticeId}", notice.toString());
	}

	private ResultActions as(UUID userId, MockHttpServletRequestBuilder request) throws Exception {
		return mockMvc.perform(request.header(DevAuthenticationFilter.HEADER, userId.toString()));
	}

	private UUID user() {
		return users.save(User.signUp("read-" + UUID.randomUUID() + "@sai42.co.kr", "회원", "{bcrypt}not-used",
			Instant.now())).getId();
	}

	private UUID company() {
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		tx.executeWithoutResult(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, "테스트"));
		return companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
	}

	private void membership(UUID userId, UUID companyId, String role, String connection) {
		jdbc.update("""
			INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, domain_verified, joined_at)
			VALUES (?, ?, ?, ?, ?, false, ?)
			""", IdGenerator.newId(), userId, companyId, role, connection,
			"CONNECTED".equals(connection) ? Timestamp.from(T) : null);
	}

	private UUID revision(UUID opportunityId, long revisionNo, String revisionStatus) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload,
			    input_source_refs_json, input_components_json, quality_state_json, overall_status, current_transition_seq,
			    history_completeness, revision_status, finalized_at)
			VALUES (?, ?, ?, '000', '읽음 테스트', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', ?, ?)
			""", id, opportunityId, revisionNo, "in-" + id, "cn-" + id, revisionStatus,
			"FINALIZED".equals(revisionStatus) ? Timestamp.from(T) : null);
		return id;
	}

	private UUID opportunity(String unitType, String unitKey, String recordStatus) {
		UUID id = IdGenerator.newId();
		String key = "R26RD" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, ?, 'PROCUREMENT', ?, ?, ?)
			""", id, key, Timestamp.from(T), Timestamp.from(T), recordStatus, unitType, key, unitKey);
		return id;
	}
}
