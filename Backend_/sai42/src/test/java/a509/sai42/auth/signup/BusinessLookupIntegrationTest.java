package a509.sai42.auth.signup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import a509.sai42.auth.verification.EmailVerificationService;
import a509.sai42.auth.verification.EmailVerificationService.IssuedCode;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.ratelimit.RateLimitWindows;
import a509.sai42.integration.fsc.FscCorpOutlineClient;
import a509.sai42.integration.fsc.FscCorpOutlineClient.FscCorpOutline;
import a509.sai42.integration.procurement.vendor.G2bVendorClient.G2bVendor;
import a509.sai42.integration.nts.NtsBusinessStatusClient;
import a509.sai42.integration.nts.NtsBusinessStatusClient.NtsBusinessStatus;
import a509.sai42.integration.procurement.vendor.G2bVendorClient;
import a509.sai42.integration.support.ExternalLookupException;
import a509.sai42.support.IntegrationTest;

/**
 * 가입 전 사업자 확인(API 명세 6.3). 외부 조회 클라이언트만 대역으로 바꾸고 DB·이메일 인증·호출 제한은 실제로 돈다.
 * 기업 데이터는 실제 가입 API로 만든다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class BusinessLookupIntegrationTest {

	private static final String PATH = "/api/v1/auth/business-lookups";
	private static final NtsBusinessStatus ACTIVE = new NtsBusinessStatus("01", "계속사업자", "일반과세자");
	private static final Duration G2B_DELAY = Duration.ofMillis(1_500);

	@Autowired
	MockMvc mockMvc;

	@Autowired
	EmailVerificationService emailVerification;

	@Autowired
	JdbcTemplate jdbc;

	@MockitoBean
	NtsBusinessStatusClient nts;

	@MockitoBean
	FscCorpOutlineClient fsc;

	@MockitoBean
	G2bVendorClient g2b;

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

	@Test
	void 새_기업이면_관심_분야가_필요하고_새_기업_경로다() throws Exception {
		when(fsc.lookup(brn)).thenReturn(Optional.of(new FscCorpOutline("(주) 테스트 기업", null, null)));

		lookup(verified("new@" + domain), brn)
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.businessStatus").value("ACTIVE"))
			.andExpect(jsonPath("$.data.existingCompany").value(false))
			.andExpect(jsonPath("$.data.maskedCompanyName").doesNotExist())
			.andExpect(jsonPath("$.data.adminStatus").value("NO_CONFIRMED_ADMIN"))
			.andExpect(jsonPath("$.data.interestIndustriesRequired").value(true))
			.andExpect(jsonPath("$.data.expectedPath").value("NEW_COMPANY"));
		// 새 기업은 금융위까지 조회하고, 금융위로 확인되지 않으면 나라장터는 백그라운드로 조회한다
		verify(fsc).lookup(brn);
		verify(g2b, timeout(2_000)).lookup(brn);
	}

	@Test
	void 사업자_확인_결과를_가입이_이어_써서_외부_조회를_다시_하지_않는다() throws Exception {
		// 금융위에 홈페이지가 없어 나라장터로 확인되는 기업
		when(fsc.lookup(brn)).thenReturn(Optional.of(new FscCorpOutline("테스트기업", null, null)));
		when(g2b.lookup(brn)).thenReturn(Optional.of(new G2bVendor("테스트기업", "www." + domain)));
		Proof proof = verified("ceo@" + domain);

		lookup(proof, brn).andExpect(status().isOk());
		signUp(proof)
			.andExpect(jsonPath("$.data.membership.companyRole").value("ADMIN"))
			.andExpect(jsonPath("$.data.autoVerification.reason").value("MATCHED"));

		verify(nts, times(1)).lookup(brn);
		verify(fsc, times(1)).lookup(brn);
		verify(g2b, times(1)).lookup(brn);
	}

	@Test
	void 기업명을_고쳐_다시_확인하면_외부_조회를_다시_하지_않는다() throws Exception {
		when(fsc.lookup(brn)).thenReturn(Optional.of(new FscCorpOutline("테스트기업", null, null)));
		Proof proof = verified("ceo@" + domain);

		lookup(proof, brn, "틀린이름")
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("COMPANY_NAME_MISMATCH"));
		lookup(proof, brn, "테스트기업").andExpect(status().isOk());
		signUp(proof).andExpect(jsonPath("$.data.companyCreated").value(true));

		verify(nts, times(1)).lookup(brn);
		verify(fsc, times(1)).lookup(brn);
		verify(g2b, times(1)).lookup(brn);
	}

	@Test
	void 나라장터가_느려도_사업자_확인은_기다리지_않고_가입이_남은_조회만_기다린다() throws Exception {
		when(g2b.lookup(brn)).thenAnswer(invocation -> {
			Thread.sleep(G2B_DELAY.toMillis());
			return Optional.of(new G2bVendor("테스트기업", "www." + domain));
		});
		Proof proof = verified("ceo@" + domain);

		long started = System.nanoTime();
		lookup(proof, brn).andExpect(status().isOk());
		assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(G2B_DELAY);

		signUp(proof).andExpect(jsonPath("$.data.autoVerification.reason").value("MATCHED"));
		verify(g2b, times(1)).lookup(brn);
	}

	@Test
	void 새_기업은_금융위_상호와_다르면_422다() throws Exception {
		when(fsc.lookup(brn)).thenReturn(Optional.of(new FscCorpOutline("다른상호", null, null)));

		lookup(verified("new@" + domain), brn)
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("COMPANY_NAME_MISMATCH"));
	}

	@Test
	void 기존_기업은_저장된_기업명과_다르면_422이고_외부_조회를_하지_않는다() throws Exception {
		signUp(verified("first@" + domain));
		clearInvocations(nts, fsc, g2b);
		Proof proof = verified("second@" + domain);

		lookup(proof, brn, "다른회사")
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("COMPANY_NAME_MISMATCH"));
		verify(nts, never()).lookup(anyString());
		verify(fsc, never()).lookup(anyString());
		// 법인 표기·공백 차이는 같은 이름
		lookup(proof, brn, "(주) 테스트 기업").andExpect(status().isOk());
	}

	@Test
	void 관리자가_있는_기업은_마스킹한_상호와_가입_승인_경로다() throws Exception {
		when(fsc.lookup(brn)).thenReturn(Optional.of(new FscCorpOutline("테스트기업", domain, null)));
		signUp(verified("ceo@" + domain));

		lookup(verified("dev@" + domain), "%s-%s-%s".formatted(brn.substring(0, 3), brn.substring(3, 5),
			brn.substring(5)))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.existingCompany").value(true))
			.andExpect(jsonPath("$.data.maskedCompanyName").value("테***업"))
			.andExpect(jsonPath("$.data.adminStatus").value("CONFIRMED_ADMIN_EXISTS"))
			.andExpect(jsonPath("$.data.interestIndustriesRequired").value(false))
			.andExpect(jsonPath("$.data.expectedPath").value("JOIN_APPROVAL"));
	}

	@Test
	void 보관_기간이_지나_정리된_기업은_새_기업과_같고_옛_이름_대신_공식_상호와_비교한다() throws Exception {
		signUp(verified("old@" + domain));
		abandon(31);
		when(fsc.lookup(brn)).thenReturn(Optional.of(new FscCorpOutline("새상호", null, null)));

		lookup(verified("new@" + domain), brn, "새상호")
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.existingCompany").value(false))
			.andExpect(jsonPath("$.data.maskedCompanyName").doesNotExist())
			.andExpect(jsonPath("$.data.adminStatus").value("NO_CONFIRMED_ADMIN"))
			.andExpect(jsonPath("$.data.interestIndustriesRequired").value(true))
			.andExpect(jsonPath("$.data.expectedPath").value("NEW_COMPANY"));
		lookup(verified("other@" + domain), brn, "테스트기업")
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("COMPANY_NAME_MISMATCH"));
	}

	@Test
	void 보관_기간_안이면_지금처럼_기존_기업이다() throws Exception {
		signUp(verified("old@" + domain));
		abandon(10);

		lookup(verified("new@" + domain), brn)
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.existingCompany").value(true))
			.andExpect(jsonPath("$.data.interestIndustriesRequired").value(false))
			.andExpect(jsonPath("$.data.expectedPath").value("ADMIN_VERIFICATION"));
	}

	@Test
	void 관리자_후보만_있는_기업은_후보_존재를_알리지_않고_관리자_확인_경로다() throws Exception {
		// 홈페이지가 없어 자동 확인 실패 → 관리자 후보
		signUp(verified("first@" + domain));

		lookup(verified("second@" + domain), brn)
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.existingCompany").value(true))
			.andExpect(jsonPath("$.data.adminStatus").value("NO_CONFIRMED_ADMIN"))
			.andExpect(jsonPath("$.data.interestIndustriesRequired").value(false))
			.andExpect(jsonPath("$.data.expectedPath").value("ADMIN_VERIFICATION"));
	}

	@Test
	void 계속사업자가_아니면_상태만_알려주고_기업_정보는_비운다() throws Exception {
		signUp(verified("first@" + domain));
		Proof proof = verified("other@" + domain);
		String[][] cases = {{"02", "SUSPENDED"}, {"03", "CLOSED"}, {null, "UNKNOWN"}};
		for (String[] nsCase : cases) {
			when(nts.lookup(brn)).thenReturn(new NtsBusinessStatus(nsCase[0], null, null));
			lookup(proof, brn)
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.businessStatus").value(nsCase[1]))
				.andExpect(jsonPath("$.data.existingCompany").doesNotExist())
				.andExpect(jsonPath("$.data.maskedCompanyName").doesNotExist())
				.andExpect(jsonPath("$.data.adminStatus").doesNotExist())
				.andExpect(jsonPath("$.data.interestIndustriesRequired").doesNotExist())
				.andExpect(jsonPath("$.data.expectedPath").doesNotExist());
		}
	}

	@Test
	void 국세청_조회가_실패하면_재시도_가능한_502다() throws Exception {
		when(nts.lookup(brn)).thenThrow(new ExternalLookupException("NTS", "timeout"));

		lookup(verified("new@" + domain), brn)
			.andExpect(status().isBadGateway())
			.andExpect(jsonPath("$.error.code").value("BUSINESS_STATUS_LOOKUP_FAILED"));
	}

	@Test
	void 이메일_인증_증명이_없거나_틀리면_국세청을_부르지_않고_422다() throws Exception {
		Proof proof = verified("new@" + domain);

		lookup(new Proof(proof.challengeId(), "wrong-proof", proof.email()), brn)
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("EMAIL_VERIFICATION_REQUIRED"));
		lookup(new Proof(UUID.randomUUID(), proof.proof(), proof.email()), brn)
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("EMAIL_VERIFICATION_REQUIRED"));
		// 인증한 이메일과 다른 이메일
		lookup(new Proof(proof.challengeId(), proof.proof(), "other@" + domain), brn)
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("EMAIL_VERIFICATION_REQUIRED"));
		// 코드 확인 전(증명 미발급) challenge
		String pendingEmail = "pending-" + UUID.randomUUID() + "@" + domain;
		IssuedCode pending = emailVerification.issue(pendingEmail);
		lookup(new Proof(pending.challengeId(), proof.proof(), pendingEmail), brn)
			.andExpect(status().isUnprocessableContent());
		verify(nts, never()).lookup(anyString());
	}

	@Test
	void 증명을_소비하지_않아_같은_증명으로_이어서_가입할_수_있다() throws Exception {
		Proof proof = verified("new@" + domain);
		lookup(proof, brn).andExpect(status().isOk());

		signUp(proof);
		// 가입이 소비한 증명은 더 쓸 수 없다
		lookup(proof, brn).andExpect(status().isUnprocessableContent());
	}

	@Test
	void 같은_challenge로_1분에_10번을_넘게_확인하면_국세청_호출_전에_429다() throws Exception {
		Proof proof = verified("new@" + domain);
		// 고정 1분 윈도: 반복 도중 경계를 넘으면 새 윈도에서 다시 센다
		RateLimitWindows.awaitRoom(Duration.ofMinutes(1), Duration.ofSeconds(20));
		for (int i = 0; i < 10; i++) {
			lookup(proof, brn, "테스트기업", uniqueIp()).andExpect(status().isOk());
		}

		lookup(proof, brn, "테스트기업", uniqueIp())
			.andExpect(status().isTooManyRequests())
			.andExpect(header().exists(HttpHeaders.RETRY_AFTER));
		// 같은 확인은 처음 결과를 다시 쓰므로 국세청은 한 번만 불렀다
		verify(nts, times(1)).lookup(brn);
	}

	@Test
	void 사업자등록번호_형식이_틀리거나_필수값이_없으면_422_VALIDATION_ERROR다() throws Exception {
		Proof proof = verified("new@" + domain);

		lookup(proof, "12345")
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
		mockMvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON)
				.content("{\"businessRegistrationNumber\":\"" + brn + "\"}"))
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
		verify(nts, never()).lookup(anyString());
	}

	// helpers

	private Proof verified(String email) {
		IssuedCode issued = emailVerification.issue(email);
		String proof = emailVerification.confirm(issued.challengeId(), email, issued.devCode())
			.emailVerificationProof();
		return new Proof(issued.challengeId(), proof, email);
	}

	private ResultActions lookup(Proof proof, String businessRegistrationNumber) throws Exception {
		return lookup(proof, businessRegistrationNumber, "테스트기업");
	}

	private ResultActions lookup(Proof proof, String businessRegistrationNumber, String companyName)
		throws Exception {
		return lookup(proof, businessRegistrationNumber, companyName, uniqueIp());
	}

	// 로그인 없이(Authorization 헤더 없음) 호출한다
	private ResultActions lookup(Proof proof, String businessRegistrationNumber, String companyName, String ip)
		throws Exception {
		return mockMvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON)
			.content("""
				{"businessRegistrationNumber":"%s","companyName":"%s","email":"%s",
				 "challengeId":"%s","emailVerificationProof":"%s"}
				""".formatted(businessRegistrationNumber, companyName, proof.email(), proof.challengeId(),
				proof.proof()))
			.with(request -> {
				request.setRemoteAddr(ip);
				return request;
			}));
	}

	private ResultActions signUp(Proof proof) throws Exception {
		return mockMvc.perform(post("/api/v1/auth/signup").contentType(MediaType.APPLICATION_JSON)
				.header("Idempotency-Key", UUID.randomUUID().toString())
				.content("""
					{"email":"%s","password":"Sai42pass!","name":"홍길동","challengeId":"%s",
					 "emailVerificationProof":"%s","businessRegistrationNumber":"%s","companyName":"테스트기업",
					 "interestIndustries":["TEST_AI"]}
					""".formatted(proof.email(), proof.challengeId(), proof.proof(), brn))
				.with(request -> {
					request.setRemoteAddr(uniqueIp());
					return request;
				}))
			.andExpect(status().isCreated());
	}

	// 가입한 사람이 days일 전에 모두 떠나 정리를 기다리는 기업으로 만든다
	private void abandon(int days) {
		jdbc.update("""
			UPDATE company_members m
			SET created_at = now() - make_interval(days => ? + 1), ended_at = now() - make_interval(days => ?),
			    end_reason = 'USER_WITHDRAWN'
			FROM companies c WHERE c.id = m.company_id AND c.business_registration_no = ?
			""", days, days, brn);
		jdbc.update("""
			INSERT INTO company_abandonment_cleanups (id, company_id, last_left_at, cleanup_status)
			SELECT ?, id, now() - make_interval(days => ?), 'PENDING' FROM companies WHERE business_registration_no = ?
			""", IdGenerator.newId(), days, brn);
	}

	// 문서용 대역(198.18.0.0/15) 안에서 무작위로 고른다(다른 테스트의 IP 카운터와 섞이지 않게)
	private static String uniqueIp() {
		ThreadLocalRandom random = ThreadLocalRandom.current();
		return "198." + (18 + random.nextInt(2)) + "." + random.nextInt(256) + "." + random.nextInt(1, 255);
	}

	private record Proof(UUID challengeId, String proof, String email) {
	}
}
