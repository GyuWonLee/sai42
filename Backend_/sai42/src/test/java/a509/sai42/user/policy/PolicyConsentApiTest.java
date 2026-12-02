package a509.sai42.user.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.jayway.jsonpath.JsonPath;

import a509.sai42.auth.verification.EmailVerificationService;
import a509.sai42.auth.verification.EmailVerificationService.IssuedCode;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.integration.fsc.FscCorpOutlineClient;
import a509.sai42.integration.nts.NtsBusinessStatusClient;
import a509.sai42.integration.nts.NtsBusinessStatusClient.NtsBusinessStatus;
import a509.sai42.integration.procurement.vendor.G2bVendorClient;
import a509.sai42.support.IntegrationTest;

/**
 * 약관 조회(6.23)와 가입 동의(6.2). 동의 필수 스위치를 켠 상태다(다른 테스트는 기본값 꺼짐).
 * 약관 버전은 고치거나 지울 수 없으므로 테스트마다 시작 시각이 가장 늦은 새 버전을 넣어 "지금 적용 중"으로 만든다.
 */
@IntegrationTest
@AutoConfigureMockMvc
@TestPropertySource(properties = "sai42.policy.consent-required=true")
class PolicyConsentApiTest {

	private static final String SIGNUP = "/api/v1/auth/signup";
	private static final String POLICIES = PolicyDocumentController.PATH;
	private static final List<String> REQUIRED = List.of("TERMS", "PRIVACY", "COMPANY_DATA_AI");

	@Autowired
	MockMvc mockMvc;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	EmailVerificationService emailVerification;

	@MockitoBean
	NtsBusinessStatusClient nts;

	@MockitoBean
	FscCorpOutlineClient fsc;

	@MockitoBean
	G2bVendorClient g2b;

	// 종류 → 이번 테스트의 지금 적용 중 버전
	private Map<String, UUID> current;

	@BeforeEach
	void setUp() {
		when(nts.lookup(anyString())).thenReturn(new NtsBusinessStatus("01", "계속사업자", "일반과세자"));
		when(fsc.lookup(anyString())).thenReturn(Optional.empty());
		when(g2b.lookup(anyString())).thenReturn(Optional.empty());
		current = REQUIRED.stream().collect(Collectors.toMap(type -> type, type -> insertPolicy(type, true, "0 seconds")));
	}

	@Test
	void 종류마다_지금_적용_중인_버전만_로그인_없이_보이고_본문은_은퇴한_버전도_볼_수_있다() throws Exception {
		UUID future = insertPolicy("TERMS", true, "-1 day");
		UUID retired = insertPolicy("TERMS", true, "0 seconds");
		retire(retired);

		String body = mockMvc.perform(get(POLICIES)).andExpect(status().isOk())
			.andReturn().getResponse().getContentAsString();
		List<String> ids = JsonPath.read(body, "$.data[*].policyDocumentVersionId");
		assertThat(ids).contains(current.get("TERMS").toString(), current.get("PRIVACY").toString(),
			current.get("COMPANY_DATA_AI").toString()).doesNotContain(future.toString(), retired.toString());
		String terms = "$.data[?(@.policyType == 'TERMS')]";
		assertThat(JsonPath.<List<Boolean>>read(body, terms + ".required")).containsExactly(true);
		assertThat(JsonPath.<List<String>>read(body, terms + ".contentHash").getFirst()).hasSize(64);

		mockMvc.perform(get(POLICIES + "/{id}", retired)).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.policyDocumentVersionId").value(retired.toString()))
			.andExpect(jsonPath("$.data.policyType").value("TERMS"))
			.andExpect(jsonPath("$.data.content").value("# TERMS 본문 " + retired));
		mockMvc.perform(get(POLICIES + "/{id}", UUID.randomUUID())).andExpect(status().isNotFound());
	}

