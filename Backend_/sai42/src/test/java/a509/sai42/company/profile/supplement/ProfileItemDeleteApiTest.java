package a509.sai42.company.profile.supplement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.analysis.AnalysisInvalidation;
import a509.sai42.common.analysis.AnalysisInvalidationGateway;
import a509.sai42.common.analysis.InvalidationResult;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.company.profile.DbCompanyProfileQueryService;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;
import com.jayway.jsonpath.JsonPath;

/**
 * 기업 정보 직접 보완 삭제(API 6.11 DELETE). 분석 무효화 연결부(10.2)는 가짜 빈으로 바꿔 끼운다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class ProfileItemDeleteApiTest {

	private static final String PATH = "/api/v1/companies/{companyId}/profile-items";
	private static final String REVENUE = """
		{"field": "annualRevenue", "scope": {"fiscalYear": 2025, "consolidation": "OFS"},
		 "value": {"amount": 1500000000, "currency": "KRW"}}
		""";

	@MockitoBean
	AnalysisInvalidationGateway invalidations;

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	CompanyRepository companies;

	@Autowired
	MembershipCommandService membershipCommands;

	@Autowired
	DbCompanyProfileQueryService profiles;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate transactionTemplate;

	private UUID companyId;
	private UUID adminId;

	@BeforeEach
	void setUp() {
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		transactionTemplate.executeWithoutResult(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, "테스트"));
		companyId = companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
		adminId = users.save(User.signUp("user-" + UUID.randomUUID() + "@sai42.co.kr", "관리자", "{bcrypt}not-used",
			Instant.now())).getId();
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(adminId, companyId, Instant.now()));
	}

	@Test
	void 지우면_분석을_먼저_무효화하고_삭제_기록과_REMOVED_재분석_요청을_남긴다() throws Exception {
		when(invalidations.invalidate(any())).thenAnswer(call ->
			new InvalidationResult(call.<AnalysisInvalidation>getArgument(0).invalidationId(), 2));
		String itemId = create();
		UUID revisionBefore = profiles.findLatestProfile(companyId, DataBasis.COMPANY_SHARED).orElseThrow()
			.revisionId();

		remove(itemId, 1)
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.itemId").value(itemId))
			.andExpect(jsonPath("$.data.itemVersion").value(2))
			.andExpect(jsonPath("$.data.itemStatus").value("DELETED"))
			.andExpect(jsonPath("$.data.invalidatedAnalysisCount").value(2))
			.andExpect(jsonPath("$.warnings[0].code").value("REANALYSIS_PENDING"));

		ArgumentCaptor<AnalysisInvalidation> request = ArgumentCaptor.forClass(AnalysisInvalidation.class);
		verify(invalidations).invalidate(request.capture());
		assertThat(request.getValue().reason()).isEqualTo("COMPANY_PROFILE_ITEM_DELETED");
		assertThat(request.getValue().target()).isEqualTo(new AnalysisInvalidation.Target("COMPANY_PROFILE_ITEM",
			itemId));
		assertThat(jdbc.queryForObject("""
			SELECT change_type FROM company_outbox_events WHERE company_id = ? AND data_basis = 'COMPANY_SHARED'
			ORDER BY occurred_at DESC, id DESC LIMIT 1
			""", String.class, companyId)).isEqualTo("REMOVED");
		// 새 확정본에서는 빠지고 과거 확정본은 그대로
		assertThat(profiles.findLatestProfile(companyId, DataBasis.COMPANY_SHARED).orElseThrow()
			.items(ProfileFields.ANNUAL_REVENUE)).isEmpty();
		assertThat(profiles.findProfile(companyId, DataBasis.COMPANY_SHARED, revisionBefore).orElseThrow()
			.items(ProfileFields.ANNUAL_REVENUE)).hasSize(1);
		// 지운 항목은 다시 고치거나 지울 수 없다
		remove(itemId, 2).andExpect(status().isNotFound());
	}

	@Test
	void 무효화가_실패하면_503이고_아무것도_지우지_않는다() throws Exception {
		when(invalidations.invalidate(any())).thenThrow(new IllegalStateException("분석 무효화 장애"));
		String itemId = create();
		long outbox = outboxCount();

		remove(itemId, 1)
			.andExpect(status().isServiceUnavailable())
			.andExpect(jsonPath("$.error.code").value("ANALYSIS_INVALIDATION_FAILED"));

		assertThat(jdbc.queryForObject("SELECT count(*) FROM user_supplements WHERE item_id = ?::uuid", Long.class,
			itemId)).isEqualTo(1);
		assertThat(outboxCount()).isEqualTo(outbox);
	}

	@Test
	void 최신이_아닌_버전으로_지우면_무효화하지_않고_412다() throws Exception {
		String itemId = create();

		remove(itemId, 5).andExpect(status().isPreconditionFailed());

		verify(invalidations, never()).invalidate(any());
	}

	private String create() throws Exception {
		String body = mockMvc.perform(post(PATH, companyId).header(DevAuthenticationFilter.HEADER, adminId.toString())
				.contentType(MediaType.APPLICATION_JSON).content(REVENUE))
			.andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
		return JsonPath.read(body, "$.data.itemId");
	}

	private ResultActions remove(String itemId, long itemVersion) throws Exception {
		return mockMvc.perform(delete(PATH + "/{itemId}", companyId, itemId)
			.param("itemVersion", String.valueOf(itemVersion))
			.header(DevAuthenticationFilter.HEADER, adminId.toString()));
	}

	private long outboxCount() {
		return jdbc.queryForObject("SELECT count(*) FROM company_outbox_events WHERE company_id = ?", Long.class,
			companyId);
	}
}
