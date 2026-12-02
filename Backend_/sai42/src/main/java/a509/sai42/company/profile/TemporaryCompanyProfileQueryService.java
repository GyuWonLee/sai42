package a509.sai42.company.profile;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import a509.sai42.common.domain.DataBasis;
import a509.sai42.company.api.CompanyProfileQueryService;
import a509.sai42.company.api.CompanyProfileSnapshot;
import a509.sai42.company.api.EvidenceAvailability;
import a509.sai42.company.api.EvidenceAvailability.SourceStatus;
import a509.sai42.company.api.EvidenceAvailability.Status;
import a509.sai42.company.api.MissingField;
import a509.sai42.company.api.MissingField.Reason;
import a509.sai42.company.api.PerformanceRecord;
import a509.sai42.company.api.RevisionEvidence;
import a509.sai42.company.api.PerformanceRecord.AmountBasis;
import a509.sai42.company.api.PerformanceRecord.AmountComposition;
import a509.sai42.company.api.PerformanceRecord.AmountLine;
import a509.sai42.company.api.PerformanceRecord.Completeness;
import a509.sai42.company.api.PerformanceRecord.LinkStatus;
import a509.sai42.company.api.PerformanceRecord.PeriodStatus;
import a509.sai42.company.api.PerformanceRecord.AmountScope;
import a509.sai42.company.api.PerformanceRecord.PartyRole;
import a509.sai42.company.api.PerformanceRecord.PerformanceType;
import a509.sai42.company.api.PerformanceSnapshot;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.api.ProfileItem;
import a509.sai42.company.api.SourceCoverage;
import a509.sai42.company.api.SourceCoverage.Attempt;
import a509.sai42.company.api.SourceCoverage.CollectionState;
import a509.sai42.company.api.SourceCoverage.DocumentStage;

/**
 * local·test 전용 개발용 덮어쓰기. 개발용 기업(sai42.dev-stub.company-id)에는 API 명세 6.9 형식의 샘플을 돌려주고,
 * 다른 기업은 실제 구현(DbCompanyProfileQueryService)으로 판단한다(MembershipQueryService 개발용 헤더와 같은 방식).
 * PUBLIC_ONLY는 공개 원천 항목만, COMPANY_SHARED는 회원 입력·기업 문서 항목까지 포함한다.
 * 고정 버전 조회는 각 근거 범위의 샘플 revisionId(최신 조회 결과의 revisionId)만 찾는다.
 */
@Service
@Primary
@Profile({"local", "test"})
public class TemporaryCompanyProfileQueryService implements CompanyProfileQueryService {

	// 회원이 입력·확인한 자료의 출처. PUBLIC_ONLY에서는 제외한다.
	private static final Set<String> MEMBER_SOURCES = Set.of("USER_SUPPLEMENT", "COMPANY_DOCUMENT");
	private static final Instant BASIS_AT = Instant.parse("2026-10-27T00:00:00Z");
	// 값 없음 사유 샘플. 공공 수집 항목만 담는다(회원 자료로만 받는 항목은 missingInformation에만 있다)
	private static final List<MissingField> MISSING_FIELDS = List.of(
		new MissingField(ProfileFields.SUPPLY_PRODUCTS, Reason.NO_RECORD, List.of("G2B_VENDOR")));

	private final UUID devCompanyId;
	private final DbCompanyProfileQueryService delegate;

	public TemporaryCompanyProfileQueryService(@Value("${sai42.dev-stub.company-id}") UUID devCompanyId,
		DbCompanyProfileQueryService delegate) {
		this.devCompanyId = devCompanyId;
		this.delegate = delegate;
	}

	@Override
	public Optional<CompanyProfileSnapshot> findLatestProfile(UUID companyId, DataBasis dataBasis) {
		if (!devCompanyId.equals(companyId)) {
			return delegate.findLatestProfile(companyId, dataBasis);
		}
		List<ProfileItem> items = sampleItems().stream()
			.filter(item -> dataBasis == DataBasis.COMPANY_SHARED || !MEMBER_SOURCES.contains(item.sourceType()))
			.toList();
		// 매출·면허·SW 기술자 수는 회원 자료로만 있다. 공급 물품은 나라장터에 등록 자료가 없다(MISSING_FIELDS).
		// 관심 분야는 프로필 항목이 아니다(CompanyInterestQueryService)
		List<String> missing = dataBasis == DataBasis.PUBLIC_ONLY
			? List.of(ProfileFields.SUPPLY_PRODUCTS, ProfileFields.ANNUAL_REVENUE, ProfileFields.LICENSES,
				ProfileFields.SW_ENGINEER_COUNT)
			: List.of(ProfileFields.SUPPLY_PRODUCTS);
		return Optional.of(new CompanyProfileSnapshot(companyId, dataBasis, revisionId(dataBasis),
			profileVersion(dataBasis), profileHash(dataBasis), BASIS_AT, items, missing, ProfileFields.VERSION,
			MISSING_FIELDS));
	}

