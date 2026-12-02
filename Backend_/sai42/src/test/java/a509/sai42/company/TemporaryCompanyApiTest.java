package a509.sai42.company;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.api.CompanyAccess;
import a509.sai42.company.api.CompanyProfileQueryService;
import a509.sai42.company.api.CompanyProfileSnapshot;
import a509.sai42.company.api.EvidenceAvailability;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.company.api.MissingField;
import a509.sai42.company.api.MissingField.Reason;
import a509.sai42.company.api.PerformanceRecord;
import a509.sai42.company.api.PerformanceRecord.AmountBasis;
import a509.sai42.company.api.PerformanceRecord.AmountScope;
import a509.sai42.company.api.PerformanceRecord.PartyRole;
import a509.sai42.company.api.PerformanceSnapshot;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.api.PublicViewerAccess;
import a509.sai42.company.api.ServiceRole;
import a509.sai42.company.api.SourceCoverage;
import a509.sai42.company.api.SourceCoverage.CollectionState;
import a509.sai42.company.membership.CompanyMember;
import a509.sai42.company.membership.CompanyMemberRepository;
import a509.sai42.company.membership.TemporaryMembershipQueryService;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * `notice`·`analysis` 모듈이 임시 구현으로 개발하는 흐름을 그대로 시험한다: X-Dev-User-Id로 로그인하고 X-Dev-Company-Role로 역할을 바꾼다.
 */
@IntegrationTest
@AutoConfigureMockMvc
@Import(TemporaryCompanyApiTest.SampleController.class)
class TemporaryCompanyApiTest {

	@Autowired
	MockMvc mockMvc;

	@Autowired
	MembershipQueryService membershipQueryService;

	@Autowired
	CompanyProfileQueryService companyProfileQueryService;

	@Autowired
	UserRepository users;

	@Autowired
	CompanyRepository companies;

	@Autowired
	CompanyMemberRepository members;

	@Autowired
	TransactionTemplate transactionTemplate;

	@Value("${sai42.dev-stub.company-id}")
	UUID devCompanyId;

	@Test
	void 관리자_헤더면_개발용_기업의_관리자로_기업_회원_기능을_통과한다() throws Exception {
		mockMvc.perform(get("/test/companies/{companyId}/members-only", devCompanyId)
				.header(DevAuthenticationFilter.HEADER, UUID.randomUUID().toString())
				.header(TemporaryMembershipQueryService.ROLE_HEADER, "ADMIN"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.companyRole").value("ADMIN"));
	}

	@Test
	void 역할_헤더가_없으면_실제_계정과_연결로_판정한다() throws Exception {
		// DB에 없는 사용자
		mockMvc.perform(get("/test/companies/{companyId}/members-only", devCompanyId)
				.header(DevAuthenticationFilter.HEADER, UUID.randomUUID().toString()))
			.andExpect(status().isUnauthorized())
			.andExpect(jsonPath("$.error.code").value("AUTHENTICATION_REQUIRED"));

		// 실제로 기업에 연결된 관리자
		UUID adminId = users.save(User.signUp("real-" + UUID.randomUUID() + "@sai42.co.kr", "홍길동",
			"{bcrypt}not-used", Instant.now())).getId();
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		transactionTemplate.executeWithoutResult(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, "실제"));
		UUID realCompanyId = companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
		transactionTemplate.executeWithoutResult(status ->
			members.save(CompanyMember.firstAdmin(adminId, realCompanyId, Instant.now())));

		mockMvc.perform(get("/test/companies/{companyId}/members-only", realCompanyId)
				.header(DevAuthenticationFilter.HEADER, adminId.toString()))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.companyRole").value("ADMIN"));
		mockMvc.perform(get("/test/companies/{companyId}/members-only", devCompanyId)
				.header(DevAuthenticationFilter.HEADER, adminId.toString()))
			.andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("COMPANY_ACCESS_DENIED"));
	}

