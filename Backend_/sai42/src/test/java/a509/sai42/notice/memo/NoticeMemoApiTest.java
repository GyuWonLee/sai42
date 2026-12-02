package a509.sai42.notice.memo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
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
import tools.jackson.databind.ObjectMapper;

/**
 * 공고별 기업 팀 메모(ERD 148)를 실제 마이그레이션으로 검증한다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class NoticeMemoApiTest {

	private static final ObjectMapper JSON = new ObjectMapper();
	private static final Instant T = Instant.parse("2026-11-06T02:00:00Z");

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

	UUID author;
	UUID colleague;
	UUID admin;
	UUID company;
	UUID notice;
	String base;

	@BeforeEach
	void setUp() {
		author = user();
		colleague = user();
		admin = user();
		company = company();
		membership(author, company, "MEMBER", "CONNECTED");
		membership(colleague, company, "MEMBER", "CONNECTED");
		membership(admin, company, "ADMIN", "CONNECTED");
		notice = opportunity();
		base = "/api/v1/companies/" + company + "/notices/" + notice + "/memos";
	}

	@Test
	void 같은_기업_회원은_메모를_쓰고_최신순으로_보며_작성자만_mine이다() throws Exception {
		String first = memoId(as(author, post(base), "{\"body\":\"  첫 메모  \"}").andExpect(status().isCreated())
			.andExpect(jsonPath("$.data.body").value("첫 메모")).andExpect(jsonPath("$.data.version").value(0))
			.andExpect(jsonPath("$.data.mine").value(true)));
		as(colleague, post(base), "{\"body\":\"둘째 메모\"}").andExpect(status().isCreated());

		as(author, get(base)).andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(2))
			.andExpect(jsonPath("$.data[0].body").value("둘째 메모")).andExpect(jsonPath("$.data[0].mine").value(false))
			.andExpect(jsonPath("$.data[1].memoId").value(first)).andExpect(jsonPath("$.data[1].authorName").value("회원"));
		// 다른 기업에는 보이지 않는다
		UUID outsider = user();
		UUID other = company();
		membership(outsider, other, "MEMBER", "CONNECTED");
		as(outsider, get("/api/v1/companies/" + other + "/notices/" + notice + "/memos"))
			.andExpect(jsonPath("$.data.length()").value(0));
		as(outsider, get(base)).andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("COMPANY_ACCESS_DENIED"));
	}

	@Test
	void 작성자와_관리자만_수정_삭제하고_version이_다르면_412다() throws Exception {
		String memo = memoId(as(author, post(base), "{\"body\":\"원래 메모\"}"));

		as(colleague, patch(base + "/" + memo), "{\"body\":\"남이 고침\",\"version\":0}").andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("ROLE_NOT_ALLOWED"));
		as(author, patch(base + "/" + memo), "{\"body\":\"고친 메모\",\"version\":0}").andExpect(status().isOk())
			.andExpect(jsonPath("$.data.body").value("고친 메모")).andExpect(jsonPath("$.data.version").value(1));
		as(author, patch(base + "/" + memo), "{\"body\":\"옛 버전\",\"version\":0}").andExpect(status().isPreconditionFailed())
			.andExpect(jsonPath("$.error.code").value("VERSION_CONFLICT"));
		// 관리자는 남의 메모도 지울 수 있다
		as(admin, delete(base + "/" + memo).param("version", "1")).andExpect(status().isOk());
		as(author, get(base)).andExpect(jsonPath("$.data.length()").value(0));
		assertThat(jdbc.queryForObject("SELECT deleted_at IS NOT NULL FROM company_notice_memos WHERE id = ?::uuid",
			Boolean.class, memo)).isTrue();
		// 지운 메모의 원문은 즉시 지운다(약관 검토 11-09) — 기업 자료 정리 때까지 남기지 않음
		assertThat(jdbc.queryForObject("SELECT body FROM company_notice_memos WHERE id = ?::uuid", String.class, memo))
			.isEqualTo("[삭제된 메모]");
		as(author, patch(base + "/" + memo), "{\"body\":\"지운 메모\",\"version\":2}").andExpect(status().isNotFound());
	}

	@Test
	void 빈_메모와_긴_메모는_422_없는_공고는_404_승인_대기와_관리자_후보는_403이다() throws Exception {
		as(author, post(base), "{\"body\":\"   \"}").andExpect(status().isUnprocessableContent());
		as(author, post(base), "{\"body\":\"" + "가".repeat(2001) + "\"}").andExpect(status().isUnprocessableContent());
		as(author, post("/api/v1/companies/" + company + "/notices/" + UUID.randomUUID() + "/memos"), "{\"body\":\"메모\"}")
			.andExpect(status().isNotFound());

		UUID pending = user();
		membership(pending, company, "NONE", "JOIN_APPROVAL_PENDING");
		as(pending, get(base)).andExpect(status().isForbidden());
		UUID candidate = user();
		membership(candidate, company, "ADMIN_CANDIDATE", "AFFILIATION_REQUIRED");
		as(candidate, post(base), "{\"body\":\"후보 메모\"}").andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("AFFILIATION_VERIFICATION_REQUIRED"));
	}

	// ---- 도우미 ----

	private static String memoId(ResultActions result) throws Exception {
		return JSON.readTree(result.andReturn().getResponse().getContentAsString()).at("/data/memoId").asText();
	}

	private ResultActions as(UUID userId, MockHttpServletRequestBuilder request) throws Exception {
		return mockMvc.perform(request.header(DevAuthenticationFilter.HEADER, userId.toString()));
	}

	private ResultActions as(UUID userId, MockHttpServletRequestBuilder request, String json) throws Exception {
		return as(userId, request.contentType(MediaType.APPLICATION_JSON).content(json));
	}

	private UUID user() {
		return users.save(User.signUp("memo-" + UUID.randomUUID() + "@sai42.co.kr", "회원", "{bcrypt}not-used",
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

	private UUID opportunity() {
		UUID id = IdGenerator.newId();
		String key = "R26MM" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", id, key, Timestamp.from(T), Timestamp.from(T), key);
		return id;
	}
}