	@Override
	public Optional<CompanyProfileSnapshot> findProfile(UUID companyId, DataBasis dataBasis, UUID revisionId) {
		if (!devCompanyId.equals(companyId)) {
			return delegate.findProfile(companyId, dataBasis, revisionId);
		}
		return isSampleRevision(companyId, dataBasis, revisionId) ? findLatestProfile(companyId, dataBasis)
			: Optional.empty();
	}

	@Override
	public Optional<PerformanceSnapshot> findPerformanceSnapshot(UUID companyId, DataBasis dataBasis,
		UUID revisionId) {
		if (!devCompanyId.equals(companyId)) {
			return delegate.findPerformanceSnapshot(companyId, dataBasis, revisionId);
		}
		if (!isSampleRevision(companyId, dataBasis, revisionId)) {
			return Optional.empty();
		}
		List<SourceCoverage> coverage = sampleCoverage().stream()
			.filter(source -> dataBasis == DataBasis.COMPANY_SHARED || !MEMBER_SOURCES.contains(source.source()))
			.toList();
		return Optional.of(new PerformanceSnapshot(companyId, dataBasis, revisionId, profileVersion(dataBasis), BASIS_AT,
			findPerformanceRecords(companyId, dataBasis), coverage));
	}

	/**
	 * 샘플 프로필 항목의 근거만 찾는다. 회원 문서 근거(보유 면허)는 원천 만료(EXPIRED), 회원 보완 근거(관심 분야)는
	 * 원천은 AVAILABLE이지만 보완 항목이 삭제된 상태(BLOCKED)로 둔다.
	 */
	@Override
	public List<EvidenceAvailability> findEvidenceAvailability(UUID companyId, DataBasis dataBasis, UUID revisionId,
		Collection<UUID> revisionEvidenceIds) {
		if (!devCompanyId.equals(companyId)) {
			return delegate.findEvidenceAvailability(companyId, dataBasis, revisionId, revisionEvidenceIds);
		}
		Set<UUID> known = findProfile(companyId, dataBasis, revisionId).stream()
			.flatMap(profile -> profile.items().stream())
			.flatMap(item -> item.evidenceIds().stream())
			.collect(Collectors.toCollection(HashSet::new));
		// 같은 버전의 수행 이력 근거도 조회 대상이다
		findPerformanceSnapshot(companyId, dataBasis, revisionId).ifPresent(snapshot -> snapshot.records()
			.forEach(record -> known.addAll(record.evidenceIds())));
		UUID expired = id("evidence:" + ProfileFields.LICENSES);
		UUID blocked = id("evidence:" + ProfileFields.SW_ENGINEER_COUNT);
		return revisionEvidenceIds.stream()
			.map(evidenceId -> {
				if (!known.contains(evidenceId)) {
					return new EvidenceAvailability(evidenceId, Status.NOT_FOUND, null, "조회 대상 아님");
				}
				if (evidenceId.equals(expired)) {
					return new EvidenceAvailability(evidenceId, Status.EXPIRED, SourceStatus.EXPIRED, "인증서 유효기간 만료");
				}
				if (evidenceId.equals(blocked)) {
					return new EvidenceAvailability(evidenceId, Status.BLOCKED, SourceStatus.AVAILABLE, "연결 보완 항목 삭제");
				}
				return new EvidenceAvailability(evidenceId, Status.AVAILABLE, SourceStatus.AVAILABLE, null);
			})
			.toList();
	}

	/**
	 * 고정 내용은 실제 DB 행이 있어야 해서 표본 기업도 실제 구현에 맡긴다(표본 근거 ID는 DB에 없어 NOT_FOUND).
	 */
	@Override
	public List<RevisionEvidence> findRevisionEvidence(UUID companyId, DataBasis dataBasis, UUID revisionId,
		Collection<UUID> revisionEvidenceIds) {
		return delegate.findRevisionEvidence(companyId, dataBasis, revisionId, revisionEvidenceIds);
	}

	private boolean isSampleRevision(UUID companyId, DataBasis dataBasis, UUID revisionId) {
		return devCompanyId.equals(companyId) && revisionId(dataBasis).equals(revisionId);
	}

	private static UUID revisionId(DataBasis dataBasis) {
		return id("revision:" + dataBasis);
	}

	// 실제 값은 053 profile_hash. 샘플은 근거 범위별로 고정된 값이다.
	private static String profileHash(DataBasis dataBasis) {
		return id("profile-hash:" + dataBasis).toString().replace("-", "");
	}