	@Test
	void 운영자_헤더면_운영자_확인을_통과하고_다른_역할은_ROLE_NOT_ALLOWED다() {
		MockHttpServletRequest request = new MockHttpServletRequest();
		request.addHeader(TemporaryMembershipQueryService.ROLE_HEADER, "OPERATOR");
		RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
		try {
			assertThat(membershipQueryService.requireOperator(UUID.randomUUID()).serviceRole())
				.isEqualTo(ServiceRole.OPERATOR);
			request.removeHeader(TemporaryMembershipQueryService.ROLE_HEADER);
			request.addHeader(TemporaryMembershipQueryService.ROLE_HEADER, "ADMIN");
			assertThatThrownBy(() -> membershipQueryService.requireOperator(UUID.randomUUID()))
				.isInstanceOfSatisfying(BusinessException.class,
					e -> assertThat(e.getErrorCode()).isEqualTo(CommonErrorCode.ROLE_NOT_ALLOWED));
		} finally {
			RequestContextHolder.resetRequestAttributes();
		}
	}

	@Test
	void 관리자_후보_헤더면_403_AFFILIATION_VERIFICATION_REQUIRED를_공통_형식으로_받는다() throws Exception {
		mockMvc.perform(get("/test/companies/{companyId}/members-only", devCompanyId)
				.header(DevAuthenticationFilter.HEADER, UUID.randomUUID().toString())
				.header(TemporaryMembershipQueryService.ROLE_HEADER, "ADMIN_CANDIDATE"))
			.andExpect(status().isForbidden())
			.andExpect(jsonPath("$.success").value(false))
			.andExpect(jsonPath("$.error.code").value("AFFILIATION_VERIFICATION_REQUIRED"));
	}

	@Test
	void 관리자_후보는_공개_조회에서_PUBLIC_ONLY를_받는다() throws Exception {
		mockMvc.perform(get("/test/companies/{companyId}/public", devCompanyId)
				.header(DevAuthenticationFilter.HEADER, UUID.randomUUID().toString())
				.header(TemporaryMembershipQueryService.ROLE_HEADER, "admin_candidate"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.dataBasis").value("PUBLIC_ONLY"));
	}

	@Test
	void 가입_승인_대기와_다른_기업은_403_COMPANY_ACCESS_DENIED다() throws Exception {
		mockMvc.perform(get("/test/companies/{companyId}/public", devCompanyId)
				.header(DevAuthenticationFilter.HEADER, UUID.randomUUID().toString())
				.header(TemporaryMembershipQueryService.ROLE_HEADER, "NONE"))
			.andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("COMPANY_ACCESS_DENIED"));

		mockMvc.perform(get("/test/companies/{companyId}/members-only", UUID.randomUUID())
				.header(DevAuthenticationFilter.HEADER, UUID.randomUUID().toString())
				.header(TemporaryMembershipQueryService.ROLE_HEADER, "ADMIN"))
			.andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("COMPANY_ACCESS_DENIED"));
	}

	@Test
	void 알_수_없는_역할_헤더는_400이다() throws Exception {
		mockMvc.perform(get("/test/companies/{companyId}/members-only", devCompanyId)
				.header(DevAuthenticationFilter.HEADER, UUID.randomUUID().toString())
				.header(TemporaryMembershipQueryService.ROLE_HEADER, "OWNER"))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.error.code").value("INVALID_REQUEST"));
	}

	@Test
	void 요청_밖의_후보_존재와_분석_대상은_실제_데이터로_판단한다() {
		// 개발용 기업은 DB에 없는 가상 기업이라 실제 판단에서는 대상이 아니다
		assertThat(membershipQueryService.hasActiveAdminCandidate(devCompanyId)).isFalse();
		assertThat(membershipQueryService.findAnalysisTargetCompanyIds(DataBasis.COMPANY_SHARED))
			.doesNotContain(devCompanyId);
	}