	@Test
	void 필수_약관이_빠지면_가입하지_않고_빠진_종류를_알려_준다() throws Exception {
		Signup signup = verifiedSignup(List.of(current.get("TERMS"), current.get("PRIVACY")));

		perform(signup, "key-" + UUID.randomUUID()).andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("POLICY_CONSENT_REQUIRED"))
			.andExpect(jsonPath("$.error.fieldErrors[0].field").value("agreedPolicyDocumentVersionIds"))
			.andExpect(jsonPath("$.error.fieldErrors[0].reason").value("COMPANY_DATA_AI"));
		assertThat(userCount(signup.email())).isZero();
	}

	@Test
	void 지금_적용_중이_아닌_버전에_동의하면_가입하지_않는다() throws Exception {
		UUID retired = insertPolicy("PRIVACY", true, "1 day");
		retire(retired);
		Signup signup = verifiedSignup(List.of(current.get("TERMS"), current.get("PRIVACY"),
			current.get("COMPANY_DATA_AI"), retired));

		perform(signup, "key-" + UUID.randomUUID()).andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("POLICY_VERSION_OUTDATED"));
		assertThat(userCount(signup.email())).isZero();
	}

	@Test
	void 미리_검사한_뒤_외부_조회_중에_새_필수_약관이_시작되면_가입_트랜잭션에서_다시_검사해_가입하지_않는다() throws Exception {
		Signup signup = verifiedSignup(List.of(current.get("TERMS"), current.get("PRIVACY"),
			current.get("COMPANY_DATA_AI")));
		// 미리 검사(통과) → 국세청 조회 중 새 이용약관 시작 → 가입 트랜잭션의 재검사에서 거절
		when(nts.lookup(anyString())).thenAnswer(invocation -> {
			insertPolicy("TERMS", true, "0 seconds");
			return new NtsBusinessStatus("01", "계속사업자", "일반과세자");
		});

		perform(signup, "key-" + UUID.randomUUID()).andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("POLICY_VERSION_OUTDATED"));
		assertThat(userCount(signup.email())).isZero();
	}

	@Test
	void 모두_동의하면_가입과_함께_동의_이력을_남기고_같은_키로_다시_보내도_한_번만_남긴다() throws Exception {
		List<UUID> agreed = List.of(current.get("TERMS"), current.get("PRIVACY"), current.get("COMPANY_DATA_AI"),
			current.get("TERMS"));
		Signup signup = verifiedSignup(agreed);
		String key = "key-" + UUID.randomUUID();

		String body = perform(signup, key).andExpect(status().isCreated())
			.andReturn().getResponse().getContentAsString();
		UUID userId = UUID.fromString(JsonPath.read(body, "$.data.userId"));
		List<Map<String, Object>> events = jdbc.queryForList("""
			SELECT policy_document_version_id, decision, request_id, event_sequence FROM user_consent_events
			WHERE user_id = ? ORDER BY event_sequence
			""", userId);
		assertThat(events).extracting(row -> row.get("event_sequence")).containsExactly(1L, 2L, 3L);
		assertThat(events).extracting(row -> row.get("policy_document_version_id"))
			.containsExactly(current.get("TERMS"), current.get("PRIVACY"), current.get("COMPANY_DATA_AI"));
		assertThat(events).allSatisfy(row -> {
			assertThat(row.get("decision")).isEqualTo("AGREED");
			assertThat((String)row.get("request_id")).isNotBlank();
		});

		perform(signup, key).andExpect(status().isCreated());
		assertThat(jdbc.queryForObject("SELECT count(*) FROM user_consent_events WHERE user_id = ?", Long.class,
			userId)).isEqualTo(3);

		mockMvc.perform(get(PolicyDocumentController.MY_CONSENTS_PATH)
				.header("Authorization", "Bearer " + JsonPath.read(body, "$.data.accessToken")))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.length()").value(3))
			.andExpect(jsonPath("$.data[0].policyType").value("COMPANY_DATA_AI"))
			.andExpect(jsonPath("$.data[0].decision").value("AGREED"))
			.andExpect(jsonPath("$.data[0].title").value("COMPANY_DATA_AI 약관"))
			.andExpect(jsonPath("$.data[0].occurredAt").isString());
		mockMvc.perform(get(PolicyDocumentController.MY_CONSENTS_PATH)).andExpect(status().isUnauthorized());
	}

	// 시작 시각 = DB 지금 - 1분 - startsAgo. 0초면 지금까지 넣은 것 중 가장 늦게 시작한다(지금 적용 중). 1분은 DB·앱 시계 차이를
	// 흡수한다: 차이가 나면 방금 넣은 버전이 아직 시작 전이 되어, 이미 시행 중인 등록 약관(1.0)이 지금 버전으로 보인다
	private UUID insertPolicy(String type, boolean required, String startsAgo) {
		UUID id = IdGenerator.newId();
		String content = "# " + type + " 본문 " + id;
		jdbc.update("""
			INSERT INTO policy_document_versions (id, policy_type, version, title, content, content_hash, is_required,
			                                      effective_at)
			VALUES (?, ?, ?, ?, ?, encode(sha256(convert_to(?, 'UTF8')), 'hex'), ?,
			        clock_timestamp() - interval '1 minute' - CAST(? AS interval))
			""", id, type, "test-" + id, type + " 약관", content, content, required, startsAgo);
		return id;
	}

	// 은퇴 시각 = DB 지금 - 30초. 지금 적용 중 조회는 앱 시계로 retired_at과 비교하므로, 앱 시계가 DB보다 조금 늦어도 방금 은퇴시킨
	// 버전이 아직 유효로 보이지 않게 한다(시작 시각 = DB 지금 - 1분이라 effective_at <= retired_at 제약도 지킨다)
	private void retire(UUID id) {
		jdbc.update("UPDATE policy_document_versions SET retired_at = clock_timestamp() - interval '30 seconds' WHERE id = ?",
			id);
	}

	private long userCount(String email) {
		return jdbc.queryForObject("SELECT count(*) FROM users WHERE email_normalized = ?", Long.class, email);
	}

	private Signup verifiedSignup(List<UUID> agreed) {
		String email = "policy-" + UUID.randomUUID() + "@gmail.com";
		IssuedCode issued = emailVerification.issue(email);
		String proof = emailVerification.confirm(issued.challengeId(), email, issued.devCode()).emailVerificationProof();
		return new Signup(email, issued.challengeId(), proof,
			String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L)), agreed);
	}

	private ResultActions perform(Signup signup, String key) throws Exception {
		String agreed = signup.agreed().stream().map(id -> "\"" + id + "\"").collect(Collectors.joining(","));
		var request = post(SIGNUP).contentType(MediaType.APPLICATION_JSON).content("""
			{"email":"%s","password":"Sai42pass!","name":"홍길동","challengeId":"%s","emailVerificationProof":"%s",
			 "businessRegistrationNumber":"%s","companyName":"(주)테스트","interestIndustries":["TEST_AI"],
			 "agreedPolicyDocumentVersionIds":[%s]}
			""".formatted(signup.email(), signup.challengeId(), signup.proof(), signup.brn(),
				agreed));
		return mockMvc.perform(request.header("Idempotency-Key", key));
	}

	private record Signup(String email, UUID challengeId, String proof, String brn, List<UUID> agreed) {
	}
}
