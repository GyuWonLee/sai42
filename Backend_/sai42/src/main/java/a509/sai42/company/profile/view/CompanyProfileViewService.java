package a509.sai42.company.profile.view;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.domain.DataBasis;
import a509.sai42.company.Company;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.api.CompanyProfileQueryService;
import a509.sai42.company.api.CompanyProfileSnapshot;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.company.api.MissingField;
import a509.sai42.company.api.PerformanceRecord;
import a509.sai42.company.api.PerformanceRecord.AmountBasis;
import a509.sai42.company.api.PerformanceRecord.AmountScope;
import a509.sai42.company.api.PerformanceRecord.PartyRole;
import a509.sai42.company.api.PerformanceRecord.PerformanceType;
import a509.sai42.company.api.PerformanceSnapshot;
import a509.sai42.company.api.ProfileItem;
import a509.sai42.company.api.SourceCoverage;
import a509.sai42.company.api.SourceCoverage.Attempt;
import a509.sai42.company.api.SourceCoverage.CollectionState;
import a509.sai42.company.profile.ProfileSourceTypes;
import a509.sai42.company.profile.collect.ProcurementProjects;
import a509.sai42.company.profile.view.ProfileItemDetails.Detail;
import a509.sai42.company.profile.view.ProfileItemDetails.MemberItem;

/**
 * 기업 프로필 조회(API 명세 6.9). 최신 확정 버전을 화면 섹션으로 묶는다.
 * <ul>
 *   <li>연결 회원은 COMPANY_SHARED(공공 + 회원 입력), 관리자 후보는 PUBLIC_ONLY(공공만). 승인 대기·다른 기업은 403.
 *       PUBLIC_ONLY 버전에는 회원 출처가 없으므로(3.13) 여기서 다시 거르지 않는다</li>
 *   <li>공개 프로필에는 회원 전용 항목 칸(값·NOT_ENTERED)을 넣지 않는다</li>
 *   <li>확정 버전이 아직 없으면 profileVersion null, 빈 섹션(수집 진행은 6.10)</li>
 *   <li>값은 저장 형식(날짜 YYYY-MM-DD, 일시 ISO UTC)이고 화면 표기는 FE가 한다</li>
 * </ul>
 */
@Service
public class CompanyProfileViewService {

	static final String NOT_ENTERED = "NOT_ENTERED";
	// 수행 실적 출처의 수집 상태 이름(SourceCoverage.source). 계약(G2B_CONTRACT)은 낙찰 수집 안에서 부르므로 따로 두지 않는다
	private static final List<String> PERFORMANCE_SOURCES = List.of(ProcurementProjects.SOURCE_TYPE,
		ProcurementProjects.RND_SOURCE_TYPE);

	// 월·회계연도 범위는 최신이 먼저다. 범위 없는 값(예: KIPRIS 확인 특허 목록)은 회원 입력 항목(itemKey)보다 먼저다
	private static final String FISCAL_YEAR = "fiscalYear";
	private static final List<String> DESCENDING_SCOPE_KEYS = List.of("month", FISCAL_YEAR);
	private static final Comparator<ProfileItem> SCOPE_ORDER = Comparator
		.comparing((ProfileItem item) -> !item.scope().isEmpty())
		.thenComparing((left, right) -> DESCENDING_SCOPE_KEYS.stream()
			.filter(key -> left.scope().containsKey(key) && right.scope().containsKey(key))
			.findFirst()
			.map(key -> right.scope().get(key).toString().compareTo(left.scope().get(key).toString()))
			.orElse(0))
		// 같은 월·연도 안(예: 같은 연도의 연결·별도)이나 월·연도가 없는 범위는 범위 값으로 순서를 고정한다
		.thenComparing(item -> item.scope().toString());

	private final MembershipQueryService memberships;
	private final CompanyRepository companies;
	private final CompanyProfileQueryService profiles;
	private final ProfileItemDetails details;
	private final PerformanceDetails performanceDetails;