	@Test
	void PUBLIC_ONLY_프로필과_수행_이력에는_회원_입력_자료가_없다() {
		CompanyProfileSnapshot publicOnly =
			companyProfileQueryService.findLatestProfile(devCompanyId, DataBasis.PUBLIC_ONLY).orElseThrow();
		CompanyProfileSnapshot shared =
			companyProfileQueryService.findLatestProfile(devCompanyId, DataBasis.COMPANY_SHARED).orElseThrow();

		assertThat(publicOnly.items()).extracting("sourceType")
			.doesNotContain("USER_SUPPLEMENT", "COMPANY_DOCUMENT");
		assertThat(shared.items()).hasSizeGreaterThan(publicOnly.items().size());
		// 회계연도별 매출은 범위로 나뉜 두 항목이다(회원 문서 자료라 PUBLIC_ONLY에는 없다)
		assertThat(shared.items(ProfileFields.ANNUAL_REVENUE)).extracting(item -> item.scope().get("fiscalYear"))
			.containsExactly(2024, 2025);
		assertThat(publicOnly.items(ProfileFields.ANNUAL_REVENUE)).isEmpty();
		assertThat(publicOnly.missingInformation()).contains(ProfileFields.ANNUAL_REVENUE);
		// 공급 물품은 나라장터 등록 자료가 없는 샘플(값 없음 사유 NO_RECORD)이라 두 근거 범위 모두에 있다
		assertThat(shared.missingInformation()).containsExactly(ProfileFields.SUPPLY_PRODUCTS);
		assertThat(shared.missingFields()).extracting(MissingField::reason).containsExactly(Reason.NO_RECORD);
		assertThat(shared.profileFieldsVersion()).isEqualTo(ProfileFields.VERSION);
		assertThat(shared.profileVersion()).isGreaterThan(publicOnly.profileVersion());
		assertThat(companyProfileQueryService.findLatestProfileVersion(devCompanyId, DataBasis.PUBLIC_ONLY))
			.hasValue(publicOnly.profileVersion());
		assertThat(companyProfileQueryService.findPerformanceRecords(devCompanyId, DataBasis.PUBLIC_ONLY))
			.extracting("sourceType").doesNotContain("USER_SUPPLEMENT");
		assertThat(companyProfileQueryService.findLatestProfile(UUID.randomUUID(), DataBasis.COMPANY_SHARED))
			.isEmpty();
	}

	@Test
	void 샘플_수행_이력은_공동수급_지분_계산_연도별_합계_금액_미확정을_담는다() {
		List<PerformanceRecord> records =
			companyProfileQueryService.findPerformanceRecords(devCompanyId, DataBasis.COMPANY_SHARED);

		assertThat(records).extracting(PerformanceRecord::amountBasis)
			.containsExactlyInAnyOrder(AmountBasis.COMPUTED_FROM_SHARE, AmountBasis.SUM_OF_YEARLY_AMOUNTS,
				AmountBasis.NONE);
		PerformanceRecord rnd = records.stream()
			.filter(record -> record.amountBasis() == AmountBasis.SUM_OF_YEARLY_AMOUNTS).findFirst().orElseThrow();
		assertThat(rnd.amountComposition().lines()).extracting(line -> line.amount())
			.containsExactly(200_000_000L, 250_000_000L);
		assertThat(rnd.evidenceIds()).hasSize(2);
		PerformanceRecord joint = records.stream()
			.filter(record -> record.amountBasis() == AmountBasis.COMPUTED_FROM_SHARE).findFirst().orElseThrow();
		assertThat(joint.partyRole()).isEqualTo(PartyRole.JOINT_MEMBER);
		assertThat(joint.amountScope()).isEqualTo(AmountScope.COMPANY_SHARE);
		assertThat(joint.shareRate()).isEqualByComparingTo("40");
		assertThat(records).filteredOn(record -> record.amountBasis() == AmountBasis.NONE)
			.allSatisfy(record -> assertThat(record.amountScope()).isEqualTo(AmountScope.UNKNOWN));
	}

	@Test
	void 고정_버전_조회는_그_기업_근거_범위의_확정_버전만_찾는다() {
		CompanyProfileSnapshot latest =
			companyProfileQueryService.findLatestProfile(devCompanyId, DataBasis.COMPANY_SHARED).orElseThrow();

		assertThat(companyProfileQueryService.findProfile(devCompanyId, DataBasis.COMPANY_SHARED, latest.revisionId()))
			.contains(latest);
		assertThat(latest.profileHash()).isNotBlank();
		// 다른 근거 범위·다른 기업·없는 버전
		assertThat(companyProfileQueryService.findProfile(devCompanyId, DataBasis.PUBLIC_ONLY, latest.revisionId()))
			.isEmpty();
		assertThat(companyProfileQueryService.findProfile(UUID.randomUUID(), DataBasis.COMPANY_SHARED,
			latest.revisionId())).isEmpty();
		assertThat(companyProfileQueryService.findPerformanceSnapshot(devCompanyId, DataBasis.COMPANY_SHARED,
			UUID.randomUUID())).isEmpty();
	}

