package a509.sai42.auth.signup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import com.jayway.jsonpath.JsonPath;

import a509.sai42.auth.EmailAddresses;
import a509.sai42.auth.session.LoginSessionStore;
import a509.sai42.auth.session.RefreshCookies;
import a509.sai42.auth.verification.EmailVerificationService;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.auth.verification.EmailVerificationService.IssuedCode;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.idempotency.RequestHasher;
import a509.sai42.company.abandonment.CompanyAbandonmentCleanup;
import a509.sai42.integration.fsc.FscCorpOutlineClient;
import a509.sai42.integration.fsc.FscCorpOutlineClient.FscCorpOutline;
import a509.sai42.integration.nts.NtsBusinessStatusClient;
import a509.sai42.integration.nts.NtsBusinessStatusClient.NtsBusinessStatus;
import a509.sai42.integration.procurement.vendor.G2bVendorClient;
import a509.sai42.integration.procurement.vendor.G2bVendorClient.G2bVendor;
import a509.sai42.integration.support.ExternalLookupException;
import a509.sai42.support.IntegrationTest;

/**
 * 회원가입(API 명세 6.2, 4.1 가입 시 연결 결과). 외부 조회 클라이언트만 대역으로 바꾸고 DB·멱등·이메일 인증은 실제로 돈다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class SignupIntegrationTest {

	private static final String PATH = "/api/v1/auth/signup";
	private static final String PASSWORD = "Sai42pass!";
	private static final NtsBusinessStatus ACTIVE = new NtsBusinessStatus("01", "계속사업자", "일반과세자");

	@Autowired
	MockMvc mockMvc;

	@Autowired
	EmailVerificationService emailVerification;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	PasswordEncoder passwordEncoder;

	@MockitoBean
	NtsBusinessStatusClient nts;

	@MockitoBean
	FscCorpOutlineClient fsc;

	@MockitoBean
	G2bVendorClient g2b;

	@MockitoSpyBean
	LoginSessionStore sessions;

	@Autowired
	CompanyAbandonmentCleanup abandonmentCleanup;

	@Autowired
	TransactionTemplate transactions;

	private String brn;
	private String domain;

	@BeforeEach
	void setUp() {
		reset(nts, fsc, g2b);
		brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		domain = "co" + UUID.randomUUID().toString().substring(0, 8) + ".co.kr";
		when(nts.lookup(anyString())).thenReturn(ACTIVE);
		when(fsc.lookup(anyString())).thenReturn(Optional.empty());
		when(g2b.lookup(anyString())).thenReturn(Optional.empty());
	}

	// 관리자 없는 새 기업

	@Test
	void 약관_동의가_없는_가입의_멱등_해시는_동의_칸이_생기기_전과_같다() throws Exception {
		Signup signup = verifiedSignup("hash@" + domain);
		signup.perform().andExpect(status().isCreated());

		// 동의 칸이 없던 때의 해시 입력(배포 전에 저장된 키를 같은 요청으로 다시 보내도 409가 아니어야 한다)
		String before = RequestHasher.builder()
			.add("email", EmailAddresses.normalize("hash@" + domain))
			.add("name", "홍길동")
			.add("businessRegistrationNo", brn)
			.add("companyName", "테스트")
			.add("interestIndustries", List.of("TEST_AI", "TEST_DATA"))
			.build();
		assertThat(jdbc.queryForObject("SELECT request_hash FROM idempotency_keys WHERE caller_id = ?", String.class,
			signup.challengeId())).isEqualTo(before);
	}

	@Test
	void 새_기업에서_홈페이지가_일치하면_최초_관리자로_가입한다() throws Exception {
		homepage("www." + domain);
		Signup signup = verifiedSignup("ceo@" + domain);

		signup.perform()
			.andExpect(status().isCreated())
			.andExpect(jsonPath("$.data.companyCreated").value(true))
			.andExpect(jsonPath("$.data.membership.serviceRole").value("USER"))
			.andExpect(jsonPath("$.data.membership.companyRole").value("ADMIN"))
			.andExpect(jsonPath("$.data.membership.connectionStatus").value("CONNECTED"))
			.andExpect(jsonPath("$.data.membership.displayStatus").value("연결 완료"))
			.andExpect(jsonPath("$.data.membership.domainVerified").value(true))
			.andExpect(jsonPath("$.data.autoVerification.result").value("PASSED"))
			.andExpect(jsonPath("$.data.autoVerification.reason").value("MATCHED"))
			.andExpect(jsonPath("$.data.affiliationVerificationId").isString())
			.andExpect(jsonPath("$.data.joinRequestId").doesNotExist())
			.andExpect(jsonPath("$.data.nextAction").value("START_SERVICE"))
			.andExpect(jsonPath("$.data.profileSync.syncId").isString())
			.andExpect(jsonPath("$.data.profileSync.jobStatus").value("QUEUED"))
			.andExpect(jsonPath("$.data.accessToken").isString())
			.andExpect(jsonPath("$.data.accessTokenExpiresAt").isString())
			.andExpect(jsonPath("$.warnings").isEmpty())
			.andExpect(header().string(HttpHeaders.SET_COOKIE, containsString(RefreshCookies.NAME + "=v1.")));

		Map<String, Object> user = jdbc.queryForMap("SELECT * FROM users WHERE email_normalized = ?",
			"ceo@" + domain);
		assertThat(passwordEncoder.matches(PASSWORD, (String)user.get("password_hash"))).isTrue();
		assertThat(user.get("email_verified_at")).isNotNull();
		Map<String, Object> company = companyRow();
		assertThat(company.get("company_status")).isEqualTo("ACTIVE");
		assertThat(company.get("company_name_cache")).isEqualTo("(주)테스트");
		assertThat(interestCodes()).containsExactlyInAnyOrder("TEST_AI", "TEST_DATA");
		assertThat(interestSelectors()).containsExactly(user.get("id"));
		// 수집기가 있는 출처만 작업이 생긴다(작업자는 테스트에서 돌지 않음)
		assertThat(initialBuildJobs()).containsExactlyInAnyOrder("NTS/BUSINESS_STATUS", "FSC/CORP_OUTLINE", "G2B/VENDOR",
			"G2B/SANCTION", "G2B/AWARD", "NPS/WORKPLACE");
		Map<String, Object> request = affiliationRow(user.get("id"));
		assertThat(request).containsEntry("status", "APPROVED").containsEntry("method", "AUTO")
			.containsEntry("homepage_source", "FSC").containsEntry("homepage_domain", domain)
			.containsEntry("domain_matched", true).containsEntry("verification_policy_version", "etld1-v1");
		assertThat(consumedAt(signup.challengeId())).isNotNull();
	}

	@Test
	void 새_기업에서_자동_확인에_실패해도_가입은_완료되고_관리자_후보가_된다() throws Exception {
		Signup signup = verifiedSignup("ceo@" + domain);

		signup.perform()
			.andExpect(status().isCreated())
			.andExpect(jsonPath("$.data.membership.companyRole").value("ADMIN_CANDIDATE"))
			.andExpect(jsonPath("$.data.membership.connectionStatus").value("AFFILIATION_REQUIRED"))
			.andExpect(jsonPath("$.data.membership.domainVerified").value(false))
			.andExpect(jsonPath("$.data.autoVerification.result").value("FAILED"))
			.andExpect(jsonPath("$.data.autoVerification.reason").value("HOMEPAGE_NOT_FOUND"))
			.andExpect(jsonPath("$.data.nextAction").value("SUBMIT_AFFILIATION_DOCUMENTS"));

		// 관심 분야는 자동 확인 결과와 관계없이 새 기업에 저장한다(A안)
		assertThat(interestCodes()).containsExactlyInAnyOrder("TEST_AI", "TEST_DATA");
		Object userId = userId("ceo@" + domain);
		assertThat(affiliationRow(userId)).containsEntry("status", "DOCUMENTS_REQUIRED")
			.containsEntry("auto_result_reason", "HOMEPAGE_NOT_FOUND");
	}

	@Test
	void 무료_메일은_홈페이지를_비교하지_않고_관리자_후보가_된다() throws Exception {
		homepage("www.naver.com");
		verifiedSignup("ceo" + UUID.randomUUID().toString().substring(0, 8) + "@naver.com").perform()
			.andExpect(status().isCreated())
			.andExpect(jsonPath("$.data.membership.companyRole").value("ADMIN_CANDIDATE"))
			.andExpect(jsonPath("$.data.autoVerification.reason").value("FREE_EMAIL"));
	}

	@Test
	void 무료_메일이어도_기업명이_금융위_상호와_다르면_422다() throws Exception {
		homepage(null);
		String email = "ceo" + UUID.randomUUID().toString().substring(0, 8) + "@naver.com";

		verifiedSignup(email).companyName("전혀다른회사").perform()
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("COMPANY_NAME_MISMATCH"));
		assertThat(userCount(email)).isZero();
	}

	@Test
	void 새_기업은_관심_분야가_없으면_외부_조회_전에_422다() throws Exception {
		verifiedSignup("ceo@" + domain).interests(List.of()).perform()
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("INTEREST_INDUSTRIES_REQUIRED"));
		verifiedSignup("cto@" + domain).interests(List.of("TEST_AI", "TEST_INACTIVE")).perform()
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
		// 산업 분야만 고르면 추천 필터에 걸리는 공고가 없어 기술 분야를 1개 이상 요구한다
		verifiedSignup("cfo@" + domain).interests(List.of("TEST_INDUSTRY")).perform()
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.fieldErrors[0].field").value("interestIndustries"));

		verify(nts, never()).lookup(anyString());
		assertThat(jdbc.queryForObject("SELECT count(*) FROM companies WHERE business_registration_no = ?",
			Integer.class, brn)).isZero();
	}

	// 관리자 있는 기업

	@Test
	void 관리자가_있는_기업은_홈페이지를_조회하지_않고_가입_승인_대기가_된다() throws Exception {
		homepage(domain);
		verifiedSignup("ceo@" + domain).perform().andExpect(status().isCreated());
		reset(fsc, g2b);

		verifiedSignup("dev@mail." + domain).interests(null).perform()
			.andExpect(status().isCreated())
			.andExpect(jsonPath("$.data.companyCreated").value(false))
			.andExpect(jsonPath("$.data.membership.companyRole").value("NONE"))
			.andExpect(jsonPath("$.data.membership.connectionStatus").value("JOIN_APPROVAL_PENDING"))
			.andExpect(jsonPath("$.data.membership.domainVerified").value(true))
			.andExpect(jsonPath("$.data.autoVerification").doesNotExist())
			.andExpect(jsonPath("$.data.joinRequestId").isString())
			.andExpect(jsonPath("$.data.profileSync").doesNotExist())
			.andExpect(jsonPath("$.data.nextAction").value("WAIT_FOR_JOIN_APPROVAL"));
		verifiedSignup("sample-18ae18f2@example.invalid".replace("other", "o" + UUID.randomUUID().toString().substring(0, 6)))
			.interests(null).perform()
			.andExpect(jsonPath("$.data.membership.domainVerified").value(false));

		verify(fsc, never()).lookup(anyString());
		verify(g2b, never()).lookup(anyString());
		verify(nts, times(3)).lookup(brn);
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM company_join_requests r JOIN companies c ON c.id = r.company_id
			WHERE c.business_registration_no = ? AND r.request_status = 'PENDING' AND r.source = 'DIRECT'
			""", Integer.class, brn)).isEqualTo(2);
	}

	@Test
	void 관리자_후보만_있는_기업에서_자동_확인을_통과하면_관리자가_되고_후보는_가입_승인_대기로_바뀐다() throws Exception {
		verifiedSignup("first@" + domain).perform()
			.andExpect(jsonPath("$.data.membership.companyRole").value("ADMIN_CANDIDATE"));
		Object candidateId = userId("first@" + domain);

		homepage(domain);
		verifiedSignup("ceo@" + domain).interests(null).perform()
			.andExpect(status().isCreated())
			.andExpect(jsonPath("$.data.companyCreated").value(false))
			.andExpect(jsonPath("$.data.membership.companyRole").value("ADMIN"));

		assertThat(jdbc.queryForMap("SELECT company_role, connection_status FROM company_members WHERE user_id = ?",
			candidateId)).containsEntry("company_role", "NONE").containsEntry("connection_status",
			"JOIN_APPROVAL_PENDING");
		assertThat(jdbc.queryForObject("SELECT source FROM company_join_requests WHERE requester_user_id = ?",
			String.class, candidateId)).isEqualTo("ADMIN_CANDIDATE_CONVERTED");
		assertThat(affiliationRow(candidateId)).containsEntry("status", "SUPERSEDED")
			.containsEntry("close_reason", "FIRST_ADMIN_CONFIRMED");
	}

	@Test
	void 같은_새_기업에_동시에_두_명이_자동_확인을_통과하면_한_명만_관리자다() throws Exception {
		homepage(domain);
		Signup first = verifiedSignup("a@" + domain);
		Signup second = verifiedSignup("b@" + domain);

		CompletableFuture<Integer> a = CompletableFuture.supplyAsync(() -> first.performStatus());
		CompletableFuture<Integer> b = CompletableFuture.supplyAsync(() -> second.performStatus());
		assertThat(List.of(a.join(), b.join())).containsOnly(201);

		List<String> roles = jdbc.queryForList("""
			SELECT m.company_role FROM company_members m JOIN companies c ON c.id = m.company_id
			WHERE c.business_registration_no = ?
			""", String.class, brn);
		assertThat(roles).containsExactlyInAnyOrder("ADMIN", "NONE");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM companies WHERE business_registration_no = ?",
			Integer.class, brn)).isEqualTo(1);
		assertThat(interestCodes()).hasSize(2);
	}

	// 가입 거절

	@Test
	void 계속사업자가_아니거나_국세청_조회가_실패하면_계정을_만들지_않는다() throws Exception {
		when(nts.lookup(brn)).thenReturn(new NtsBusinessStatus("03", "폐업자", null));
		verifiedSignup("ceo@" + domain).perform()
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("BUSINESS_NOT_ACTIVE"));

		when(nts.lookup(brn)).thenThrow(new ExternalLookupException("NTS", "TRANSPORT_ERROR"));
		verifiedSignup("cto@" + domain).perform()
			.andExpect(status().isBadGateway())
			.andExpect(jsonPath("$.error.code").value("BUSINESS_STATUS_LOOKUP_FAILED"));

		assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE email_domain = ?", Integer.class, domain))
			.isZero();
	}

	@Test
	void 비밀번호_정책을_어기면_422다() throws Exception {
		verifiedSignup("ceo@" + domain).password("abcdefgh").perform()
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("PASSWORD_POLICY_VIOLATION"));
	}

	@Test
	void 이메일_인증_증명이_없거나_다르면_422다() throws Exception {
		Signup signup = verifiedSignup("ceo@" + domain);
		signup.proof("wrong-proof-value").perform()
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("EMAIL_VERIFICATION_REQUIRED"));
		verify(nts, never()).lookup(anyString());
	}

	@Test
	void 증명은_한_번만_쓸_수_있다() throws Exception {
		Signup signup = verifiedSignup("ceo@" + domain);
		signup.perform().andExpect(status().isCreated());

		signup.key(UUID.randomUUID().toString()).perform()
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("EMAIL_VERIFICATION_REQUIRED"));
	}

	// 멱등·경고

	@Test
	void 세션_생성만_실패하면_가입은_201이고_토큰_없이_AUTO_LOGIN_FAILED_경고다() throws Exception {
		doThrow(new BusinessException(CommonErrorCode.TEMPORARILY_UNAVAILABLE)).when(sessions).create(any());
		try {
			verifiedSignup("ceo@" + domain).perform()
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.data.userId").isString())
				.andExpect(jsonPath("$.data.accessToken").doesNotExist())
				.andExpect(jsonPath("$.warnings[0].code").value("AUTO_LOGIN_FAILED"))
				.andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
		} finally {
			reset(sessions);
		}
		assertThat(userId("ceo@" + domain)).isNotNull();
	}

	@Test
	void 같은_멱등_키로_다시_요청하면_계정을_다시_만들지_않고_같은_결과를_준다() throws Exception {
		homepage(domain);
		Signup signup = verifiedSignup("ceo@" + domain);
		String first = signup.perform().andExpect(status().isCreated()).andReturn().getResponse()
			.getContentAsString();
		String again = signup.perform().andExpect(status().isCreated()).andReturn().getResponse()
			.getContentAsString();

		assertThat((String)JsonPath.read(again, "$.data.userId")).isEqualTo(JsonPath.read(first, "$.data.userId"));
		assertThat((Boolean)JsonPath.read(again, "$.data.companyCreated")).isTrue();
		assertThat((String)JsonPath.read(again, "$.data.membership.companyRole")).isEqualTo("ADMIN");
		assertThat((String)JsonPath.read(again, "$.data.autoVerification.reason")).isEqualTo("MATCHED");
		// 최초 수집도 다시 만들지 않고 같은 것을 돌려준다
		assertThat((String)JsonPath.read(again, "$.data.profileSync.syncId"))
			.isEqualTo(JsonPath.read(first, "$.data.profileSync.syncId"));
		assertThat(initialBuildJobs()).hasSize(6);
		// 재요청에도 세션을 새로 만들어 자동 로그인한다
		assertThat((String)JsonPath.read(again, "$.data.accessToken")).isNotBlank();
		verify(nts, times(1)).lookup(brn);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE email_normalized = ?", Integer.class,
			"ceo@" + domain)).isEqualTo(1);

		signup.name("다른이름").perform()
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("IDEMPOTENCY_KEY_REUSED"));
	}

	@Test
	void 새_기업에서_입력_기업명이_금융위_상호와_다르면_422이고_계정을_만들지_않는다() throws Exception {
		// 금융위 홈페이지가 달라 원래는 나라장터까지 조회하는 경우
		homepage("www.other-company.co.kr");
		verifiedSignup("ceo@" + domain).companyName("전혀다른회사").perform()
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("COMPANY_NAME_MISMATCH"))
			// 올바른 상호는 알려주지 않는다
			.andExpect(jsonPath("$.error.message", not(containsString("테스트"))));

		assertThat(userCount("ceo@" + domain)).isZero();
		assertThat(jdbc.queryForObject("SELECT count(*) FROM companies WHERE business_registration_no = ?",
			Integer.class, brn)).isZero();
		// 금융위 상호로 막히면 나라장터를 부르지 않는다
		verify(g2b, never()).lookup(anyString());
	}

	@Test
	void 나라장터에만_있는_새_기업은_나라장터_상호와_다르면_422다() throws Exception {
		when(g2b.lookup(brn)).thenReturn(Optional.of(new G2bVendor("다른상호", null)));

		verifiedSignup("ceo@" + domain).perform()
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("COMPANY_NAME_MISMATCH"));
		assertThat(userCount("ceo@" + domain)).isZero();
	}

	@Test
	void 기존_기업은_저장된_기업명과_다르면_외부_조회_전에_422다() throws Exception {
		verifiedSignup("first@" + domain).perform().andExpect(status().isCreated());
		clearInvocations(nts, fsc, g2b);

		verifiedSignup("second@" + domain).interests(null).companyName("다른회사").perform()
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("COMPANY_NAME_MISMATCH"));
		verify(nts, never()).lookup(anyString());
		verify(fsc, never()).lookup(anyString());
		assertThat(userCount("second@" + domain)).isZero();
	}

	// 정리가 끝난 기업(마지막 회원이 떠나고 보관 기간이 지남)은 처음 가입하는 기업과 같다

	@Test
	void 정리가_끝난_기업에_다시_가입하면_새_기업처럼_시작한다() throws Exception {
		UUID companyId = abandonedCompany(31);
		cleanUp(companyId);
		Signup signup = verifiedSignup("new@" + domain);

		String first = signup.perform()
			.andExpect(status().isCreated())
			.andExpect(jsonPath("$.data.companyCreated").value(true))
			.andExpect(jsonPath("$.data.membership.companyRole").value("ADMIN"))
			.andExpect(jsonPath("$.data.profileSync.syncId").isString())
			.andReturn().getResponse().getContentAsString();

		Map<String, Object> company = companyRow();
		assertThat(company.get("company_name_cache")).isEqualTo("(주)테스트");
		assertThat(((Timestamp)company.get("verified_at")).toInstant())
			.isAfter(Instant.now().minusSeconds(60));
		assertThat(interestCodes()).containsExactlyInAnyOrder("TEST_AI", "TEST_DATA");
		assertThat(interestSelectors()).containsExactly(userId("new@" + domain));
		// 관리자 연결 때 시작한 최초 수집을 응답에 쓰고 한 번 더 만들지 않는다
		assertThat(initialBuildJobsAfterReset()).hasSize(6);
		String again = signup.perform().andExpect(status().isCreated()).andReturn().getResponse()
			.getContentAsString();
		assertThat((Boolean)JsonPath.read(again, "$.data.companyCreated")).isTrue();
		assertThat((String)JsonPath.read(again, "$.data.profileSync.syncId"))
			.isEqualTo(JsonPath.read(first, "$.data.profileSync.syncId"));
	}

	@Test
	void 보관_기간이_지났는데_정리_전이면_가입_전에_정리하고_관리자_후보도_새_기업처럼_시작한다() throws Exception {
		UUID companyId = abandonedCompany(31);
		reset(fsc);
		when(fsc.lookup(anyString())).thenReturn(Optional.empty());

		// 옛 기업명(옛이름)이 아니라 입력 기업명으로 가입한다
		verifiedSignup("new@" + domain).perform()
			.andExpect(status().isCreated())
			.andExpect(jsonPath("$.data.companyCreated").value(true))
			.andExpect(jsonPath("$.data.membership.companyRole").value("ADMIN_CANDIDATE"))
			.andExpect(jsonPath("$.data.profileSync.syncId").isString());

		assertThat(jdbc.queryForObject("SELECT cleanup_status FROM company_abandonment_cleanups WHERE company_id = ?",
			String.class, companyId)).isEqualTo("DONE");
		assertThat(companyRow().get("company_name_cache")).isEqualTo("테스트");
		// 정리 뒤에 저장해 지워지지 않는다
		assertThat(interestCodes()).containsExactlyInAnyOrder("TEST_AI", "TEST_DATA");
		assertThat(interestSelectors()).containsExactly(userId("new@" + domain));
		assertThat(initialBuildJobsAfterReset()).hasSize(6);
	}

	@Test
	void 정리가_끝난_기업도_관심_분야가_없으면_외부_조회_전에_422다() throws Exception {
		cleanUp(abandonedCompany(31));
		clearInvocations(nts, fsc, g2b);

		verifiedSignup("new@" + domain).interests(null).perform()
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("INTEREST_INDUSTRIES_REQUIRED"));
		verify(nts, never()).lookup(anyString());
		assertThat(userCount("new@" + domain)).isZero();
	}

	@Test
	void 보관_기간_안에_다시_가입하면_지금처럼_기존_기업으로_이어받는다() throws Exception {
		UUID companyId = abandonedCompany(10);
		Signup signup = verifiedSignup("new@" + domain).interests(null).companyName("옛이름");

		signup.perform()
			.andExpect(status().isCreated())
			.andExpect(jsonPath("$.data.companyCreated").value(false))
			.andExpect(jsonPath("$.data.membership.companyRole").value("ADMIN"))
			.andExpect(jsonPath("$.data.profileSync").doesNotExist());

		assertThat(jdbc.queryForObject("SELECT cleanup_status FROM company_abandonment_cleanups WHERE company_id = ?",
			String.class, companyId)).isEqualTo("CANCELLED");
		assertThat(companyRow().get("company_name_cache")).isEqualTo("옛이름");
		// 예전 회원이 고른 관심 분야를 그대로 쓴다
		assertThat(interestSelectors()).containsExactly(userId("old@" + domain));
		signup.perform().andExpect(jsonPath("$.data.companyCreated").value(false));
	}

	@Test
	void 멱등_키가_없으면_400이다() throws Exception {
		verifiedSignup("ceo@" + domain).key(null).perform()
			.andExpect(status().isBadRequest());
	}

	// helpers

	private void homepage(String url) {
		when(fsc.lookup(brn)).thenReturn(Optional.of(new FscCorpOutline("(주)테스트", url, null)));
	}

	private Signup verifiedSignup(String email) {
		IssuedCode issued = emailVerification.issue(email);
		String proof = emailVerification.confirm(issued.challengeId(), email, issued.devCode())
			.emailVerificationProof();
		return new Signup(email, issued.challengeId(), proof);
	}

	/**
	 * 예전 관리자가 가입했다가 days일 전에 떠난 기업(정리 대기). 기업명 캐시는 옛이름이다.
	 */
	private UUID abandonedCompany(int days) throws Exception {
		homepage("www." + domain);
		verifiedSignup("old@" + domain).perform().andExpect(status().isCreated());
		UUID companyId = (UUID)companyRow().get("id");
		jdbc.update("UPDATE companies SET company_name_cache = '옛이름' WHERE id = ?", companyId);
		jdbc.update("""
			UPDATE company_members
			SET created_at = now() - make_interval(days => ? + 1), ended_at = now() - make_interval(days => ?),
			    end_reason = 'USER_WITHDRAWN'
			WHERE company_id = ?
			""", days, days, companyId);
		jdbc.update("""
			INSERT INTO company_abandonment_cleanups (id, company_id, last_left_at, cleanup_status)
			VALUES (?, ?, now() - make_interval(days => ?), 'PENDING')
			""", IdGenerator.newId(), companyId, days);
		return companyId;
	}

	// 정리 작업이 한 것처럼 정리를 끝낸다
	private void cleanUp(UUID companyId) {
		transactions.executeWithoutResult(tx -> abandonmentCleanup.cleanUp(companyId, Instant.now()));
	}

	// 공공 자료 기준 시각(정리) 뒤에 요청한 최초 수집
	private List<String> initialBuildJobsAfterReset() {
		return jdbc.queryForList("""
			SELECT j.source_system || '/' || j.domain_code FROM external_api_sync_jobs j
			JOIN company_source_connections s ON s.id = j.company_source_connection_id
			JOIN companies c ON c.id = s.company_id
			WHERE c.business_registration_no = ? AND j.scope_json ->> 'mode' = 'INITIAL_BUILD'
			  AND j.requested_at >= c.public_data_reset_at
			""", String.class, brn);
	}

	private Map<String, Object> companyRow() {
		return jdbc.queryForMap("SELECT * FROM companies WHERE business_registration_no = ?", brn);
	}

	private List<String> initialBuildJobs() {
		return jdbc.queryForList("""
			SELECT j.source_system || '/' || j.domain_code FROM external_api_sync_jobs j
			JOIN company_source_connections s ON s.id = j.company_source_connection_id
			JOIN companies c ON c.id = s.company_id
			WHERE c.business_registration_no = ? AND j.scope_json ->> 'mode' = 'INITIAL_BUILD'
			""", String.class, brn);
	}

	private List<String> interestCodes() {
		return jdbc.queryForList("""
			SELECT f.field_code FROM company_interest_fields i
			JOIN business_fields f ON f.id = i.business_field_id
			JOIN companies c ON c.id = i.company_id
			WHERE c.business_registration_no = ?
			""", String.class, brn);
	}

	// 가입할 때 고른 관심 분야는 가입자가 변경자다
	private List<Object> interestSelectors() {
		return jdbc.queryForList("""
			SELECT DISTINCT i.selected_by_user_id FROM company_interest_fields i
			JOIN companies c ON c.id = i.company_id
			WHERE c.business_registration_no = ?
			""", Object.class, brn);
	}

	private int userCount(String email) {
		return jdbc.queryForObject("SELECT count(*) FROM users WHERE email_normalized = ?", Integer.class, email);
	}

	private Object userId(String email) {
		return jdbc.queryForObject("SELECT id FROM users WHERE email_normalized = ?", Object.class, email);
	}

	private Map<String, Object> affiliationRow(Object userId) {
		return jdbc.queryForMap("SELECT * FROM company_affiliation_requests WHERE requester_user_id = ?", userId);
	}

	private Object consumedAt(UUID challengeId) {
		return jdbc.queryForObject("SELECT consumed_at FROM email_verification_challenges WHERE id = ?", Object.class,
			challengeId);
	}

	/**
	 * 가입 요청 본문. 기본값은 정책을 지킨 비밀번호, 새 기업용 관심 분야 2개, 새 멱등 키.
	 */
	private final class Signup {

		private final String email;
		private final UUID challengeId;
		private String proof;
		private String password = PASSWORD;
		private String name = "홍길동";
		private String companyName = "테스트";
		private List<String> interests = List.of("TEST_AI", "TEST_DATA");
		private String key = UUID.randomUUID().toString();

		Signup(String email, UUID challengeId, String proof) {
			this.email = email;
			this.challengeId = challengeId;
			this.proof = proof;
		}

		UUID challengeId() {
			return challengeId;
		}

		Signup interests(List<String> interests) {
			this.interests = interests;
			return this;
		}

		Signup password(String password) {
			this.password = password;
			return this;
		}

		Signup proof(String proof) {
			this.proof = proof;
			return this;
		}

		Signup name(String name) {
			this.name = name;
			return this;
		}

		Signup companyName(String companyName) {
			this.companyName = companyName;
			return this;
		}

		Signup key(String key) {
			this.key = key;
			return this;
		}

		ResultActions perform() throws Exception {
			var request = post(PATH).contentType(MediaType.APPLICATION_JSON).content(body());
			if (key != null) {
				request.header("Idempotency-Key", key);
			}
			return mockMvc.perform(request);
		}

		int performStatus() {
			try {
				return perform().andReturn().getResponse().getStatus();
			} catch (Exception e) {
				throw new IllegalStateException(e);
			}
		}

		private String body() {
			StringBuilder json = new StringBuilder("{")
				.append("\"email\":\"").append(email).append("\",")
				.append("\"password\":\"").append(password).append("\",")
				.append("\"name\":\"").append(name).append("\",")
				.append("\"challengeId\":\"").append(challengeId).append("\",")
				.append("\"emailVerificationProof\":\"").append(proof).append("\",")
				.append("\"businessRegistrationNumber\":\"").append(brn.substring(0, 3)).append('-')
				.append(brn, 3, 5).append('-').append(brn.substring(5)).append("\",")
				.append("\"companyName\":\"").append(companyName).append('"');
			if (interests != null) {
				List<String> quoted = new ArrayList<>();
				interests.forEach(code -> quoted.add("\"" + code + "\""));
				json.append(",\"interestIndustries\":[").append(String.join(",", quoted)).append(']');
			}
			return json.append('}').toString();
		}
	}
}