	public CompanyProfileViewService(MembershipQueryService memberships, CompanyRepository companies,
		CompanyProfileQueryService profiles, ProfileItemDetails details, PerformanceDetails performanceDetails) {
		this.memberships = memberships;
		this.companies = companies;
		this.profiles = profiles;
		this.details = details;
		this.performanceDetails = performanceDetails;
	}

	@Transactional(readOnly = true)
	public ProfileView view(UUID userId, UUID companyId) {
		DataBasis dataBasis = memberships.requirePublicViewer(userId, companyId).dataBasis();
		String brn = companies.findById(companyId).map(Company::getBusinessRegistrationNo).orElse(null);
		Optional<CompanyProfileSnapshot> latest = profiles.findLatestProfile(companyId, dataBasis);
		Optional<PerformanceSnapshot> performance = latest.flatMap(profile ->
			profiles.findPerformanceSnapshot(companyId, dataBasis, profile.revisionId()));
		List<SourceCoverage> coverage = performance.map(PerformanceSnapshot::sourceCoverage).orElse(List.of());
		// 확정 전이면 빈 항목·사유로 같은 섹션 틀을 만든다
		Sections sections = latest
			.map(profile -> new Sections(profile, details.find(profile.items().stream().map(ProfileItem::itemId)
				.toList()), coverage, dataBasis == DataBasis.COMPANY_SHARED))
			.orElseGet(Sections::empty);
		return new ProfileView(brn, dataBasis,
			latest.map(CompanyProfileSnapshot::profileVersion).orElse(null),
			latest.map(CompanyProfileSnapshot::basisAt).orElse(null),
			performance.flatMap(CompanyProfileViewService::lastSyncAt).orElse(null),
			Stream.of(ProfileSections.values()).map(sections::of).toList(),
			performance.map(snapshot -> performanceView(companyId, snapshot)).orElse(PerformanceView.EMPTY));
	}

	// 출처별 수집 완료 시각 중 가장 늦은 것
	private static Optional<Instant> lastSyncAt(PerformanceSnapshot snapshot) {
		return snapshot.sourceCoverage().stream()
			.map(SourceCoverage::collectedAt)
			.filter(Objects::nonNull)
			.max(Comparator.naturalOrder());
	}

	// 실적을 조달·R&D·그 밖(회원 입력 등)으로 나눈다. 고정본 순서(확정 때 시작일 최신순)를 그대로 쓴다
	private PerformanceView performanceView(UUID companyId, PerformanceSnapshot snapshot) {
		Map<UUID, PerformanceDetails.Detail> extra = performanceDetails.find(companyId,
			snapshot.records().stream().map(PerformanceRecord::recordId).toList(), snapshot.basisAt());
		// 회원이 입력한 실적은 recordId가 6.11 항목 ID다. 고치거나 지울 수 있게 지금 최신 판을 붙인다
		Map<UUID, MemberItem> memberItems = details.latestMemberItems(companyId, snapshot.records().stream()
			.filter(record -> ProfileSourceTypes.USER_SUPPLEMENT.equals(record.sourceType()))
			.map(PerformanceRecord::recordId).toList());
		Map<RecordGroup, List<RecordView>> grouped = snapshot.records().stream()
			.map(record -> RecordView.of(record, extra.getOrDefault(record.recordId(),
				PerformanceDetails.Detail.NONE), memberItems.get(record.recordId())))
			.collect(Collectors.groupingBy(view -> RecordGroup.of(view.type())));
		List<CoverageView> sources = snapshot.sourceCoverage().stream()
			.filter(coverage -> PERFORMANCE_SOURCES.contains(coverage.source()))
			.map(CoverageView::of)
			.toList();
		return new PerformanceView(grouped.getOrDefault(RecordGroup.PROCUREMENT, List.of()),
			grouped.getOrDefault(RecordGroup.RND, List.of()), grouped.getOrDefault(RecordGroup.OTHER, List.of()),
			sources);
	}