	// 수집 상태 경우: 정상 완료, 부분 완료(기업 문서 검토 단계), 비적용, 재시도 실패가 있는 정상 완료.
	// 고정 버전이라 수집·재시도 시각은 모두 프로필 기준 시각(BASIS_AT) 이전이다.
	private static List<SourceCoverage> sampleCoverage() {
		Instant collectedAt = BASIS_AT.minusSeconds(7200);
		Instant retriedAt = BASIS_AT.minusSeconds(3600);
		return List.of(
			new SourceCoverage("G2B_CONTRACT", CollectionState.SUCCEEDED, collectedAt, null, null, null, null),
			new SourceCoverage("NTIS_PROJECT", CollectionState.SUCCEEDED, collectedAt, null, null, null,
				new Attempt(retriedAt, CollectionState.FAILED, "NTIS 응답 지연으로 재시도 실패, 기존 채택 자료 유지")),
			new SourceCoverage("DART_COMPANY", CollectionState.NOT_APPLICABLE, null, "공시 대상 기업 아님", null, null,
				null),
			new SourceCoverage(SourceCoverage.COMPANY_DOCUMENT, CollectionState.PARTIAL, collectedAt,
				"실적증명서 1건 추출 실패", List.of("document:" + id("document:performance-2024")), DocumentStage.REVIEWED,
				null),
			new SourceCoverage("USER_SUPPLEMENT", CollectionState.SUCCEEDED, collectedAt, null, null, null, null));
	}

	@Override
	public OptionalLong findLatestProfileVersion(UUID companyId, DataBasis dataBasis) {
		return devCompanyId.equals(companyId) ? OptionalLong.of(profileVersion(dataBasis))
			: delegate.findLatestProfileVersion(companyId, dataBasis);
	}

	@Override
	public List<PerformanceRecord> findPerformanceRecords(UUID companyId, DataBasis dataBasis) {
		if (!devCompanyId.equals(companyId)) {
			return delegate.findPerformanceRecords(companyId, dataBasis);
		}
		return samplePerformanceRecords().stream()
			.filter(record -> dataBasis == DataBasis.COMPANY_SHARED || !MEMBER_SOURCES.contains(record.sourceType()))
			.toList();
	}

	// revision_no는 기업 전체에서 단조 증가한다(ERD 053). 공개 전용 확정 뒤 회원 자료 포함 확정이 이어진 상황을 흉내 낸다.
	private static long profileVersion(DataBasis dataBasis) {
		return dataBasis == DataBasis.PUBLIC_ONLY ? 1 : 2;
	}

	private static List<ProfileItem> sampleItems() {
		return List.of(
			item(ProfileFields.COMPANY_NAME, "사이42 개발용 기업", "FSC_CORP_OUTLINE", "2026-10-22"),
			item(ProfileFields.BUSINESS_REGISTRATION_NO, "1234567890", "NTS_BUSINESS_STATUS", "2026-10-27"),
			item(ProfileFields.BUSINESS_STATUS, "ACTIVE", "NTS_BUSINESS_STATUS", "2026-10-27"),
			item(ProfileFields.ESTABLISHED_DATE, "2019-03-15", "FSC_CORP_OUTLINE", "2026-10-22"),
			item(ProfileFields.COMPANY_SIZE, "SMALL", "FSC_CORP_OUTLINE", "2026-10-22"),
			item(ProfileFields.HEADQUARTERS_REGION, "서울특별시 강남구", "FSC_CORP_OUTLINE", "2026-10-22"),
			item(ProfileFields.EMPLOYEE_COUNT, Map.of("count", 45, "basis", "G2B_REGISTERED"), "G2B_VENDOR",
				"2026-10-20"),
			scopedItem(ProfileFields.NPS_SUBSCRIBER_COUNT, Map.of("month", "2026-09"), 42, "NPS_WORKPLACE", "2026-09-30",
				"PUBLIC_SOURCE_CONFIRMED"),
			item(ProfileFields.INDUSTRY_CODES, List.of("1426", "1468"), "G2B_VENDOR", "2026-10-20"),
			item(ProfileFields.PROCUREMENT_REGISTRATION, true, "G2B_VENDOR", "2026-10-20"),
			item(ProfileFields.SANCTION_STATUS, "NONE", "G2B_VENDOR", "2026-10-27"),
			memberItem(ProfileFields.LICENSES, Map.of("licenseType", "SW_BUSINESS", "registrationNo", "A-2019-0042"),
				Map.of("licenseType", "SW_BUSINESS", "name", "소프트웨어사업자", "registrationNo", "A-2019-0042"),
				"COMPANY_DOCUMENT"),
			revenue(2024, 3_200_000_000L),
			revenue(2025, 4_100_000_000L),
			memberItem(ProfileFields.SW_ENGINEER_COUNT, Map.of("grade", "ADVANCED"), 5, "USER_SUPPLEMENT"));
	}