	@Test
	void 수행_이력_스냅샷은_프로필_버전과_같고_출처별_수집_상태를_담는다() {
		CompanyProfileSnapshot shared =
			companyProfileQueryService.findLatestProfile(devCompanyId, DataBasis.COMPANY_SHARED).orElseThrow();
		PerformanceSnapshot snapshot = companyProfileQueryService.findPerformanceSnapshot(devCompanyId,
			DataBasis.COMPANY_SHARED, shared.revisionId()).orElseThrow();

		assertThat(snapshot.revisionId()).isEqualTo(shared.revisionId());
		assertThat(snapshot.profileVersion()).isEqualTo(shared.profileVersion());
		assertThat(snapshot.records()).hasSize(3);
		assertThat(snapshot.sourceCoverage()).extracting(SourceCoverage::state)
			.contains(CollectionState.SUCCEEDED, CollectionState.PARTIAL, CollectionState.NOT_APPLICABLE);
		assertThat(snapshot.sourceCoverage()).filteredOn(coverage -> coverage.latestAttempt() != null)
			.allSatisfy(coverage -> assertThat(coverage.latestAttempt().state()).isEqualTo(CollectionState.FAILED));
		// 회원 보완 이력의 출처도 수집 상태에 있고, 부분 완료는 미완료 범위를 가진다
		assertThat(snapshot.sourceCoverage()).extracting(SourceCoverage::source).contains("USER_SUPPLEMENT");
		assertThat(snapshot.sourceCoverage()).filteredOn(coverage -> coverage.state() == CollectionState.PARTIAL)
			.allSatisfy(coverage -> assertThat(coverage.incompleteScopes()).isNotEmpty());
		assertThat(snapshot.records()).filteredOn(record -> !"USER_SUPPLEMENT".equals(record.sourceType()))
			.allSatisfy(record -> assertThat(record.evidenceIds()).isNotEmpty());
	}

	@Test
	void 같은_프로필_버전의_스냅샷은_조회할_때마다_같다() {
		CompanyProfileSnapshot shared =
			companyProfileQueryService.findLatestProfile(devCompanyId, DataBasis.COMPANY_SHARED).orElseThrow();

		PerformanceSnapshot first = companyProfileQueryService.findPerformanceSnapshot(devCompanyId,
			DataBasis.COMPANY_SHARED, shared.revisionId()).orElseThrow();
		PerformanceSnapshot second = companyProfileQueryService.findPerformanceSnapshot(devCompanyId,
			DataBasis.COMPANY_SHARED, shared.revisionId()).orElseThrow();

		assertThat(second).isEqualTo(first);
	}

	@Test
	void PUBLIC_ONLY_스냅샷에는_회원_자료와_기업_문서_수집_상태가_없다() {
		CompanyProfileSnapshot publicOnly =
			companyProfileQueryService.findLatestProfile(devCompanyId, DataBasis.PUBLIC_ONLY).orElseThrow();
		PerformanceSnapshot snapshot = companyProfileQueryService.findPerformanceSnapshot(devCompanyId,
			DataBasis.PUBLIC_ONLY, publicOnly.revisionId()).orElseThrow();

		assertThat(snapshot.records()).extracting(PerformanceRecord::sourceType).doesNotContain("USER_SUPPLEMENT");
		assertThat(snapshot.sourceCoverage()).extracting(SourceCoverage::source)
			.doesNotContain(SourceCoverage.COMPANY_DOCUMENT);
	}