	/**
	 * 한 버전의 항목·값 없음 사유를 섹션 단위로 나누는 도우미.
	 *
	 * @param shared 연결 회원(COMPANY_SHARED) 응답이면 true. 회원 전용 칸·NOT_ENTERED를 넣는다
	 */
	private record Sections(Map<String, List<ProfileItem>> byField, Map<String, MissingField> missing,
							Map<UUID, Detail> details, Map<String, SourceCoverage> coverage, boolean shared) {

		Sections(CompanyProfileSnapshot profile, Map<UUID, Detail> details, List<SourceCoverage> coverage,
			boolean shared) {
			this(profile.items().stream().collect(Collectors.groupingBy(ProfileItem::field)),
				profile.missingFields().stream().collect(Collectors.toMap(MissingField::field, field -> field,
					(first, second) -> first)), details,
				coverage.stream().collect(Collectors.toMap(SourceCoverage::source, source -> source,
					(first, second) -> first)), shared);
		}

		static Sections empty() {
			return new Sections(Map.of(), Map.of(), Map.of(), Map.of(), false);
		}

		SectionView of(ProfileSections section) {
			List<String> fields = section.fields().stream()
				.filter(field -> shared || !ProfileSections.MEMBER_ONLY.contains(field))
				.toList();
			// 회계연도가 있는 값(재무)은 연도별 묶음으로만, 나머지는 items로만 보낸다. 항목 순서는 그대로 유지한다
			List<ItemView> items = new ArrayList<>();
			Map<Integer, List<ItemView>> byYear = new TreeMap<>(Comparator.reverseOrder());
			fields.stream()
				.flatMap(field -> byField.getOrDefault(field, List.of()).stream().sorted(SCOPE_ORDER))
				.forEach(item -> {
					ItemView view = ItemView.of(item, details.getOrDefault(item.itemId(), Detail.NONE));
					if (item.scope().get(FISCAL_YEAR) instanceof Number year) {
						byYear.computeIfAbsent(year.intValue(), key -> new ArrayList<>()).add(view);
					} else {
						items.add(view);
					}
				});
			List<FiscalYearView> fiscalYears = byYear.entrySet().stream()
				.map(entry -> new FiscalYearView(entry.getKey(), entry.getValue()))
				.toList();
			List<MissingView> missingViews = fields.stream()
				.filter(field -> !byField.containsKey(field))
				.flatMap(field -> missingReason(field).map(reason -> new MissingView(field, reason)).stream())
				.toList();
			List<CoverageView> sources = section.sources().stream()
				.filter(coverage::containsKey)
				.map(source -> CoverageView.of(coverage.get(source)))
				.toList();
			return new SectionView(section.name(), items, fiscalYears, missingViews, sources);
		}

		// 공공 항목은 수집 사유, 회원 전용 항목은 입력 전(연결 회원 응답에만 남는다)
		private Optional<String> missingReason(String field) {
			if (missing.containsKey(field)) {
				return Optional.of(missing.get(field).reason().name());
			}
			return ProfileSections.MEMBER_ONLY.contains(field) && shared ? Optional.of(NOT_ENTERED) : Optional.empty();
		}
	}

	/**
	 * @param businessRegistrationNo 사업자등록번호 숫자 10자리(하이픈은 FE가 붙인다)
	 * @param profileVersion         053 revision_no. 확정 전이면 null
	 * @param basisAt                프로필 기준 시각. 확정 전이면 null
	 * @param lastSyncAt             출처별 수집 완료 시각 중 가장 늦은 것. 없으면 null
	 * @param sections               BASIC·WORKFORCE·PROCUREMENT·FINANCE·PATENTS 순서
	 * @param performance            수행 실적(사업 단위 목록이라 섹션과 따로 준다)
	 */
	public record ProfileView(String businessRegistrationNo, DataBasis dataBasis, Long profileVersion,
							  Instant basisAt, Instant lastSyncAt, List<SectionView> sections,
							  PerformanceView performance) {

		public ProfileView {
			sections = List.copyOf(sections);
		}
	}