	// 금액 세 가지 경우: 공동수급(지분율 계산), NTIS 연속 과제(연도별 합계), 금액 미확정
	private static List<PerformanceRecord> samplePerformanceRecords() {
		return List.of(
			// 전체 8억 원 공동수급 계약에서 지분 40%
			new PerformanceRecord(id("performance:contract"), PerformanceType.PROCUREMENT_CONTRACT,
				"공공데이터 품질관리 시스템 구축 용역", "한국지능정보사회진흥원", 320_000_000L, "KRW",
				LocalDate.parse("2025-04-01"), LocalDate.parse("2025-12-31"), "G2B_CONTRACT", "PUBLIC_SOURCE_CONFIRMED",
				PartyRole.JOINT_MEMBER, new BigDecimal("40.000000"), AmountScope.COMPANY_SHARE,
				AmountBasis.COMPUTED_FROM_SHARE, "G2B_CONTRACT", BASIS_AT, List.of(id("evidence:performance:contract"))),
			// 2개 연도 연속 과제(2024 2억 + 2025 2.5억), 총 기간 종료·연결 번호 모두 수신
			new PerformanceRecord(id("performance:rnd"), PerformanceType.RND_PROJECT,
				"인공지능 기반 문서 이해 기술 개발", "정보통신기획평가원", 450_000_000L, "KRW",
				LocalDate.parse("2024-04-01"), LocalDate.parse("2025-12-31"), "NTIS_PROJECT", "PUBLIC_SOURCE_CONFIRMED",
				null, null, AmountScope.TOTAL_CONTRACT, AmountBasis.SUM_OF_YEARLY_AMOUNTS, "NTIS_PROJECT", BASIS_AT,
				List.of(id("evidence:performance:rnd:2024"), id("evidence:performance:rnd:2025")), LinkStatus.LINKED,
				Completeness.COMPLETE, PeriodStatus.PERIOD_ENDED, new AmountComposition(
					List.of("1711000001", "1711000002"),
					List.of(new AmountLine("1711000001", 2024, LocalDate.parse("2024-04-01"),
							LocalDate.parse("2024-12-31"), 200_000_000L, "KRW", "WON", BASIS_AT,
							id("evidence:performance:rnd:2024")),
						new AmountLine("1711000002", 2025, LocalDate.parse("2025-01-01"),
							LocalDate.parse("2025-12-31"), 250_000_000L, "KRW", "WON", BASIS_AT,
							id("evidence:performance:rnd:2025"))),
					List.of(), Completeness.COMPLETE, BASIS_AT, List.of())),
			new PerformanceRecord(id("performance:member"), PerformanceType.OTHER_PROJECT,
				"민간 금융사 챗봇 고도화", null, null, null,
				LocalDate.parse("2023-06-01"), LocalDate.parse("2023-11-30"), "USER_SUPPLEMENT", "MEMBER_CONFIRMED"));
	}

	private static ProfileItem item(String field, Object value, String sourceType, String effectiveDate) {
		return new ProfileItem(id("item:" + field), field, value, sourceType, LocalDate.parse(effectiveDate),
			"PUBLIC_SOURCE_CONFIRMED", List.of(id("evidence:" + field)));
	}

	private static ProfileItem memberItem(String field, Map<String, Object> scope, Object value, String sourceType) {
		return new ProfileItem(id("item:" + field), field, scope, value, sourceType, null, "MEMBER_CONFIRMED",
			List.of(id("evidence:" + field)));
	}

	// 같은 field의 범위별 항목은 ID·근거를 범위로 구분한다
	private static ProfileItem scopedItem(String field, Map<String, Object> scope, Object value, String sourceType,
		String effectiveDate, String verificationStatus) {
		String key = field + ":" + scope.values().stream().map(String::valueOf).collect(Collectors.joining(":"));
		return new ProfileItem(id("item:" + key), field, scope, value, sourceType, LocalDate.parse(effectiveDate),
			verificationStatus, List.of(id("evidence:" + key)));
	}

	// 문서 검토로 확인한 별도 재무제표 매출(회계연도별)
	private static ProfileItem revenue(int fiscalYear, long amount) {
		Map<String, Object> scope = new LinkedHashMap<>();
		scope.put("fiscalYear", fiscalYear);
		scope.put("consolidation", "OFS");
		return scopedItem(ProfileFields.ANNUAL_REVENUE, scope, Map.of("amount", amount, "currency", "KRW",
			"periodStart", fiscalYear + "-01-01", "periodEnd", fiscalYear + "-12-31"), "COMPANY_DOCUMENT",
			fiscalYear + 1 + "-03-31", "MEMBER_CONFIRMED");
	}

	// 샘플 ID는 호출마다 같아야 비교·중복 검사가 흔들리지 않는다.
	private static UUID id(String name) {
		return UUID.nameUUIDFromBytes(("sai42-dev-stub:" + name).getBytes(StandardCharsets.UTF_8));
	}
}
