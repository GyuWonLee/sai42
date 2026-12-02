package a509.sai42.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.audit.OperatorAuditLogRepository;
import a509.sai42.user.OperatorBootstrapProperties.Account;
import a509.sai42.support.IntegrationTest;

/**
 * 운영자 계정 초기 생성. 설정은 테스트에서 직접 넣고, 만든 계정으로 실제 로그인 API를 부른다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class OperatorBootstrapTest {

	private static final String PASSWORD = "Operator!2026";

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	OperatorAuditLogRepository auditLogs;

	@Autowired
	TransactionTemplate transactionTemplate;

	@Autowired
	PasswordEncoder passwordEncoder;

	@Autowired
	Clock clock;

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void 없으면_기업_연결_없는_운영자로_만들고_로그인할_수_있다() throws Exception {
		String email = "ops-" + UUID.randomUUID() + "@sai42.co.kr";

		// 설정의 이메일은 앞뒤 공백을 지우고 소문자로 맞춘다
		Account mixedCase = new Account(" " + email.toUpperCase() + " ", "사이42 운영자",
			passwordEncoder.encode(PASSWORD));
		assertThat(bootstrap(mixedCase).ensure(mixedCase)).isTrue();

		Map<String, Object> row = jdbc.queryForMap(
			"SELECT id, service_role, display_name, email_verified_at FROM users WHERE email_normalized = ?", email);
		assertThat(row).containsEntry("service_role", "OPERATOR").containsEntry("display_name", "사이42 운영자");
		assertThat(row.get("email_verified_at")).isNotNull();
		UUID operatorId = (UUID)row.get("id");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM company_members WHERE user_id = ?", Integer.class,
			operatorId)).isZero();
		assertThat(jdbc.queryForList("""
			SELECT action_type FROM operator_audit_logs WHERE target_type = 'USER' AND target_id = ?
			""", String.class, operatorId)).containsExactly(OperatorBootstrap.ACTION);

		mockMvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.user.serviceRole").value("OPERATOR"))
			.andExpect(jsonPath("$.data.user.companyId").doesNotExist());
	}

	@Test
	void 다시_시작해도_계정은_하나다() {
		String email = "ops-" + UUID.randomUUID() + "@sai42.co.kr";
		Account account = account(email);
		OperatorBootstrap bootstrap = bootstrap(account);

		assertThat(bootstrap.ensure(account)).isTrue();
		assertThat(bootstrap.ensure(account)).isFalse();

		assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE email_normalized = ?", Integer.class, email))
			.isEqualTo(1);
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM operator_audit_logs l JOIN users u ON u.id = l.target_id
			WHERE u.email_normalized = ? AND l.action_type = ?
			""", Integer.class, email, OperatorBootstrap.ACTION)).isEqualTo(1);
	}

	@Test
	void 같은_이메일의_일반_사용자는_운영자로_바꾸지_않는다() {
		String email = "user-" + UUID.randomUUID() + "@sai42.co.kr";
		users.save(User.signUp(email, "홍길동", passwordEncoder.encode(PASSWORD), Instant.now()));

		assertThat(bootstrap(account(email)).ensure(account(email))).isFalse();

		assertThat(jdbc.queryForObject("SELECT service_role FROM users WHERE email_normalized = ?", String.class,
			email)).isEqualTo("USER");
	}

	@Test
	void 비밀번호가_BCrypt_해시가_아니거나_이메일_이름이_잘못되면_시작하지_않는다() {
		OperatorBootstrap bootstrap = bootstrap();

		assertThatThrownBy(() -> bootstrap.ensure(new Account("sample-b08d621c@example.invalid", "운영자", PASSWORD)))
			.isInstanceOf(IllegalStateException.class).hasMessageContaining("BCrypt");
		assertThatThrownBy(() -> bootstrap.ensure(new Account("not-email", "운영자",
			passwordEncoder.encode(PASSWORD)))).isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> bootstrap.ensure(new Account("sample-b08d621c@example.invalid", " ",
			passwordEncoder.encode(PASSWORD)))).isInstanceOf(IllegalStateException.class);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE email_normalized = 'sample-b08d621c@example.invalid'",
			Integer.class)).isZero();
	}

	@Test
	void 설정이_비어_있으면_아무것도_하지_않는다() throws Exception {
		long before = jdbc.queryForObject("SELECT count(*) FROM users", Long.class);

		bootstrap().run(null);

		assertThat(jdbc.queryForObject("SELECT count(*) FROM users", Long.class)).isEqualTo(before);
	}

	private Account account(String email) {
		return new Account(email, "사이42 운영자", passwordEncoder.encode(PASSWORD));
	}

	private OperatorBootstrap bootstrap(Account... accounts) {
		return new OperatorBootstrap(new OperatorBootstrapProperties(List.of(accounts)), users, auditLogs,
			transactionTemplate, clock);
	}
}
