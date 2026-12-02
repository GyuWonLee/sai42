package a509.sai42.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.support.IntegrationTest;

/**
 * 계정 설정: 본인 이름 변경(PATCH /users/me).
 */
@IntegrationTest
@AutoConfigureMockMvc
class AccountSettingsApiTest {

	private static final String ME = "/api/v1/users/me";
	private static final String PASSWORD = "Sai42-password!";

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	CompanyRepository companies;

	@Autowired
	PasswordEncoder passwordEncoder;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate transactionTemplate;

	@Test
	void 이름을_바꾸면_내_정보와_기업_회원_목록에_바로_보인다() throws Exception {
		UUID companyId = createCompany();
		UUID adminId = createUser(User.signUp(email("admin"), "관리자", hash(), Instant.now()));
		String memberEmail = email("member");
		UUID memberId = createUser(User.signUp(memberEmail, "옛이름", hash(), Instant.now()));
		insertMember(adminId, companyId, "ADMIN");
		insertMember(memberId, companyId, "MEMBER");

		// 앞뒤 공백은 지우고 저장한다
		rename(memberId, "  새 이름  ").andExpect(status().isOk())
			.andExpect(jsonPath("$.data.userId").value(memberId.toString()))
			.andExpect(jsonPath("$.data.name").value("새 이름"))
			.andExpect(jsonPath("$.data.companyRole").value("MEMBER"));

		as(memberId, get(ME)).andExpect(jsonPath("$.data.name").value("새 이름"));
		as(adminId, get("/api/v1/companies/{companyId}/members", companyId)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.items[?(@.email == '" + memberEmail + "')].name").value("새 이름"));
		assertThat(jdbc.queryForObject("SELECT display_name FROM users WHERE id = ?", String.class, memberId))
			.isEqualTo("새 이름");
	}

	@Test
	void 비었거나_50자를_넘으면_422() throws Exception {
		UUID userId = createUser(User.signUp(email("user"), "그대로", hash(), Instant.now()));

		for (String name : new String[] {"", "   ", "가".repeat(51)}) {
			rename(userId, name).andExpect(status().isUnprocessableEntity())
				.andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
		}
		rename(userId, "가".repeat(50)).andExpect(status().isOk());
	}

	@Test
	void 탈퇴한_계정은_401이고_운영자도_바꿀_수_있다() throws Exception {
		UUID withdrawn = createUser(User.signUp(email("gone"), "떠난회원", hash(), Instant.now()));
		transactionTemplate.executeWithoutResult(status -> users.findById(withdrawn).orElseThrow()
			.withdraw(Instant.now(), hash()));
		rename(withdrawn, "다시").andExpect(status().isUnauthorized());

		UUID operator = createUser(User.operator(email("ops"), "운영자", hash(), Instant.now()));
		rename(operator, "운영 담당").andExpect(status().isOk())
			.andExpect(jsonPath("$.data.name").value("운영 담당"))
			.andExpect(jsonPath("$.data.serviceRole").value("OPERATOR"));
	}

	private ResultActions rename(UUID userId, String name) throws Exception {
		return as(userId, patch(ME).contentType(MediaType.APPLICATION_JSON)
			.content("{\"name\":\"" + name + "\"}"));
	}

	private ResultActions as(UUID userId, MockHttpServletRequestBuilder request) throws Exception {
		return mockMvc.perform(request.header(DevAuthenticationFilter.HEADER, userId.toString()));
	}

	private UUID createUser(User user) {
		return users.save(user).getId();
	}

	private String hash() {
		return passwordEncoder.encode(PASSWORD);
	}

	private static String email(String prefix) {
		return prefix + "-" + UUID.randomUUID() + "@sai42.co.kr";
	}

	private void insertMember(UUID userId, UUID companyId, String role) {
		jdbc.update("""
			INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, domain_verified,
			                             joined_at)
			VALUES (?, ?, ?, ?, 'CONNECTED', false, now())
			""", IdGenerator.newId(), userId, companyId, role);
	}

	private UUID createCompany() {
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		transactionTemplate.executeWithoutResult(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, "테스트"));
		return companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
	}
}