	private enum RecordGroup {
		PROCUREMENT, RND, OTHER;

		static RecordGroup of(PerformanceType type) {
			return switch (type) {
				case PROCUREMENT_CONTRACT, PROCUREMENT_AWARD -> PROCUREMENT;
				case RND_PROJECT -> RND;
				case OTHER_PROJECT -> OTHER;
			};
		}
	}

	/**
	 * @param procurement 나라장터 계약·낙찰
	 * @param rnd         NTIS 국가 R&amp;D 과제
	 * @param other       그 밖의 실적(회원 직접 입력)
	 * @param sources     실적 출처별 수집 상태(0건이 정상인지 미수집인지 구분용)
	 */
	public record PerformanceView(List<RecordView> procurement, List<RecordView> rnd, List<RecordView> other,
								  List<CoverageView> sources) {

		static final PerformanceView EMPTY = new PerformanceView(List.of(), List.of(), List.of(), List.of());

		public PerformanceView {
			procurement = List.copyOf(procurement);
			rnd = List.copyOf(rnd);
			other = List.copyOf(other);
			sources = List.copyOf(sources);
		}
	}

	/**
	 * @param amount      amountScope가 COMPANY_SHARE면 이 기업 몫, TOTAL_CONTRACT면 전체 금액. 모르면 null
	 * @param totalAmount 전체 계약(과제) 금액. 모르면 null
	 * @param shareRate   지분율(0~100). 모르면 null
	 * @param contractNo  나라장터 확정 계약번호. 낙찰·R&amp;D면 null
	 * @param memberItem  회원이 입력한 실적이면 고치거나 지울 때(6.11) 쓰는 항목 ID·최신 판(recordId와 같은 항목). 그 밖은 null
	 */
	public record RecordView(UUID recordId, PerformanceType type, String title, String agencyName,
							 LocalDate startDate, LocalDate endDate, PartyRole partyRole, BigDecimal shareRate,
							 Long amount, AmountScope amountScope, AmountBasis amountBasis, Long totalAmount,
							 String contractNo, String sourceType, String sourceLabel, String verificationStatus,
							 MemberItem memberItem) {

		static RecordView of(PerformanceRecord record, PerformanceDetails.Detail detail, MemberItem memberItem) {
			return new RecordView(record.recordId(), record.type(), record.title(), record.agencyName(),
				record.startDate(), record.endDate(), record.partyRole(), record.shareRate(), record.amount(),
				record.amountScope(), record.amountBasis(), detail.totalAmount(), detail.contractNo(),
				record.sourceType(), ProfileSourceLabels.of(null, record.sourceType()),
				record.verificationStatus(), memberItem);
		}
	}

	/**
	 * @param reason        수집 사유(WINNER_ONLY: 대표 낙찰자 건만, SOURCE_DISABLED: 수집기·키 없음,
	 *                      PAGE_LIMIT_EXCEEDED: 건수가 많아 일부만 받음, 그 밖의 실패 코드 등)
	 * @param latestAttempt 이전 성공 자료를 보여주는 중에 그 뒤 시도가 실패·일부 수집이면 그 시도. 없으면 null
	 */
	public record CoverageView(String source, CollectionState state, String reason, Instant collectedAt,
							   Attempt latestAttempt) {

		static CoverageView of(SourceCoverage coverage) {
			return new CoverageView(coverage.source(), coverage.state(), coverage.reason(), coverage.collectedAt(),
				coverage.latestAttempt());
		}
	}

