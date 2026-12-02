package a509.sai42.company.affiliation.operator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;
import java.util.Map;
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

import com.jayway.jsonpath.JsonPath;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.affiliation.AffiliationEnums;
import a509.sai42.company.affiliation.CompanyAffiliationRequest;
import a509.sai42.company.affiliation.CompanyAffiliationRequest.AutoVerification;
import a509.sai42.company.affiliation.CompanyAffiliationRequestRepository;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 운영자 요약·가입 회사 목록. 다른 테스트의 행과 섞이지 않게 요약은 늘어난 수로, 회사 목록은 이 테스트 기업명으로 찾는다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class OperatorSummaryApiTest {

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	CompanyRepository companies;

	@Autowired
	MembershipCommandService membershipCommands;

	@Autowired
	CompanyAffiliationRequestRepository affiliationRequests;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate transactionTemplate;

	private UUID operatorId;
	private String tag;

	@BeforeEach
	void setUp() {
		operatorId = createUser("operator");
		jdbc.update("UPDATE users SET service_role = 'OPERATOR' WHERE id = ?", operatorId);
		tag = "요약" + UUID.randomUUID().toString().substring(0, 8);
	}

	@Test
	void 요약은_상태별_건수와_배정과_파기_실패를_센다() throws Exception {
		Map<String, Object> before = summary();
		UUID mine = candidateRequest(createCompany(tag + "가"));
		UUID unassigned = candidateRequest(createCompany(tag + "나"));
		UUID failed = candidateRequest(createCompany(tag + "다"));
		jdbc.update("""
			UPDATE company_affiliation_requests SET status = 'OPERATOR_REVIEW_PENDING', submitted_at = now()
			WHERE id IN (?, ?)
			""", mine, unassigned);
		jdbc.update("UPDATE company_affiliation_requests SET assigned_operator_id = ? WHERE id = ?", operatorId, mine);
		jdbc.update("""
			UPDATE company_affiliation_requests SET status = 'WITHDRAWN', closed_at = now(), close_reason = 'TEST',
			       disposal_status = 'FAILED' WHERE id = ?
			""", failed);

		Map<String, Object> after = summary();

		assertThat(delta(before, after, "reviewPending")).isEqualTo(2);
		assertThat(delta(before, after, "reviewPendingAssignedToMe")).isEqualTo(1);
		assertThat(delta(before, after, "reviewPendingUnassigned")).isEqualTo(1);
		assertThat(delta(before, after, "disposalFailed")).isEqualTo(1);
		assertThat(delta(before, after, "documentsRequired")).isZero();
	}

	@Test
	void 가입_회사_목록은_최근_순이고_확인_상태와_회원_수를_보여_준다() throws Exception {
		UUID noMember = createCompany(tag + "회원없음");
		UUID candidateOnly = createCompany(tag + "후보만");
		candidateRequest(candidateOnly);
		UUID confirmed = createCompany(tag + "관리자");
		UUID admin = createUser("admin");
		UUID member = createUser("member");
		transactionTemplate.executeWithoutResult(status -> {
			membershipCommands.confirmFirstAdmin(admin, confirmed, Instant.now());
		});
		jdbc.update("""
			INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, domain_verified,
			                             joined_at)
			VALUES (?, ?, ?, 'MEMBER', 'CONNECTED', false, now())
			""", IdGenerator.newId(), member, confirmed);

		String body = as(get("/api/v1/operator/companies").param("keyword", tag))
			.andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

		assertThat(JsonPath.<List<String>>read(body, "$.data.items[*].companyId"))
			.containsExactly(confirmed.toString(), candidateOnly.toString(), noMember.toString());
		assertThat(JsonPath.<String>read(body, "$.data.items[0].verificationStatus")).isEqualTo("ADMIN_CONFIRMED");
		assertThat(JsonPath.<Integer>read(body, "$.data.items[0].memberCount")).isEqualTo(2);
		assertThat(JsonPath.<String>read(body, "$.data.items[1].verificationStatus")).isEqualTo("CANDIDATE_ONLY");
		assertThat(JsonPath.<Integer>read(body, "$.data.items[1].candidateCount")).isEqualTo(1);
		assertThat(JsonPath.<Integer>read(body, "$.data.items[1].openVerificationCount")).isEqualTo(1);
		assertThat(JsonPath.<String>read(body, "$.data.items[2].verificationStatus")).isEqualTo("NO_MEMBER");
		assertThat(JsonPath.<String>read(body, "$.data.items[0].createdAt")).isNotBlank();
		// 회원 개인정보는 주지 않는다
		assertThat(body).doesNotContain("@sai42.co.kr").doesNotContain("홍길동");
	}

	@Test
	void 정리가_끝난_기업에_다시_가입하면_다시_가입한_날이_가입일이고_그_순서로_보인다() throws Exception {
		UUID rejoined = createCompany(tag + "재가입");
		UUID later = createCompany(tag + "나중");
		// 처음 생긴 날은 더 이르지만 정리 뒤 다시 가입해 확인 시각이 새로 찍혔다
		jdbc.update("UPDATE companies SET verified_at = now() + interval '1 minute' WHERE id = ?", rejoined);
		Instant verifiedAt = jdbc.queryForObject("SELECT verified_at FROM companies WHERE id = ?", Instant.class,
			rejoined);

		String page = as(get("/api/v1/operator/companies").param("keyword", tag).param("size", "1"))
			.andExpect(jsonPath("$.data.items[0].companyId").value(rejoined.toString()))
			.andReturn().getResponse().getContentAsString();
		assertThat(Instant.parse(JsonPath.read(page, "$.data.items[0].createdAt"))).isEqualTo(verifiedAt);
		as(get("/api/v1/operator/companies").param("keyword", tag).param("size", "1")
				.param("cursor", JsonPath.<String>read(page, "$.data.nextCursor")))
			.andExpect(jsonPath("$.data.items[0].companyId").value(later.toString()))
			.andExpect(jsonPath("$.data.hasNext").value(false));
	}

	@Test
	void 사업자번호는_하이픈이_있어도_찾고_다음_페이지는_cursor로_본다() throws Exception {
		UUID first = createCompany(tag + "일");
		UUID second = createCompany(tag + "이");
		String brn = jdbc.queryForObject("SELECT business_registration_no FROM companies WHERE id = ?", String.class,
			first);
		String hyphenated = brn.substring(0, 3) + "-" + brn.substring(3, 5) + "-" + brn.substring(5);

		as(get("/api/v1/operator/companies").param("keyword", hyphenated))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.items[0].companyId").value(first.toString()));

		String page = as(get("/api/v1/operator/companies").param("keyword", tag).param("size", "1"))
			.andExpect(jsonPath("$.data.items[0].companyId").value(second.toString()))
			.andExpect(jsonPath("$.data.hasNext").value(true))
			.andReturn().getResponse().getContentAsString();
		as(get("/api/v1/operator/companies").param("keyword", tag).param("size", "1")
				.param("cursor", JsonPath.<String>read(page, "$.data.nextCursor")))
			.andExpect(jsonPath("$.data.items[0].companyId").value(first.toString()))
			.andExpect(jsonPath("$.data.hasNext").value(false));
	}

	@Test
	void 운영자가_아니면_볼_수_없다() throws Exception {
		UUID user = createUser("user");
		mockMvc.perform(get("/api/v1/operator/summary").header(DevAuthenticationFilter.HEADER, user.toString()))
			.andExpect(status().isForbidden());
		mockMvc.perform(get("/api/v1/operator/companies").header(DevAuthenticationFilter.HEADER, user.toString()))
			.andExpect(status().isForbidden());
	}

	private Map<String, Object> summary() throws Exception {
		String body = as(get("/api/v1/operator/summary")).andExpect(status().isOk())
			.andReturn().getResponse().getContentAsString();
		return JsonPath.read(body, "$.data");
	}

	private static long delta(Map<String, Object> before, Map<String, Object> after, String key) {
		return ((Number)after.get(key)).longValue() - ((Number)before.get(key)).longValue();
	}

	private ResultActions as(MockHttpServletRequestBuilder request) throws Exception {
		return mockMvc.perform(request.header(DevAuthenticationFilter.HEADER, operatorId.toString()));
	}

	private UUID candidateRequest(UUID company) {
		UUID candidate = createUser("candidate");
		return transactionTemplate.execute(status -> {
			membershipCommands.registerAdminCandidate(candidate, company);
			return affiliationRequests.save(CompanyAffiliationRequest.documentsRequired(company, candidate,
				new AutoVerification("01", "other.co.kr", AffiliationEnums.HomepageSource.FSC, false,
					"DOMAIN_MISMATCH", "{\"policyVersion\":\"test\"}", "test"))).getId();
		});
	}

	private UUID createUser(String prefix) {
		return users.save(User.signUp(prefix + "-" + UUID.randomUUID() + "@sai42.co.kr", "홍길동", "{bcrypt}not-used",
			Instant.now())).getId();
	}

	private UUID createCompany(String name) {
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		transactionTemplate.executeWithoutResult(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, name));
		return companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
	}
}
