package a509.sai42.notice.hidden;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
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
import tools.jackson.databind.ObjectMapper;

/**
 * 개인 숨김·해제·숨긴 공고 목록을 실제 마이그레이션(002·003·140·149)으로 검증한다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class HiddenNoticeApiTest {

	private static final ObjectMapper JSON = new ObjectMapper();
	private static final Instant T = Instant.parse("2026-11-05T01:00:00Z");
	private static final String PATH = HiddenNoticeController.HIDDEN_PATH;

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
	void 연결된_회원은_숨기고_다시_숨겨도_처음_시각을_돌려주며_해제하면_목록에서_빠진다() throws Exception {
		UUID notice = notice("FINALIZED", "ACTIVE");

		String first = as(member, put(PATH + "/" + notice)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.hidden").value(true)).andExpect(jsonPath("$.data.created").value(true))
			.andExpect(jsonPath("$.data.companyId").value(company.toString()))
			.andReturn().getResponse().getContentAsString();
		String hiddenAt = JSON.readTree(first).at("/data/hiddenAt").asText();
		as(member, put(PATH + "/" + notice)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.created").value(false)).andExpect(jsonPath("$.data.hiddenAt").value(hiddenAt));
		as(member, get(PATH)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.items.length()").value(1))
			.andExpect(jsonPath("$.data.items[0].noticeId").value(notice.toString()))
			.andExpect(jsonPath("$.data.items[0].accessible").value(true))
			.andExpect(jsonPath("$.data.items[0].notice.title").value("숨김 테스트"));

		as(member, delete(PATH + "/" + notice)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.hidden").value(false)).andExpect(jsonPath("$.data.released").value(true));
		// 숨기지 않은 공고 해제도 200
		as(member, delete(PATH + "/" + notice)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.released").value(false));
		as(member, get(PATH)).andExpect(jsonPath("$.data.items.length()").value(0));
		// 해제는 행을 지우지 않는다(열람 상태 보존)
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM user_notice_states WHERE user_id = ? AND opportunity_id = ? AND NOT is_hidden
			  AND hidden_at IS NULL
			""", Integer.class, member, notice)).isEqualTo(1);
	}

	@Test
	void 관리자_후보_가입_승인_대기_연결_없음은_숨김_해제_목록을_쓸_수_없다() throws Exception {
		UUID notice = notice("FINALIZED", "ACTIVE");
		UUID candidate = user();
		membership(candidate, company(), "ADMIN_CANDIDATE", "AFFILIATION_REQUIRED");
		UUID pending = user();
		membership(pending, company, "NONE", "JOIN_APPROVAL_PENDING");
		UUID unlinked = user();

		as(candidate, put(PATH + "/" + notice)).andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("AFFILIATION_VERIFICATION_REQUIRED"));
		as(pending, put(PATH + "/" + notice)).andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("COMPANY_ACCESS_DENIED"));
		as(unlinked, get(PATH)).andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("COMPANY_ACCESS_DENIED"));
		as(unlinked, delete(PATH + "/" + notice)).andExpect(status().isForbidden());
		assertThat(jdbc.queryForObject("SELECT count(*) FROM user_notice_states WHERE opportunity_id = ?", Integer.class,
			notice)).isZero();
	}

	@Test
	void 없는_공고와_신청_단위는_404_공개_버전_없는_공고는_409다() throws Exception {
		as(member, put(PATH + "/" + IdGenerator.newId())).andExpect(status().isNotFound());
		as(member, put(PATH + "/" + opportunity("APPLICATION_UNIT", "1", "ACTIVE"))).andExpect(status().isNotFound());
		as(member, put(PATH + "/" + notice("DRAFT", "ACTIVE"))).andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("STATE_CONFLICT"));
	}

	@Test
	void 숨김은_기업_문맥별이고_다른_사용자의_숨김은_보이지_않는다() throws Exception {
		UUID notice = notice("FINALIZED", "ACTIVE");
		UUID colleague = user();
		membership(colleague, company, "MEMBER", "CONNECTED");

		as(member, put(PATH + "/" + notice)).andExpect(status().isOk());

		// 같은 기업 동료에게도 숨김은 개인 것이다(기업 전체 숨김 없음)
		as(colleague, get(PATH)).andExpect(jsonPath("$.data.items.length()").value(0));
		assertThat(jdbc.queryForObject("SELECT company_id FROM user_notice_states WHERE user_id = ? AND opportunity_id = ?",
			UUID.class, member, notice)).isEqualTo(company);
	}

	@Test
	void 목록은_최근_숨긴_순이고_cursor로_이어_받는다() throws Exception {
		UUID older = notice("FINALIZED", "ACTIVE");
		UUID newer = notice("FINALIZED", "CANCELLED");
		hiddenRow(older, T);
		hiddenRow(newer, T.plusSeconds(60));

		String page = as(member, get(PATH).param("size", "1")).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.items[0].noticeId").value(newer.toString()))
			.andExpect(jsonPath("$.data.items[0].notice.cancelled").value(true))
			.andExpect(jsonPath("$.data.hasNext").value(true))
			.andReturn().getResponse().getContentAsString();
		String cursor = JSON.readTree(page).at("/data/nextCursor").asText();
		as(member, get(PATH).param("size", "1").param("cursor", cursor))
			.andExpect(jsonPath("$.data.items[0].noticeId").value(older.toString()))
			.andExpect(jsonPath("$.data.hasNext").value(false));
		as(member, get(PATH).param("cursor", "not-a-cursor")).andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
	}

	// ---- 도우미 ----

	private ResultActions as(UUID userId, MockHttpServletRequestBuilder request) throws Exception {
		return mockMvc.perform(request.header(DevAuthenticationFilter.HEADER, userId.toString()));
	}

	private void hiddenRow(UUID notice, Instant hiddenAt) {
		jdbc.update("""
			INSERT INTO user_notice_states (user_id, company_id, opportunity_id, is_hidden, hidden_at)
			VALUES (?, ?, ?, true, ?)
			""", member, company, notice, Timestamp.from(hiddenAt));
	}

	private UUID user() {
		return users.save(User.signUp("hidden-" + UUID.randomUUID() + "@sai42.co.kr", "회원", "{bcrypt}not-used",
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

	private UUID notice(String revisionStatus, String recordStatus) {
		UUID id = opportunity("ANNOUNCEMENT", "", recordStatus);
		revision(id, revisionStatus, null);
		return id;
	}

	private void revision(UUID id, String revisionStatus, UUID parentRevision) {
		UUID revision = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload,
			    input_source_refs_json, input_components_json, quality_state_json, overall_status, current_transition_seq,
			    history_completeness, revision_status, finalized_at, parent_opportunity_revision_id)
			VALUES (?, ?, 1, '000', '숨김 테스트', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', ?, ?, ?)
			""", revision, id, "in-" + revision, "cn-" + revision, revisionStatus,
			"FINALIZED".equals(revisionStatus) ? Timestamp.from(T) : null, parentRevision);
	}

	private UUID opportunity(String unitType, String unitKey, String recordStatus) {
		UUID id = IdGenerator.newId();
		String key = "R26HD" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, ?, 'PROCUREMENT', ?, ?, ?)
			""", id, key, Timestamp.from(T), Timestamp.from(T), recordStatus, unitType, key, unitKey);
		return id;
	}
}