	/**
	 * @param items       회계연도가 없는 값
	 * @param fiscalYears 회계연도가 있는 값(재무)의 연도별 묶음, 최신 연도 먼저. 없으면 빈 목록
	 * @param missing     값이 없는 항목과 사유. 공공 항목은 수집 사유(SOURCE_NOT_PROVIDED·NO_RECORD·NOT_COLLECTED·
	 *                    COLLECTION_FAILED), 회원 전용 항목은 NOT_ENTERED(연결 회원 응답에만)
	 * @param sources     이 섹션 항목을 채우는 공공 출처의 수집 상태(일부만 받았거나 최근 수집이 실패했는지 안내용).
	 *                    회원 입력 전용 섹션(재무)은 빈 목록
	 */
	public record SectionView(String code, List<ItemView> items, List<FiscalYearView> fiscalYears,
							  List<MissingView> missing, List<CoverageView> sources) {

		public SectionView {
			items = List.copyOf(items);
			fiscalYears = List.copyOf(fiscalYears);
			missing = List.copyOf(missing);
			sources = List.copyOf(sources);
		}
	}

	/**
	 * @param items 그 회계연도의 값. 섹션 항목 순서(매출 → 영업이익 → …), 같은 항목의 연결·별도는 scope.consolidation으로 구분
	 */
	public record FiscalYearView(int fiscalYear, List<ItemView> items) {

		public FiscalYearView {
			items = List.copyOf(items);
		}
	}

	/**
	 * @param sourceLabel   출처 표시 이름
	 * @param lastCheckedAt 공공 값은 관측 시각, 회원 값은 제출 시각
	 * @param updatedBy     회원 값의 입력자. 공공 값이면 null(공개 프로필에는 회원 값이 없다)
	 * @param updatedAt     회원 값의 입력 시각. 공공 값이면 null
	 * @param memberItem    회원 입력 값을 고치거나 지울 때(6.11) 쓰는 항목 ID·최신 판. 대표·보조·충돌 어느 쪽이든 회원 값이 있으면 있다.
	 *                      공공 값만이면 null. itemId(대표값 번호)는 6.11에 쓰지 않는다
	 */
	public record ItemView(UUID itemId, String field, Map<String, Object> scope, Object value, String sourceType,
						   String sourceLabel, LocalDate effectiveDate, Instant lastCheckedAt,
						   String verificationStatus, String resolutionStatus, UpdatedBy updatedBy,
						   Instant updatedAt, ConflictView conflict, MemberItem memberItem) {

		static ItemView of(ProfileItem item, Detail detail) {
			boolean member = detail.authorName() != null;
			return new ItemView(item.itemId(), item.field(), item.scope(), item.value(), item.sourceType(),
				ProfileSourceLabels.of(item.field(), item.sourceType()), item.effectiveDate(), detail.lastCheckedAt(),
				item.verificationStatus(), item.resolutionStatus() == null ? null : item.resolutionStatus().name(),
				member ? new UpdatedBy(detail.authorName()) : null, member ? detail.lastCheckedAt() : null,
				ConflictView.of(item.field(), detail.conflict()), detail.memberItem());
		}
	}

	public record UpdatedBy(String name) {
	}

	/**
	 * 충돌 항목 안내. value는 대표값이고 이것은 대표값이 아닌 쪽이다.
	 *
	 * @param code             PUBLIC_REQUIRED(판정 직결 항목이라 공공 값을 대표로 둠, 회원 값과 다름) 또는
	 *                         PUBLIC_CHANGED_AFTER_CONFIRM(회원 확인값을 대표로 두지만 공공 값이 달라 다시 확인 필요)
	 * @param otherUpdatedBy   다른 쪽이 회원 값이면 입력자, 공공 값이면 null
	 */
	public record ConflictView(String code, Object otherValue, String otherSourceLabel, Instant otherCheckedAt,
							   UpdatedBy otherUpdatedBy) {

		static ConflictView of(String field, ProfileItemDetails.Conflict conflict) {
			if (conflict == null) {
				return null;
			}
			return new ConflictView(conflict.code(), conflict.otherValue(),
				ProfileSourceLabels.of(field, conflict.otherSourceType()), conflict.otherCheckedAt(),
				conflict.otherAuthorName() == null ? null : new UpdatedBy(conflict.otherAuthorName()));
		}
	}

	public record MissingView(String field, String reason) {
	}
}