	@Test
	void 근거_유효성은_요청_순서대로_ID마다_상태를_돌려준다() {
		CompanyProfileSnapshot shared =
			companyProfileQueryService.findLatestProfile(devCompanyId, DataBasis.COMPANY_SHARED).orElseThrow();
		UUID companyName = shared.item(ProfileFields.COMPANY_NAME).orElseThrow().evidenceIds().getFirst();
		UUID licenses = shared.items(ProfileFields.LICENSES).getFirst().evidenceIds().getFirst();
		UUID engineers = shared.items(ProfileFields.SW_ENGINEER_COUNT).getFirst().evidenceIds().getFirst();
		UUID unknown = UUID.randomUUID();

		List<EvidenceAvailability> result = companyProfileQueryService.findEvidenceAvailability(devCompanyId,
			DataBasis.COMPANY_SHARED, shared.revisionId(), List.of(companyName, licenses, engineers, unknown));

		assertThat(result).extracting(EvidenceAvailability::revisionEvidenceId)
			.containsExactly(companyName, licenses, engineers, unknown);
		assertThat(result).extracting(EvidenceAvailability::status).containsExactly(
			EvidenceAvailability.Status.AVAILABLE, EvidenceAvailability.Status.EXPIRED,
			EvidenceAvailability.Status.BLOCKED, EvidenceAvailability.Status.NOT_FOUND);
		// BLOCKED는 원천이 AVAILABLE이고, NOT_FOUND는 원천 상태를 드러내지 않는다
		assertThat(result).extracting(EvidenceAvailability::sourceStatus).containsExactly(
			EvidenceAvailability.SourceStatus.AVAILABLE, EvidenceAvailability.SourceStatus.EXPIRED,
			EvidenceAvailability.SourceStatus.AVAILABLE, null);
		assertThat(result.getFirst().usable()).isTrue();
	}

	@Test
	void 근거_범위_밖이거나_다른_버전_기업의_근거는_NOT_FOUND다() {
		CompanyProfileSnapshot shared =
			companyProfileQueryService.findLatestProfile(devCompanyId, DataBasis.COMPANY_SHARED).orElseThrow();
		CompanyProfileSnapshot publicOnly =
			companyProfileQueryService.findLatestProfile(devCompanyId, DataBasis.PUBLIC_ONLY).orElseThrow();
		UUID memberEvidence = shared.items(ProfileFields.LICENSES).getFirst().evidenceIds().getFirst();

		// PUBLIC_ONLY에는 회원 문서 근거가 없다
		assertThat(companyProfileQueryService.findEvidenceAvailability(devCompanyId, DataBasis.PUBLIC_ONLY,
			publicOnly.revisionId(), List.of(memberEvidence)))
			.extracting(EvidenceAvailability::status).containsExactly(EvidenceAvailability.Status.NOT_FOUND);
		// 다른 버전·다른 기업
		assertThat(companyProfileQueryService.findEvidenceAvailability(devCompanyId, DataBasis.COMPANY_SHARED,
			publicOnly.revisionId(), List.of(memberEvidence)))
			.extracting(EvidenceAvailability::status).containsExactly(EvidenceAvailability.Status.NOT_FOUND);
		assertThat(companyProfileQueryService.findEvidenceAvailability(UUID.randomUUID(), DataBasis.COMPANY_SHARED,
			shared.revisionId(), List.of(memberEvidence)))
			.extracting(EvidenceAvailability::status).containsExactly(EvidenceAvailability.Status.NOT_FOUND);
	}

	@Test
	void 샘플_ID는_호출마다_같다() {
		assertThat(companyProfileQueryService.findLatestProfile(devCompanyId, DataBasis.COMPANY_SHARED).orElseThrow())
			.isEqualTo(companyProfileQueryService.findLatestProfile(devCompanyId, DataBasis.COMPANY_SHARED)
				.orElseThrow());
	}

	@RestController
	static class SampleController {

		private final MembershipQueryService membershipQueryService;

		SampleController(MembershipQueryService membershipQueryService) {
			this.membershipQueryService = membershipQueryService;
		}

		@GetMapping("/test/companies/{companyId}/members-only")
		ApiResponse<CompanyAccess> membersOnly(@CurrentUser UUID userId, @PathVariable UUID companyId) {
			return ApiResponse.ok(membershipQueryService.requireConnectedMember(userId, companyId));
		}

		@GetMapping("/test/companies/{companyId}/public")
		ApiResponse<PublicViewerAccess> publicView(@CurrentUser UUID userId, @PathVariable UUID companyId) {
			return ApiResponse.ok(membershipQueryService.requirePublicViewer(userId, companyId));
		}
	}
}
