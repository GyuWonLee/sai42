package a509.sai42.company.profile;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.idempotency.RequestHasher;
import a509.sai42.collection.SyncJobService;
import a509.sai42.collection.SyncJobService.JobSummary;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.company.api.MissingField;
import a509.sai42.company.api.PerformanceRecord;
import a509.sai42.company.api.PerformanceRecord.AmountBasis;
import a509.sai42.company.api.PerformanceRecord.AmountComposition;
import a509.sai42.company.api.PerformanceRecord.AmountLine;
import a509.sai42.company.api.PerformanceRecord.CompletionStatus;
import a509.sai42.company.api.PerformanceRecord.LinkStatus;
import a509.sai42.company.api.PerformanceRecord.PeriodStatus;
import a509.sai42.company.api.PerformanceRecord.AmountScope;
import a509.sai42.company.api.PerformanceRecord.AgencyKind;
import a509.sai42.company.api.PerformanceRecord.ResearchDetails;
import a509.sai42.company.api.PerformanceRecord.PartyRole;
import a509.sai42.company.api.PerformanceRecord.PerformanceType;
import a509.sai42.company.api.MissingField.Reason;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.api.SourceCoverage;
import a509.sai42.company.api.SourceCoverage.Attempt;
import a509.sai42.company.api.SourceCoverage.CollectionState;
import a509.sai42.company.profile.ProfileChangeOutbox.Cause;
import a509.sai42.company.profile.EmployeeCountSelection.Dated;
import a509.sai42.company.profile.EmployeeCountSelection.Option;
import a509.sai42.company.profile.EmployeeCountSelection.Source;
import a509.sai42.company.profile.collect.NtisProjectCollector;
import a509.sai42.company.profile.collect.PatentObservations;
import a509.sai42.company.profile.collect.ProcurementProjects;
import a509.sai42.company.profile.sync.ProfileSource;
import a509.sai42.company.profile.SupplementRepository.ActiveSupplement;
import a509.sai42.company.profile.sync.ProfileSyncSources;
import a509.sai42.integration.ntis.NtisProjectClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

/**
 * 프로필 확정(ERD 051~056). 수집된 공통 관측(049)에서 항목별 대표값을 고르고, 근거와 고정본을 붙여 확정 버전을 만든다.
 * <ul>
 *   <li>후보: 같은 (field, scope)에서 출처 유형별 최신 관측 1건. 이전 관측은 이력으로 남긴다</li>
 *   <li>대표값(정책 resolution-v1): 항목별 출처 우선순위에서 값이 있는(PRESENT) 첫 관측. 다른 공공 값은 052 CONFLICTING,
 *       같은 값은 SUPPORTING으로 함께 남긴다(공공끼리는 우선순위로 정하므로 RESOLVED). 값이 있는 관측이 없으면 INSUFFICIENT</li>
 *   <li>회원 보완값(050)은 COMPANY_SHARED에만 넣는다. 공공 값이 없으면 회원 값(USER_SUPPLEMENT), 같으면 공공 값,
 *       다르면 판정 직결 항목은 공공 값 + CONFLICT({@value #PUBLIC_REQUIRED}), 그 밖은 회원 값(MANUAL_REVIEW)이며
 *       회원이 확인한 공공 값이 지금 공공 값과 같을 때만 RESOLVED, 아니면 CONFLICT({@value #PUBLIC_CHANGED_AFTER_CONFIRM})</li>
 *   <li>버전: 기업 행을 잠근 뒤(ERD 5.3) revision_no = 기업 전체 최대값 + 1. PUBLIC_ONLY는 항상,
 *       COMPANY_SHARED는 연결된(CONNECTED) 회원·관리자가 있을 때만 만든다</li>
 *   <li>근거: 대표값의 PRIMARY 관측마다 055 1건(같은 관측의 기존 055는 재사용)과 버전별 056</li>
 *   <li>고정본(053 frozen_inputs_json): 항목 사전 버전, 출처별 수집 상태, 값 없음 사유, 수행 이력(커밋 8 전에는 빈 목록)</li>
 *   <li>재분석 요청: 같은 트랜잭션에서 {@link ProfileChangeOutbox}로 기록(내용이 바뀐 버전·대상이 있는 근거 범위만)</li>
 * </ul>
 * 수집 상태 사유(SourceCoverage.reason): IN_PROGRESS(수집 중·재시도 대기), NOT_REQUESTED(수집 요청 없음),
 * SOURCE_DISABLED(수집기 미설정), 실패·부분 완료는 작업 오류 코드(예: LOOKUP_FAILED). 정상 완료인 G2B_AWARD는
 * WINNER_ONLY(대표 낙찰자로 참여한 건만, 공동수급 구성원으로만 참여한 건은 없음).
 * 언제 확정할지는 호출자가 정한다(수집 후 자동 확정은 {@link ProfileFinalizeWorker}).
 */
@Service
public class ProfileFinalizer {

	// 053 change_reason: 후보만 있던 기업에 최초 관리자가 생겨 다시 확정
	public static final String FIRST_ADMIN_CONFIRMED = "FIRST_ADMIN_CONFIRMED";
	static final String RESOLUTION_POLICY = "resolution-v1";
	static final String IN_PROGRESS = "IN_PROGRESS";
	static final String NOT_REQUESTED = "NOT_REQUESTED";
	static final String SOURCE_DISABLED = "SOURCE_DISABLED";
	static final String COLLECTION_FAILED = "COLLECTION_FAILED";
	// 정상 완료여도 범위에 한계가 있는 출처의 완료 근거 요약(SourceCoverage.reason)
	static final String WINNER_ONLY = "WINNER_ONLY";
	private static final Map<String, String> SUCCESS_NOTES = Map.of("G2B_AWARD", WINNER_ONLY);
	// 회원 값과 공공 값이 다를 때의 CONFLICT 사유(051 conflict_code, 조회가 안내에 쓴다)
	static final String PUBLIC_REQUIRED = "PUBLIC_REQUIRED";
	static final String PUBLIC_CHANGED_AFTER_CONFIRM = "PUBLIC_CHANGED_AFTER_CONFIRM";
	// 판정에 직결돼 회원이 입력해도 공공 값을 대표로 두는 항목
	private static final Set<String> PUBLIC_REQUIRED_FIELDS = Set.of(ProfileFields.COMPANY_NAME,
		ProfileFields.BUSINESS_STATUS, ProfileFields.SANCTION_STATUS, ProfileFields.PROCUREMENT_REGISTRATION);
	// 회원이 입력한 수행 이력 항목(6.11 PROJECT_HISTORY). 프로필 항목이 아니라 실적 목록으로 간다
	private static final String MEMBER_PROJECT_FIELD = "project";
	/**
	 * 회원 수행 이력 유형(projectType, 선택) → 실적 유형. 입력 검사(SupplementFields)도 이 목록을 쓴다. 없으면 그 밖의 실적이다.
	 */
	public static final Map<String, PerformanceType> MEMBER_PROJECT_TYPES = Map.of(
		"PROCUREMENT", PerformanceType.PROCUREMENT_CONTRACT, "RND", PerformanceType.RND_PROJECT,
		"OTHER", PerformanceType.OTHER_PROJECT);
	// 회원 실적 입력의 완료 상태 값(6.11 project.completionStatus, 010 판정). USER_CONFIRMED_COMPLETED는 명세 예시에
	// 있던 이전 값이라 COMPLETED로 받는다
	public static final Map<String, CompletionStatus> MEMBER_COMPLETION_STATUSES = Map.of(
		"IN_PROGRESS", CompletionStatus.IN_PROGRESS, "COMPLETED", CompletionStatus.COMPLETED,
		"STOPPED", CompletionStatus.STOPPED, "USER_CONFIRMED_COMPLETED", CompletionStatus.COMPLETED);
	// 회원 보완값의 051 normalization_version(공공 관측의 SourceRecords와 같은 판)
	private static final String SUPPLEMENT_NORMALIZATION = "v1";

	private static final String PROFILE_SCHEMA_VERSION = "1";
	// 값이 없는 대표값(INSUFFICIENT)의 value_json. 051은 JSON null을 허용하지 않는다
	private static final String NOT_PROVIDED_VALUE = "{\"valueStatus\":\"NOT_PROVIDED\"}";
	private static final String NTS = "NTS_BUSINESS_STATUS";
	private static final String FSC = "FSC_CORP_OUTLINE";
	private static final String G2B_VENDOR = "G2B_VENDOR";
	private static final String G2B_SANCTION = "G2B_SANCTION";
	private static final String NPS = "NPS_WORKPLACE";
	private static final String KIPRIS = "KIPRIS_PATENT";
	private static final String EMPTY_SCOPE = "{}";

	// 054 display_order. 항목 사전 v2 순서 뒤에 v3 키(화면 섹션 배치는 117 조회가 따로 정한다)
	private static final List<String> FIELD_ORDER = List.of(ProfileFields.COMPANY_NAME,
		ProfileFields.BUSINESS_REGISTRATION_NO, ProfileFields.BUSINESS_STATUS, ProfileFields.ESTABLISHED_DATE,
		ProfileFields.HEADQUARTERS_REGION, ProfileFields.BRANCH_REGIONS, ProfileFields.COMPANY_SIZE,
		ProfileFields.EMPLOYEE_COUNT, ProfileFields.NPS_SUBSCRIBER_COUNT, ProfileFields.ANNUAL_REVENUE,
		ProfileFields.CAPITAL_AMOUNT, ProfileFields.TOTAL_ASSETS, ProfileFields.TOTAL_LIABILITIES,
		ProfileFields.TOTAL_EQUITY, ProfileFields.CREDIT_RATING, ProfileFields.INDUSTRY_CODES, ProfileFields.LICENSES,
		ProfileFields.PROCUREMENT_REGISTRATION, ProfileFields.SUPPLY_PRODUCTS, ProfileFields.SANCTION_STATUS,
		ProfileFields.CERTIFICATIONS, ProfileFields.PATENTS, ProfileFields.SW_ENGINEER_COUNT,
		ProfileFields.QUALIFIED_STAFF_COUNT,
		ProfileFields.REPRESENTATIVE_NAME, ProfileFields.CORPORATE_REGISTRATION_NO, ProfileFields.LISTING_STATUS,
		ProfileFields.ENGLISH_NAME, ProfileFields.HEADQUARTERS_ADDRESS, ProfileFields.HOMEPAGE_URL,
		ProfileFields.TAX_TYPE, ProfileFields.BUSINESS_STATUS_DETAIL, ProfileFields.BUSINESS_DIVISION,
		ProfileFields.MANUFACTURING_DIVISION, ProfileFields.OPERATING_INCOME, ProfileFields.NET_INCOME);

	// 금융위가 주고, 금융위에 자료가 없는 기업은 나라장터가 대신 주는 기본 정보(항목 사전 v3)
	private static final FieldRule FSC_THEN_G2B = FieldRule.of("OTHER", FSC, G2B_VENDOR);

	// 공공 출처로 수집하는 항목(resolution-v1). 여기 없는 항목은 최신 관측을 쓰고 값 없음 사유를 만들지 않는다
	private static final Map<String, FieldRule> RULES = Map.ofEntries(
		Map.entry(ProfileFields.BUSINESS_STATUS, FieldRule.of("REGISTRATION", NTS)),
		Map.entry(ProfileFields.COMPANY_NAME, FieldRule.of("OTHER", FSC, G2B_VENDOR)),
		Map.entry(ProfileFields.ESTABLISHED_DATE, FieldRule.of("OTHER", FSC, G2B_VENDOR)),
		Map.entry(ProfileFields.COMPANY_SIZE, FieldRule.of("OTHER", FSC)),
		// 나라장터는 지역 코드까지 주고 금융위는 이름만 준다
		Map.entry(ProfileFields.HEADQUARTERS_REGION, FieldRule.of("OTHER", G2B_VENDOR, FSC)),
		Map.entry(ProfileFields.EMPLOYEE_COUNT, FieldRule.of("WORKFORCE", G2B_VENDOR)),
		Map.entry(ProfileFields.NPS_SUBSCRIBER_COUNT, FieldRule.of("WORKFORCE", NPS)),
		Map.entry(ProfileFields.INDUSTRY_CODES, FieldRule.of("REGISTRATION", G2B_VENDOR)),
		Map.entry(ProfileFields.PROCUREMENT_REGISTRATION, FieldRule.of("REGISTRATION", G2B_VENDOR)),
		Map.entry(ProfileFields.SUPPLY_PRODUCTS, FieldRule.of("REGISTRATION", G2B_VENDOR)),
		// 제재는 나라장터 사용자정보 서비스(관측 출처 G2B_VENDOR)의 별도 수집 작업(G2B SANCTION)이다
		Map.entry(ProfileFields.SANCTION_STATUS,
			new FieldRule("REGISTRATION", List.of(G2B_VENDOR), List.of(G2B_SANCTION))),
		// 빈 범위는 특허고객번호로 받은 KIPRIS 등록 특허, 범위 itemKey는 회원 직접 입력(근거 PATENT)
		Map.entry(ProfileFields.PATENTS, FieldRule.of("PATENT", KIPRIS)),
		// 항목 사전 v3 기본 정보. 금융위에 자료가 없는 기업은 나라장터 값을 쓴다
		Map.entry(ProfileFields.REPRESENTATIVE_NAME, FSC_THEN_G2B),
		Map.entry(ProfileFields.CORPORATE_REGISTRATION_NO, FieldRule.of("REGISTRATION", FSC)),
		Map.entry(ProfileFields.LISTING_STATUS, FieldRule.of("OTHER", FSC)),
		Map.entry(ProfileFields.ENGLISH_NAME, FSC_THEN_G2B),
		Map.entry(ProfileFields.HEADQUARTERS_ADDRESS, FSC_THEN_G2B),
		Map.entry(ProfileFields.HOMEPAGE_URL, FSC_THEN_G2B),
		Map.entry(ProfileFields.BUSINESS_DIVISION, FieldRule.of("REGISTRATION", G2B_VENDOR)),
		Map.entry(ProfileFields.MANUFACTURING_DIVISION, FieldRule.of("REGISTRATION", G2B_VENDOR)),
		// 나라장터에 지사로 등록한 주소만 공공 출처다(본사 등록이면 지점 관측이 없어 자료 없음)
		Map.entry(ProfileFields.BRANCH_REGIONS, FieldRule.of("OTHER", G2B_VENDOR)),
		Map.entry(ProfileFields.TAX_TYPE, FieldRule.of("REGISTRATION", NTS)),
		Map.entry(ProfileFields.BUSINESS_STATUS_DETAIL, FieldRule.of("REGISTRATION", NTS)));

	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper jsonMapper;
	private final Clock clock;
	private final SyncJobService syncJobs;
	private final ProfileSyncSources sources;
	private final ProfileChangeOutbox outbox;
	private final SupplementRepository supplements;
	private final PatentRecordRepository patentRepository;
	private final RndYearRecordRepository rndYears;
	private final CollectionJobRepository collectionJobs;
	private final EmployeeCountHistoryRepository employeeCountHistory;

	public ProfileFinalizer(NamedParameterJdbcTemplate jdbc, JsonMapper jsonMapper, Clock clock,
		SyncJobService syncJobs, ProfileSyncSources sources, ProfileChangeOutbox outbox,
		SupplementRepository supplements, PatentRecordRepository patentRepository,
		RndYearRecordRepository rndYears, CollectionJobRepository collectionJobs,
		EmployeeCountHistoryRepository employeeCountHistory) {
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
		this.clock = clock;
		this.syncJobs = syncJobs;
		this.sources = sources;
		this.outbox = outbox;
		this.supplements = supplements;
		this.patentRepository = patentRepository;
		this.rndYears = rndYears;
		this.collectionJobs = collectionJobs;
		this.employeeCountHistory = employeeCountHistory;
	}

	/**
	 * 현재 관측으로 근거 범위별 확정 버전을 만든다. PUBLIC_ONLY를 먼저 만든다.
	 *
	 * @param changeReason 053 change_reason. 예: PROFILE_SYNC
	 * @return 만든 버전(PUBLIC_ONLY 1개, 연결 회원이 있으면 COMPANY_SHARED 1개 더)
	 */
	@Transactional
	public List<FinalizedRevision> finalizeProfile(UUID companyId, String changeReason) {
		return finalizeProfile(companyId, changeReason, null);
	}

	/**
	 * 회원 변경(직접 보완 등)으로 다시 확정한다. 재분석 요청의 요청자가 그 회원이다(6.20 조회 권한).
	 *
	 * @param requestedBy 변경한 회원. 시스템 변경이면 null
	 */
	@Transactional
	public List<FinalizedRevision> finalizeProfile(UUID companyId, String changeReason, UUID requestedBy) {
		return finalizeProfile(companyId, changeReason, requestedBy, false);
	}

	/**
	 * 회원 변경(보완값 입력·수정·삭제, 자동 수집 항목 삭제, 후보 확인) 뒤 다시 확정하고 연결 회원용 버전의 재분석 요청 ID를 돌려준다.
	 *
	 * @param removed 근거를 지운 변경이면 true(재분석 요청 REMOVED)
	 * @return 연결 회원용 재분석 요청 ID. 내용이 같아 보내지 않았으면 null
	 */
	@Transactional
	public UUID finalizeForMemberChange(UUID companyId, String changeReason, UUID requestedBy, boolean removed) {
		return sharedDispatch(finalize(companyId, changeReason, requestedBy, removed, null));
	}

	/**
	 * 회원 변경 뒤 다시 확정하되 재분석 요청의 원인·변경 자원을 지정한다(예: 문서 값 확인 → COMPANY_EVIDENCE_CONFIRMED).
	 *
	 * @return 연결 회원용 재분석 요청 ID. 내용이 같아 보내지 않았으면 null
	 */
	@Transactional
	public UUID finalizeForMemberChange(UUID companyId, String changeReason, UUID requestedBy, Cause cause) {
		return sharedDispatch(finalize(companyId, changeReason, requestedBy, false, Objects.requireNonNull(cause)));
	}

	/**
	 * 관리자 후보만 있던 기업에 최초 관리자가 생겼다(운영자 승인, 후보 있는 기업에 자동 확인 가입). 연결 회원이 없어 연결 회원용
	 * (COMPANY_SHARED) 판이 없으므로, 공개 프로필이 이미 확정돼 있으면 바로 다시 확정해 새 관리자가 빈 프로필을 보지 않게 하고
	 * 연결 회원용 재분석을 요청한다. 새 기업처럼 아직 확정 전이면 첫 수집이 끝날 때 만든다. 호출자 트랜잭션 안에서 부른다.
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public void finalizeForFirstAdmin(UUID companyId, UUID adminUserId) {
		boolean built = Boolean.TRUE.equals(jdbc.queryForObject("""
			SELECT EXISTS (SELECT 1 FROM company_profile_revisions
			               WHERE company_id = :companyId AND data_basis = 'PUBLIC_ONLY' AND profile_status = 'FINALIZED')
			""", new MapSqlParameterSource("companyId", companyId), Boolean.class));
		if (built) {
			finalizeProfile(companyId, FIRST_ADMIN_CONFIRMED, adminUserId);
		}
	}

	private static UUID sharedDispatch(List<FinalizedRevision> finalized) {
		return finalized.stream().filter(revision -> revision.dataBasis() == DataBasis.COMPANY_SHARED)
			.map(FinalizedRevision::dispatchRequestId).filter(Objects::nonNull).findFirst().orElse(null);
	}

	/**
	 * @param removed 근거를 지운 변경(직접 보완 삭제 등)이면 true. 재분석 요청이 REMOVED다(무효화 10.2는 호출한 쪽이 먼저 한다)
	 */
	@Transactional
	public List<FinalizedRevision> finalizeProfile(UUID companyId, String changeReason, UUID requestedBy,
		boolean removed) {
		return finalize(companyId, changeReason, requestedBy, removed, null);
	}

	// cause가 null이면 프로필 변경(COMPANY_PROFILE_CHANGED)으로 재분석을 요청한다
	private List<FinalizedRevision> finalize(UUID companyId, String changeReason, UUID requestedBy, boolean removed,
		Cause cause) {
		lockCompany(companyId);
		Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
		List<SourceCoverage> coverage = coverage(companyId, now);
		// 프로필 항목만 대표값을 고른다(수행 이력 관측 등은 제외). 특허는 특허별 관측(내부 항목 patent)으로 따로 만든다
		List<Candidate> observations = latestObservations(companyId).stream()
			.filter(candidate -> FIELD_ORDER.contains(candidate.field()) && !ProfileFields.PATENTS.equals(candidate.field()))
			.toList();
		List<Candidate> patentRecords = patentRecords(companyId);
		// R&D 과제는 가장 최근 성공한 NTIS 수집의 관측만 쓴다(그 수집에 없는 예전 묶음·연도별 키는 새 확정에서 빠진다)
		UUID ntisJob = collectionJobs.latestSucceededJobId(companyId, NtisProjectClient.SOURCE, null).orElse(null);
		List<Performance> performances = performances(companyId, now, ntisJob);
		Map<String, RndYearRecordRepository.YearRecord> rndYearRecords = ntisJob == null ? Map.of()
			: rndYears.findByJob(companyId, ntisJob);
		List<FinalizedRevision> finalized = new ArrayList<>();
		finalized.add(finalizeBasis(companyId, DataBasis.PUBLIC_ONLY,
			withPatents(withEmployeeCount(companyId, resolve(observations), observations), patentRecords),
			performances, rndYearRecords, List.of(), coverage, now, changeReason, requestedBy, removed, cause));
		if (hasConnectedMember(companyId)) {
			// 회원 보완값은 연결 회원용에만 넣는다(공개 프로필은 공공 값만, 3.13). 수행 이력 입력은 실적 목록으로 간다.
			// 회원이 입력한 특허는 입력마다 범위(itemKey)가 달라 KIPRIS 확인 목록(빈 범위)과 섞이지 않는 별도 항목이다
			List<ActiveSupplement> active = supplements.findActive(companyId);
			List<Candidate> shared = new ArrayList<>(observations);
			active.stream().filter(supplement -> FIELD_ORDER.contains(supplement.field())).map(Candidate::of)
				.forEach(shared::add);
			List<ActiveSupplement> memberProjects = active.stream()
				.filter(supplement -> MEMBER_PROJECT_FIELD.equals(supplement.field())).toList();
			// 수행 이력 출처는 모두 수집 상태에 있어야 한다(3.13). 회원 입력은 최근 입력 시각에 수집을 마친 것으로 본다
			List<SourceCoverage> sharedCoverage = new ArrayList<>(coverage);
			memberProjects.stream().map(ActiveSupplement::submittedAt).max(Instant::compareTo)
				.ifPresent(latest -> sharedCoverage.add(new SourceCoverage(ProfileSourceTypes.USER_SUPPLEMENT,
					CollectionState.SUCCEEDED, latest, null, null, null, null)));
			finalized.add(finalizeBasis(companyId, DataBasis.COMPANY_SHARED,
				withPatents(withEmployeeCount(companyId, resolve(shared), shared), patentRecords),
				performances, rndYearRecords, memberProjects, sharedCoverage, now, changeReason, requestedBy, removed,
				cause));
		}
		return finalized;
	}

	/**
	 * 지금 확정한다면 고를 공공 대표값(같은 항목·범위, 출처 우선순위 그대로). 회원 입력값이 공공 값과 다른지 볼 때 쓴다.
	 *
	 * @param scopeJson 범위(JSON 객체 문자열). 범위 비교는 관측과 같은 fn_scope_key로 한다
	 * @return 값이 있는 공공 대표값. 없으면 empty
	 */
	@Transactional(readOnly = true)
	public Optional<PublicValue> currentPublicValue(UUID companyId, String field, String scopeJson) {
		List<Candidate> group = latestObservations(companyId, field, scopeJson);
		if (group.isEmpty()) {
			return Optional.empty();
		}
		Resolution resolution = resolvePublic(group);
		if (!"RESOLVED".equals(resolution.status())) {
			return Optional.empty();
		}
		Candidate primary = resolution.primary();
		return Optional.of(new PublicValue(primary.id(), primary.valueJson(), primary.sourceType(),
			primary.basisDate()));
	}

	/**
	 * 회원이 입력한 수행 이력(6.11 PROJECT_HISTORY) 하나. 항목 ID가 실적 ID이고(수정해도 같다) 검증 전이다.
	 * 금액이 있으면 회원이 적은 금액(SOURCE_STATED)이고 귀속 범위는 입력값, 없으면 UNKNOWN이다.
	 * 유형(projectType)은 PROCUREMENT → 조달 계약, RND → R&amp;D 과제, 그 밖·없음 → 그 밖의 실적이다.
	 * 지분율은 입력값 그대로 두고 금액 계산(COMPUTED_FROM_SHARE)에는 쓰지 않는다(검증된 지분율만 계산에 쓴다).
	 * 계약일·완료 상태·완료일(010 판정)은 입력값 그대로다. 완료일은 완료 상태가 COMPLETED일 때만 넘긴다.
	 */
	private PerformanceRecord memberProject(ActiveSupplement project, List<UUID> evidenceIds) {
		JsonNode value = jsonMapper.readTree(project.valueJson());
		boolean hasAmount = value.path("amount").isIntegralNumber();
		String scope = value.path("amountScope").asString(null);
		AmountScope amountScope = hasAmount && scope != null && List.of("TOTAL_CONTRACT", "COMPANY_SHARE")
			.contains(scope) ? AmountScope.valueOf(scope) : AmountScope.UNKNOWN;
		String role = value.path("partyRole").asString(null);
		PartyRole partyRole = role != null && Arrays.stream(PartyRole.values())
			.anyMatch(known -> known.name().equals(role)) ? PartyRole.valueOf(role) : null;
		PerformanceType type = MEMBER_PROJECT_TYPES.getOrDefault(value.path("projectType").asString(""),
			PerformanceType.OTHER_PROJECT);
		JsonNode share = value.path("shareRate");
		BigDecimal shareRate = share.isNumber() ? share.decimalValue() : null;
		// 검사 전에 저장된 다른 완료 상태 값은 모름(null)으로 본다
		CompletionStatus completionStatus = MEMBER_COMPLETION_STATUSES.get(value.path("completionStatus").asString(""));
		return new PerformanceRecord(project.itemId(), type, value.path("title").asString(),
			value.path("client").asString(null), hasAmount ? value.path("amount").asLong() : null,
			hasAmount ? "KRW" : null, date(value.path("periodStart")), date(value.path("periodEnd")),
			ProfileSourceTypes.USER_SUPPLEMENT, DbCompanyProfileQueryService.UNVERIFIED, partyRole, shareRate, amountScope,
			hasAmount ? AmountBasis.SOURCE_STATED : AmountBasis.NONE,
			hasAmount ? ProfileSourceTypes.USER_SUPPLEMENT : null, hasAmount ? project.submittedAt() : null,
			evidenceIds, null, null, null, null, date(value.path("contractDate")), completionStatus,
			completionStatus == CompletionStatus.COMPLETED ? date(value.path("completedDate")) : null);
	}

	private static LocalDate date(JsonNode node) {
		return node.isString() ? LocalDate.parse(node.asString()) : null;
	}

	// 수행 이력 관측(조달·R&D, 프로젝트마다 최신 1건, 확정 시각까지). 시작일 최신순
	/**
	 * @param ntisJob 가장 최근 성공한 NTIS 수집 작업. 없으면 R&amp;D 과제를 넣지 않는다
	 */
	private List<Performance> performances(UUID companyId, Instant basisAt, UUID ntisJob) {
		return jdbc.query("""
			SELECT DISTINCT ON (o.field_code, o.scope_key) o.id, o.field_code, o.scope_json::text AS scope_json,
			       o.value_json::text AS value_json, o.basis_date, o.verification_status, o.observed_at
			FROM source_observations o
			WHERE o.company_id = :companyId AND o.field_code IN (:fields) AND o.value_status = 'PRESENT'
			  AND o.observed_at <= :basisAt
			  AND (o.field_code <> :rnd OR o.api_call_id IN (
			      SELECT a.id FROM api_call a WHERE a.external_api_sync_job_id = CAST(:ntisJob AS uuid)))
			  AND %s AND %s AND %s
			ORDER BY o.field_code, o.scope_key, o.observed_at DESC, o.id DESC
			""".formatted(ProfileExclusionRepository.notExcluded("PERFORMANCE_RECORD", ProfileExclusionRepository.PERFORMANCE_KEY),
			ProfileExclusionRepository.notExcludedSeries(), PublicDataCutoff.observationAfter("o")),
			new MapSqlParameterSource().addValue("companyId", companyId)
			.addValue("fields", List.of(ProcurementProjects.PERFORMANCE_FIELD, ProcurementProjects.RND_FIELD))
			.addValue("rnd", ProcurementProjects.RND_FIELD)
			.addValue("ntisJob", ntisJob)
			.addValue("basisAt", Timestamp.from(basisAt)),
			(rs, rowNum) -> {
				Date basisDate = rs.getDate("basis_date");
				JsonNode value = jsonMapper.readTree(rs.getString("value_json"));
				JsonNode composition = value.path("amountComposition");
				JsonNode research = value.path("research");
				return new Performance(rs.getObject("id", UUID.class), rs.getString("field_code"),
					rs.getString("scope_json"), rs.getString("value_json"),
					basisDate == null ? null : basisDate.toLocalDate(), rs.getString("verification_status"),
					rs.getTimestamp("observed_at").toInstant(), value, composition.isObject()
						? jsonMapper.treeToValue(composition, AmountComposition.class) : null,
					research.isObject() ? jsonMapper.treeToValue(research, ResearchDetails.class) : null);
			}).stream()
			.sorted(Comparator.comparing((Performance performance) -> performance.record(List.of()).startDate(),
					Comparator.nullsLast(Comparator.reverseOrder()))
				.thenComparing(performance -> performance.record(List.of()).recordId()))
			.toList();
	}

	/**
	 * 기업 행 잠금(ERD 5.3, 확정과 같은 잠금). 회원 변경이 공공 값을 확인한 뒤 확정까지 같은 잠금 아래서 하도록 먼저 잡는다.
	 * 같은 트랜잭션에서 다시 잡아도 된다.
	 */
	@Transactional
	public void lockCompany(UUID companyId) {
		List<UUID> locked = jdbc.queryForList("SELECT id FROM companies WHERE id = :id FOR UPDATE",
			new MapSqlParameterSource("id", companyId), UUID.class);
		if (locked.isEmpty()) {
			throw new IllegalArgumentException("기업이 없습니다: " + companyId);
		}
	}

	private boolean hasConnectedMember(UUID companyId) {
		return Boolean.TRUE.equals(jdbc.queryForObject("SELECT " + ConnectedMembers.exists(":companyId"),
			new MapSqlParameterSource("companyId", companyId), Boolean.class));
	}

	private List<Candidate> latestObservations(UUID companyId) {
		return latestObservations(companyId, null, null);
	}

	// 출처 유형별 최신 관측. (field, scope_key, 출처 유형)마다 1건. field를 주면 그 항목·범위만.
	// 후보(048)에서 나온 관측은 그 후보가 승인돼 있을 때만 쓴다(국민연금 사업장을 거절하면 모든 월 값이 빠진다).
	// 회원이 지운 항목 값(company_profile_exclusions PROFILE_VALUE)은 다시 수집해도 뺀다
	private List<Candidate> latestObservations(UUID companyId, String field, String scopeJson) {
		List<Candidate> all = jdbc.query("""
			SELECT o.id, o.field_code, o.scope_json::text AS scope_json, o.scope_key, o.value_json::text AS value_json,
			       o.value_status, o.verification_status, o.basis_date, o.unit, o.normalization_version,
			       a.source_system, a.service_name
			FROM source_observations o
			JOIN api_call a ON a.id = o.api_call_id
			LEFT JOIN company_match_candidates c ON c.id = o.company_match_candidate_id
			WHERE o.company_id = :companyId
			  AND (o.company_match_candidate_id IS NULL OR c.review_status = 'APPROVED')
			  AND %s AND %s%s
			ORDER BY o.observed_at DESC, o.id DESC
			""".formatted(ProfileExclusionRepository.notExcluded("PROFILE_VALUE", ProfileExclusionRepository.VALUE_KEY),
			PublicDataCutoff.observationAfter("o"),
			field == null ? "" : " AND o.field_code = :field AND o.scope_key = fn_scope_key(CAST(:scope AS jsonb))"),
			new MapSqlParameterSource().addValue("companyId", companyId).addValue("field", field)
				.addValue("scope", scopeJson), (rs, rowNum) -> {
			Date basisDate = rs.getDate("basis_date");
			return new Candidate(rs.getObject("id", UUID.class), rs.getString("field_code"),
				rs.getString("scope_json"), rs.getString("scope_key"), rs.getString("value_json"),
				rs.getString("value_status"), rs.getString("verification_status"),
				basisDate == null ? null : basisDate.toLocalDate(), rs.getString("unit"),
				rs.getString("normalization_version"),
				ProfileSourceTypes.ofApiCall(rs.getString("source_system"), rs.getString("service_name")), false, null);
		});
		Map<List<String>, Candidate> latest = new LinkedHashMap<>();
		all.forEach(candidate -> latest.putIfAbsent(
			List.of(candidate.field(), candidate.scopeKey(), candidate.sourceType()), candidate));
		return List.copyOf(latest.values());
	}

	private static List<Resolution> resolve(List<Candidate> candidates) {
		Map<List<String>, List<Candidate>> byValue = candidates.stream().collect(Collectors.groupingBy(
			candidate -> List.of(candidate.field(), candidate.scopeKey()), LinkedHashMap::new, Collectors.toList()));
		return sorted(byValue.values().stream().map(ProfileFinalizer::resolveGroup).toList());
	}

	// 표시 순서 → 항목 → 범위
	private static List<Resolution> sorted(List<Resolution> resolutions) {
		return resolutions.stream()
			.sorted(Comparator.comparingInt((Resolution resolution) -> displayOrder(resolution.field()))
				.thenComparing(Resolution::field).thenComparing(Resolution::scopeKey))
			.toList();
	}

	/**
	 * 직원 수(employeeCount) 대표값을 회원 입력·국민연금 가입자 수·나라장터 직원 수 중 "지금 숫자가 그 출처에서 처음 나온 날"이
	 * 가장 늦은 값으로 다시 만든다({@link EmployeeCountSelection}). 고르지 않은 값은 같은 숫자면 SUPPORTING, 다르면
	 * CONFLICTING으로 052에 남긴다. 후보는 이미 걸러진 목록(제외 항목·거절된 사업장 반영)에서 가져오고, 비교할 값이 없으면 그대로 둔다.
	 *
	 * @param candidates 공개용은 공공 관측만, 연결 회원용은 회원 보완값 포함
	 */
	private List<Resolution> withEmployeeCount(UUID companyId, List<Resolution> resolutions, List<Candidate> candidates) {
		Map<Source, Candidate> current = new EnumMap<>(Source.class);
		List<Option> options = new ArrayList<>();
		candidates.stream()
			.filter(candidate -> ProfileFields.EMPLOYEE_COUNT.equals(candidate.field()) && candidate.supplement()
				&& candidate.present())
			.findFirst()
			.ifPresent(member -> addOption(options, current, Source.MEMBER, member,
				employeeCountHistory.memberHistory(member.id())));
		candidates.stream()
			.filter(candidate -> ProfileFields.EMPLOYEE_COUNT.equals(candidate.field())
				&& G2B_VENDOR.equals(candidate.sourceType()) && candidate.present())
			.findFirst()
			.ifPresent(g2b -> addOption(options, current, Source.G2B, g2b, employeeCountHistory.g2bHistory(companyId)));
		// 국민연금은 자료 월마다 최신 관측 1건(확정과 같은 조건). 가장 최근 월에 값이 없으면(탈퇴 등) 쓰지 않는다.
		// 월 자료는 그 달 상태라 비교 날짜는 그 달 말일이다(저장된 049 basis_date는 1일 그대로)
		List<Candidate> months = candidates.stream()
			.filter(candidate -> ProfileFields.NPS_SUBSCRIBER_COUNT.equals(candidate.field()) && !candidate.supplement())
			.sorted(Comparator.comparing(this::dataMonth).reversed())
			.toList();
		if (!months.isEmpty() && months.getFirst().present()) {
			addOption(options, current, Source.NPS, months.getFirst(), months.stream()
				.takeWhile(Candidate::present)
				.map(month -> new Dated(count(month.valueJson()), dataMonth(month).atEndOfMonth()))
				.toList());
		}
		Optional<Option> chosen = EmployeeCountSelection.select(options);
		if (chosen.isEmpty()) {
			return resolutions;
		}
		Option option = chosen.get();
		Candidate primary = current.get(option.source());
		// 회원·나라장터 값은 이미 {count, basis}다. 국민연금은 가입자 수(숫자)라 같은 모양으로 만든다
		String valueJson = option.source() == Source.NPS
			? "{\"basis\": \"" + Source.NPS.basis() + "\", \"count\": " + option.count() + "}" : primary.valueJson();
		List<Input> inputs = new ArrayList<>();
		inputs.add(new Input(primary, "PRIMARY"));
		options.stream().filter(other -> other.source() != option.source())
			.forEach(other -> inputs.add(new Input(current.get(other.source()),
				other.count() == option.count() ? "SUPPORTING" : "CONFLICTING")));
		List<Resolution> all = new ArrayList<>(resolutions.stream()
			.filter(resolution -> !ProfileFields.EMPLOYEE_COUNT.equals(resolution.field()))
			.toList());
		all.add(new Resolution(ProfileFields.EMPLOYEE_COUNT, EMPTY_SCOPE, patentRepository.emptyScopeKey(), "RESOLVED",
			"LATEST_OBSERVATION", valueJson, primary, inputs,
			RESOLUTION_POLICY + ": 직원 수 처음 나온 날이 가장 늦은 값(" + option.source().basis() + ", " + option.since()
				+ (option.dateKnown() ? "" : ", 변경일 미확인") + ")",
			null, option.since()));
		return sorted(all);
	}

	private void addOption(List<Option> options, Map<Source, Candidate> current, Source source, Candidate candidate,
		List<Dated> history) {
		EmployeeCountSelection.option(source, count(candidate.valueJson()), history).ifPresent(option -> {
			options.add(option);
			current.put(source, candidate);
		});
	}

	// employeeCount는 {count, basis}, npsSubscriberCount는 숫자
	private long count(String valueJson) {
		JsonNode value = jsonMapper.readTree(valueJson);
		return value.isObject() ? value.path("count").asLong() : value.asLong();
	}

	private YearMonth dataMonth(Candidate npsMonth) {
		return YearMonth.parse(jsonMapper.readTree(npsMonth.scopeJson()).path("month").asString());
	}

	/**
	 * KIPRIS 등록 특허 항목(patents, 항목 사전 v5, 빈 범위)을 더해 다시 정렬한다. KIPRIS 관측만 넣는다(출처가 섞이지 않게).
	 * 052에는 목록에 든 특허 관측을 모두 PRIMARY로 남긴다. 특허가 없으면 항목을 만들지 않는다(값 없음 사유는 수집 상태로).
	 */
	private List<Resolution> withPatents(List<Resolution> resolutions, List<Candidate> patentRecords) {
		if (patentRecords.isEmpty()) {
			return resolutions;
		}
		ArrayNode value = jsonMapper.createArrayNode();
		patentRecords.forEach(record -> value.add(jsonMapper.readTree(record.valueJson())));
		List<Input> inputs = patentRecords.stream().map(record -> new Input(record, "PRIMARY")).toList();
		List<Resolution> all = new ArrayList<>(resolutions);
		all.add(new Resolution(ProfileFields.PATENTS, EMPTY_SCOPE, patentRepository.emptyScopeKey(), "RESOLVED",
			"LATEST_OBSERVATION", jsonMapper.writeValueAsString(value), patentRecords.getFirst(), inputs,
			RESOLUTION_POLICY + ": KIPRIS 등록 특허 " + patentRecords.size() + "건", null));
		return sorted(all);
	}

	// 최근 성공 수집의 KIPRIS 등록 특허 관측. 확정 후보 형태로 바꾼다
	private List<Candidate> patentRecords(UUID companyId) {
		return patentRepository.findCurrent(companyId).stream()
			.map(record -> new Candidate(record.id(), PatentObservations.RECORD_FIELD, record.scopeJson(),
				record.scopeKey(), record.valueJson(), "PRESENT", record.verificationStatus(), record.basisDate(), null,
				record.normalizationVersion(), KIPRIS, false, null))
			.toList();
	}

	// 같은 (field, scope)의 후보에서 대표값 하나. 회원 보완값이 없으면 공공 규칙 그대로다
	private static Resolution resolveGroup(List<Candidate> group) {
		List<Candidate> members = group.stream().filter(Candidate::supplement).toList();
		List<Candidate> publics = group.stream().filter(candidate -> !candidate.supplement()).toList();
		if (members.isEmpty()) {
			return resolvePublic(publics);
		}
		Candidate member = members.getFirst();
		// 값이 있는 공공 대표값. 공공 관측이 없거나 모두 값이 없으면 null
		Resolution publicValue = publics.isEmpty() ? null : resolvePublic(publics);
		if (publicValue != null && !"RESOLVED".equals(publicValue.status())) {
			publicValue = null;
		}
		if (publicValue == null) {
			return memberResolution(member, members, null, "USER_SUPPLEMENT",
				RESOLUTION_POLICY + ": 회원 입력값 사용(공공 값 없음)", null);
		}
		String publicJson = publicValue.valueJson();
		if (member.valueJson().equals(publicJson)) {
			// 같은 값이면 공공 값을 대표로 두고 회원 값은 뒷받침
			return withMembers(publicValue, members, publicValue.reason() + ", 회원 입력값 일치", null);
		}
		if (PUBLIC_REQUIRED_FIELDS.contains(member.field())) {
			return withMembers(publicValue, members, publicValue.reason() + ", 회원 입력값 다름(판정 직결 항목은 공공 값)",
				PUBLIC_REQUIRED);
		}
		if (publicJson.equals(member.acknowledgedValueJson())) {
			return memberResolution(member, members, publicValue, "MANUAL_REVIEW",
				RESOLUTION_POLICY + ": 회원 확인값 사용(공공 값과 다름, 회원이 확인)", null);
		}
		// 확인 기록이 없거나 확인 뒤 공공 값이 바뀌었다. 회원 값을 유지하고 다시 확인을 안내한다
		return memberResolution(member, members, publicValue, "MANUAL_REVIEW",
			RESOLUTION_POLICY + ": 회원 확인값 유지, 공공 값이 달라 확인 필요", PUBLIC_CHANGED_AFTER_CONFIRM);
	}

	// 회원 값이 대표. 다른 회원 값과 공공 값(있으면)은 같은 값이면 SUPPORTING, 다르면 CONFLICTING.
	// conflictCode가 있으면 CONFLICT, 없으면 RESOLVED
	private static Resolution memberResolution(Candidate member, List<Candidate> members, Resolution publicValue,
		String method, String reason, String conflictCode) {
		List<Input> inputs = new ArrayList<>();
		inputs.add(new Input(member, "PRIMARY"));
		members.stream().skip(1).forEach(other -> inputs.add(role(other, member)));
		if (publicValue != null) {
			publicValue.inputs().forEach(input -> inputs.add(role(input.candidate(), member)));
		}
		return new Resolution(member.field(), member.scopeJson(), member.scopeKey(), status(conflictCode), method,
			member.valueJson(), member, inputs, reason, conflictCode);
	}

	// 공공 값이 대표. 회원 값은 같은 값이면 SUPPORTING, 다르면 CONFLICTING
	private static Resolution withMembers(Resolution publicValue, List<Candidate> members, String reason,
		String conflictCode) {
		List<Input> inputs = new ArrayList<>(publicValue.inputs());
		members.forEach(member -> inputs.add(role(member, publicValue.primary())));
		return new Resolution(publicValue.field(), publicValue.scopeJson(), publicValue.scopeKey(),
			status(conflictCode), publicValue.method(), publicValue.valueJson(), publicValue.primary(), inputs, reason,
			conflictCode);
	}

	private static String status(String conflictCode) {
		return conflictCode == null ? "RESOLVED" : "CONFLICT";
	}

	private static Input role(Candidate candidate, Candidate primary) {
		return new Input(candidate, candidate.valueJson().equals(primary.valueJson()) ? "SUPPORTING" : "CONFLICTING");
	}

	// 공공 관측만으로 출처 우선순위에 따라 대표값 하나
	private static Resolution resolvePublic(List<Candidate> group) {
		String field = group.getFirst().field();
		FieldRule rule = RULES.get(field);
		List<String> priority = rule == null ? List.of() : rule.priority();
		// 우선순위에 없는 출처는 뒤로(최신 관측 순서 유지)
		List<Candidate> ordered = group.stream().sorted(Comparator.comparingInt(candidate -> {
			int index = priority.indexOf(candidate.sourceType());
			return index < 0 ? Integer.MAX_VALUE : index;
		})).toList();
		String method = ordered.size() == 1 ? "SINGLE_SOURCE" : rule == null ? "LATEST_OBSERVATION" : "SOURCE_PRIORITY";
		List<Candidate> present = ordered.stream().filter(Candidate::present).toList();
		if (present.isEmpty()) {
			Candidate primary = ordered.getFirst();
			return new Resolution(field, primary.scopeJson(), primary.scopeKey(), "INSUFFICIENT", method,
				NOT_PROVIDED_VALUE, primary, List.of(new Input(primary, "PRIMARY")),
				RESOLUTION_POLICY + ": 출처가 값을 주지 않음(" + primary.sourceType() + " " + primary.valueStatus() + ")",
				null);
		}
		Candidate primary = present.getFirst();
		List<Input> inputs = new ArrayList<>();
		inputs.add(new Input(primary, "PRIMARY"));
		present.stream().skip(1).forEach(other -> inputs.add(
			new Input(other, other.valueJson().equals(primary.valueJson()) ? "SUPPORTING" : "CONFLICTING")));
		long conflicting = inputs.stream().filter(input -> "CONFLICTING".equals(input.role())).count();
		String reason = RESOLUTION_POLICY + ": " + primary.sourceType() + " 값 사용"
			+ (conflicting > 0 ? ", 다른 공공 값 " + conflicting + "건" : "");
		return new Resolution(field, primary.scopeJson(), primary.scopeKey(), "RESOLVED", method, primary.valueJson(),
			primary, inputs, reason, null);
	}

	private static int displayOrder(String field) {
		int index = FIELD_ORDER.indexOf(field);
		return index < 0 ? FIELD_ORDER.size() : index;
	}

	// KIPRIS 이름 일치 후보(관리자 확인 전)는 기업 근거로 쓰지 않는다
	private static boolean isCandidate(Candidate primary) {
		return KIPRIS.equals(primary.sourceType()) && !"VERIFIED".equals(primary.verificationStatus());
	}

	// 공공 수집 항목 중 값이 하나도 없는 것과 이유
	private static List<MissingField> missingFields(List<Resolution> resolutions, List<SourceCoverage> coverage) {
		Map<String, CollectionState> states = coverage.stream()
			.collect(Collectors.toMap(SourceCoverage::source, SourceCoverage::state));
		List<MissingField> missing = new ArrayList<>();
		for (String field : FIELD_ORDER) {
			FieldRule rule = RULES.get(field);
			if (rule == null) {
				continue;
			}
			List<Resolution> values = resolutions.stream().filter(resolution -> resolution.field().equals(field))
				.toList();
			// 충돌(CONFLICT)도 대표값은 있다
			if (values.stream().anyMatch(resolution -> !"INSUFFICIENT".equals(resolution.status()))) {
				continue;
			}
			missing.add(new MissingField(field, missingReason(!values.isEmpty(), rule, states), rule.coverage()));
		}
		return missing;
	}

	private static Reason missingReason(boolean observed, FieldRule rule, Map<String, CollectionState> states) {
		if (observed) {
			return Reason.SOURCE_NOT_PROVIDED;
		}
		List<CollectionState> sourceStates = rule.coverage().stream()
			.map(source -> states.getOrDefault(source, CollectionState.NOT_COLLECTED)).toList();
		if (sourceStates.contains(CollectionState.NOT_COLLECTED)) {
			return Reason.NOT_COLLECTED;
		}
		if (sourceStates.contains(CollectionState.FAILED)) {
			return Reason.COLLECTION_FAILED;
		}
		return Reason.NO_RECORD;
	}

	// 수집 출처(ProfileSource 도메인)별 상태. 이름은 {출처}_{도메인}(예: G2B_SANCTION). 제외 출처(DART)는 담지 않는다
	private List<SourceCoverage> coverage(UUID companyId, Instant basisAt) {
		// 공공 자료 기준 시각(기업 정리) 전에 요청한 작업은 없는 것으로 본다
		Timestamp reset = jdbc.queryForObject("SELECT public_data_reset_at FROM companies WHERE id = :id",
			new MapSqlParameterSource("id", companyId), Timestamp.class);
		Instant resetAt = reset == null ? null : reset.toInstant();
		Map<String, List<JobSummary>> jobs = syncJobs.findCompanyJobs(companyId, Map.of()).stream()
			.filter(job -> resetAt == null || !job.requestedAt().isBefore(resetAt))
			.collect(Collectors.groupingBy(job -> coverageSource(job.sourceSystem(), job.domainCode()),
				LinkedHashMap::new, Collectors.toList()));
		List<SourceCoverage> coverage = new ArrayList<>();
		for (ProfileSource source : ProfileSource.values()) {
			List<String> enabled = sources.enabledDomains(source);
			for (String domain : source.domains()) {
				String name = coverageSource(source.name(), domain);
				coverage.add(coverage(name, jobs.getOrDefault(name, List.of()), enabled.contains(domain), basisAt));
			}
		}
		return coverage;
	}

	/**
	 * 작업 목록으로 정한 출처 하나의 상태. 성공한 작업이 있으면 SUCCEEDED이고, 그 뒤 최종 실패는 latestAttempt로 남긴다.
	 * 기간 수집기(checkpoint의 periodFrom·periodTo·nextFrom)가 중간까지 받고 최종 실패하면 PARTIAL이고, 받지 못한 기간을
	 * incompleteScopes {@code period:{nextFrom}/{periodTo}}로 남긴다.
	 * 확정 시각 이후에 끝난 작업은 아직 끝나지 않은 것으로 본다(고정본에 기준 시각 이후 수집을 담지 않음).
	 */
	private static SourceCoverage coverage(String source, List<JobSummary> jobs, boolean enabled, Instant basisAt) {
		List<JobSummary> finished = jobs.stream()
			.filter(job -> job.completedAt() != null && !job.completedAt().isAfter(basisAt)).toList();
		JobSummary succeeded = last(finished, "SUCCEEDED");
		JobSummary failed = last(finished, "FAILED");
		boolean active = jobs.stream().anyMatch(job -> List.of("QUEUED", "PROCESSING").contains(job.jobStatus())
			|| job.completedAt() != null && job.completedAt().isAfter(basisAt));
		if (succeeded != null) {
			Attempt attempt = failed != null && failed.completedAt().isAfter(succeeded.completedAt())
				? failedAttempt(failed) : null;
			return new SourceCoverage(source, CollectionState.SUCCEEDED, succeeded.completedAt(),
				SUCCESS_NOTES.get(source), null, null, attempt);
		}
		if (active) {
			return new SourceCoverage(source, CollectionState.NOT_COLLECTED, null, IN_PROGRESS, null, null,
				failed == null ? null : failedAttempt(failed));
		}
		if (failed != null) {
			String missingPeriod = missingPeriod(failed);
			if (missingPeriod != null) {
				return new SourceCoverage(source, CollectionState.PARTIAL, failed.completedAt(), errorCode(failed),
					List.of(missingPeriod), null, null);
			}
			return new SourceCoverage(source, CollectionState.FAILED, null, errorCode(failed), null, null, null);
		}
		return new SourceCoverage(source, CollectionState.NOT_COLLECTED, null,
			enabled ? NOT_REQUESTED : SOURCE_DISABLED, null, null, null);
	}

	// 기간 수집기가 일부를 받고 멈췄으면 받지 못한 기간. 하나도 받지 못했거나 기간 수집기가 아니면 null
	private static String missingPeriod(JobSummary job) {
		Object from = job.checkpoint().get("periodFrom");
		Object to = job.checkpoint().get("periodTo");
		Object next = job.checkpoint().get("nextFrom");
		if (from == null || to == null || next == null) {
			return null;
		}
		LocalDate nextFrom = LocalDate.parse(next.toString());
		LocalDate periodTo = LocalDate.parse(to.toString());
		if (!nextFrom.isAfter(LocalDate.parse(from.toString())) || nextFrom.isAfter(periodTo)) {
			return null;
		}
		return SourceCoverage.SCOPE_PERIOD + ":" + nextFrom + "/" + periodTo;
	}

	private static JobSummary last(List<JobSummary> jobs, String status) {
		return jobs.stream().filter(job -> status.equals(job.jobStatus()))
			.max(Comparator.comparing(JobSummary::completedAt)).orElse(null);
	}

	private static Attempt failedAttempt(JobSummary job) {
		return new Attempt(job.completedAt(), missingPeriod(job) == null ? CollectionState.FAILED
			: CollectionState.PARTIAL, errorCode(job));
	}

	private static String errorCode(JobSummary job) {
		return job.errorCode() == null ? COLLECTION_FAILED : job.errorCode();
	}

	static String coverageSource(String sourceSystem, String domainCode) {
		return sourceSystem + "_" + domainCode;
	}

	private FinalizedRevision finalizeBasis(UUID companyId, DataBasis dataBasis, List<Resolution> resolutions,
		List<Performance> performances, Map<String, RndYearRecordRepository.YearRecord> rndYearRecords,
		List<ActiveSupplement> memberProjects, List<SourceCoverage> coverage,
		Instant now, String changeReason, UUID requestedBy, boolean removed, Cause cause) {
		// 근거 ID는 버전마다 다르므로 고정본 해시에는 근거 없는 수행 이력을 쓰고, 버전을 만들 때 근거를 붙여 고정본을 다시 쓴다.
		// 값 없음 사유는 근거 범위별 대표값으로 정한다(회원이 채운 항목은 연결 회원용에서 값이 있다)
		List<PerformanceRecord> unlinked = new ArrayList<>();
		performances.forEach(performance -> unlinked.add(performance.record(List.of())));
		memberProjects.forEach(project -> unlinked.add(memberProject(project, List.of())));
		FrozenInputs frozen = FrozenInputs.of(ProfileFields.VERSION, unlinked, coverage,
			missingFields(resolutions, coverage));
		long revisionNo = jdbc.queryForObject("""
			SELECT COALESCE(MAX(revision_no), 0) + 1 FROM company_profile_revisions WHERE company_id = :companyId
			""", new MapSqlParameterSource("companyId", companyId), Long.class);
		UUID revisionId = IdGenerator.newId();
		String profileHash = profileHash(dataBasis, resolutions, frozen);
		List<String> previousHash = jdbc.queryForList("""
			SELECT profile_hash FROM company_profile_revisions
			WHERE company_id = :companyId AND data_basis = :dataBasis AND profile_status = 'FINALIZED'
			  AND content_purged_at IS NULL
			ORDER BY revision_no DESC
			LIMIT 1
			""", new MapSqlParameterSource().addValue("companyId", companyId).addValue("dataBasis", dataBasis.name()),
			String.class);
		boolean first = previousHash.isEmpty();
		boolean changed = first || !previousHash.getFirst().equals(profileHash);
		Map<String, Object> collectionState = new LinkedHashMap<>();
		frozen.sourceCoverage().forEach(source -> collectionState.put(source.source(), source.state().name()));
		Map<String, Object> features = new LinkedHashMap<>();
		features.put("schema_version", 1);
		features.put("collection_state", collectionState);
		jdbc.update("""
			INSERT INTO company_profile_revisions (id, company_id, revision_no, schema_version, profile_status,
			    profile_hash, features_json, frozen_inputs_json, generation_policy_version, basis_at, change_reason,
			    data_basis)
			VALUES (:id, :companyId, :revisionNo, :schemaVersion, 'DRAFT', :hash, CAST(:features AS jsonb),
			        CAST(:frozen AS jsonb), :policy, :basisAt, :changeReason, :dataBasis)
			""", new MapSqlParameterSource().addValue("id", revisionId).addValue("companyId", companyId)
			.addValue("revisionNo", revisionNo).addValue("schemaVersion", PROFILE_SCHEMA_VERSION)
			.addValue("hash", profileHash).addValue("features", jsonMapper.writeValueAsString(features))
			.addValue("frozen", frozen.write(jsonMapper)).addValue("policy", RESOLUTION_POLICY)
			.addValue("basisAt", Timestamp.from(now)).addValue("changeReason", changeReason)
			.addValue("dataBasis", dataBasis.name()));
		for (Resolution resolution : resolutions) {
			UUID valueId = insertValue(companyId, dataBasis, resolution, now);
			insertRevisionValue(revisionId, valueId, resolution);
			if ("RESOLVED".equals(resolution.status()) && !isCandidate(resolution.primary())) {
				FieldRule rule = RULES.get(resolution.field());
				// KIPRIS 특허 목록은 든 특허 관측마다 근거를 둔다. 그 밖은 대표값 하나
				List<Candidate> sources = ProfileFields.PATENTS.equals(resolution.field())
					? resolution.inputs().stream().map(Input::candidate).toList() : List.of(resolution.primary());
				for (Candidate source : sources) {
					Evidence evidence = evidence(companyId, source.id(), source.supplement(), resolution.field(),
						source.scopeJson(), source.valueJson(), source.basisDate(), source.verificationStatus(),
						rule == null ? "OTHER" : rule.evidenceType(), source.sourceType() + " " + resolution.field());
					insertRevisionEvidence(revisionId, evidence, "대표값 근거: " + resolution.field());
				}
			}
		}
		if (!unlinked.isEmpty()) {
			List<PerformanceRecord> records = new ArrayList<>();
			for (Performance performance : performances) {
				records.add(linkPerformanceEvidence(companyId, revisionId, performance, rndYearRecords, now));
			}
			// 회원이 입력한 수행 이력(검증 전). 근거는 보완값(050)이다
			for (ActiveSupplement project : memberProjects) {
				PerformanceRecord record = memberProject(project, List.of());
				Evidence evidence = evidence(companyId, project.id(), true, project.field(), project.scopeJson(),
					project.valueJson(), project.basisDate(), project.verificationStatus(), "PROJECT_EXPERIENCE",
					"회원 입력 수행 이력: " + record.title());
				records.add(memberProject(project, List.of(insertRevisionEvidence(revisionId, evidence,
					"수행 이력 근거: " + record.recordId()))));
			}
			jdbc.update("""
				UPDATE company_profile_revisions SET frozen_inputs_json = CAST(:frozen AS jsonb) WHERE id = :id
				""", new MapSqlParameterSource().addValue("id", revisionId).addValue("frozen",
				FrozenInputs.of(frozen.profileFieldsVersion(), records, frozen.sourceCoverage(), frozen.missingFields())
					.write(jsonMapper)));
		}
		jdbc.update("""
			UPDATE company_profile_revisions SET profile_status = 'FINALIZED', finalized_at = :now WHERE id = :id
			""", new MapSqlParameterSource().addValue("id", revisionId).addValue("now", Timestamp.from(now)));
		UUID dispatchRequestId = outbox.record(companyId, dataBasis, revisionId, revisionNo, first, changed, requestedBy,
			removed, cause, now);
		return new FinalizedRevision(dataBasis, revisionId, revisionNo, profileHash, changed, dispatchRequestId);
	}

	private UUID insertValue(UUID companyId, DataBasis dataBasis, Resolution resolution, Instant now) {
		UUID valueId = IdGenerator.newId();
		Candidate primary = resolution.primary();
		jdbc.update("""
			INSERT INTO resolved_profile_values (id, company_id, field_code, value_json, unit, basis_date, scope_json,
			    resolution_method, resolution_policy_version, normalization_version, resolution_reason,
			    resolution_status, conflict_code, value_hash, finalized_at, data_basis)
			VALUES (:id, :companyId, :field, CAST(:value AS jsonb), :unit, :basisDate, CAST(:scope AS jsonb), :method,
			        :policy, :normalization, :reason, :status, :conflictCode, :valueHash, :now, :dataBasis)
			""", new MapSqlParameterSource().addValue("id", valueId).addValue("companyId", companyId)
			.addValue("field", resolution.field()).addValue("value", resolution.valueJson())
			.addValue("unit", primary.unit())
			.addValue("basisDate", date(resolution.basisDate() != null ? resolution.basisDate() : primary.basisDate()))
			.addValue("scope", resolution.scopeJson()).addValue("method", resolution.method())
			.addValue("policy", RESOLUTION_POLICY).addValue("normalization", primary.normalizationVersion())
			.addValue("reason", resolution.reason()).addValue("status", resolution.status())
			.addValue("conflictCode", resolution.conflictCode())
			.addValue("valueHash", RequestHasher.sha256(resolution.valueJson())).addValue("now", Timestamp.from(now))
			.addValue("dataBasis", dataBasis.name()));
		int order = 0;
		for (Input input : resolution.inputs()) {
			Candidate candidate = input.candidate();
			// 052는 관측과 보완값 중 정확히 하나를 가리킨다
			jdbc.update("""
				INSERT INTO resolved_profile_value_sources (id, resolved_profile_value_id, source_observation_id,
				    user_supplement_id, input_role, source_order)
				VALUES (:id, :valueId, :observationId, :supplementId, :role, :order)
				""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("valueId", valueId)
				.addValue("observationId", candidate.observationId())
				.addValue("supplementId", candidate.supplementId())
				.addValue("role", input.role()).addValue("order", order++));
		}
		return valueId;
	}

	private void insertRevisionValue(UUID revisionId, UUID valueId, Resolution resolution) {
		// scope_key는 051 scope_json의 fn_scope_key(049 scope_key와 같은 함수)
		jdbc.update("""
			INSERT INTO company_profile_revision_values (company_profile_revision_id, resolved_profile_value_id,
			    field_code, scope_key, display_order)
			VALUES (:revisionId, :valueId, :field, fn_scope_key(CAST(:scope AS jsonb)), :order)
			""", new MapSqlParameterSource().addValue("revisionId", revisionId).addValue("valueId", valueId)
			.addValue("field", resolution.field()).addValue("scope", resolution.scopeJson())
			.addValue("order", displayOrder(resolution.field())));
	}

	// 관측 1건 또는 회원 보완값 1건의 055. 같은 출처의 근거가 이미 있으면 재사용한다
	// (보완값은 버전마다 새 행이라 수정하면 새 근거가 된다)
	private Evidence evidence(UUID companyId, UUID sourceId, boolean supplement, String field, String scopeJson,
		String valueJson, LocalDate basisDate, String verificationStatus, String evidenceType, String title) {
		// 해시에 넣은 문자열 그대로 056에 남긴다(`analysis` 모듈이 sha256으로 다시 확인, 다시 쓰는 055여도 이번 field)
		String canonicalText = String.join("\n", field, scopeJson, valueJson);
		String contentHash = RequestHasher.sha256(canonicalText);
		// 출처 칸을 코드에서 골라 칸별 부분 인덱스를 쓴다
		List<UUID> existing = jdbc.queryForList("""
			SELECT id FROM company_evidence
			WHERE company_id = :companyId AND %s = :sourceId
			ORDER BY created_at, id
			LIMIT 1
			""".formatted(supplement ? "user_supplement_id" : "source_observation_id"),
			new MapSqlParameterSource().addValue("companyId", companyId).addValue("sourceId", sourceId), UUID.class);
		if (!existing.isEmpty()) {
			return new Evidence(existing.getFirst(), contentHash, canonicalText);
		}
		UUID evidenceId = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_evidence (id, company_id, source_observation_id, user_supplement_id, evidence_type,
			    title, structured_value_json, basis_date, verification_status, content_hash, availability_status)
			VALUES (:id, :companyId, :observationId, :supplementId, :type, :title,
			        jsonb_build_object('field', CAST(:field AS text), 'scope', CAST(:scope AS jsonb),
			                           'value', CAST(:value AS jsonb)),
			        :basisDate, :verification, :hash, 'AVAILABLE')
			""", new MapSqlParameterSource().addValue("id", evidenceId).addValue("companyId", companyId)
			.addValue("observationId", supplement ? null : sourceId)
			.addValue("supplementId", supplement ? sourceId : null)
			.addValue("type", evidenceType).addValue("title", title)
			.addValue("field", field).addValue("scope", scopeJson).addValue("value", valueJson)
			.addValue("basisDate", date(basisDate)).addValue("verification", verificationStatus)
			.addValue("hash", contentHash));
		return new Evidence(evidenceId, contentHash, canonicalText);
	}

	/**
	 * 버전에 근거를 넣는다(같은 근거는 한 번).
	 *
	 * @return 056 ID
	 */
	private UUID insertRevisionEvidence(UUID revisionId, Evidence evidence, String reason) {
		jdbc.update("""
			INSERT INTO company_profile_revision_evidence (id, company_profile_revision_id, company_evidence_id,
			    evidence_role, included_reason, evidence_hash, canonical_text)
			VALUES (:id, :revisionId, :evidenceId, 'GENERAL', :reason, :hash, :canonicalText)
			ON CONFLICT ON CONSTRAINT uq_profile_rev_evidence DO NOTHING
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("revisionId", revisionId)
			.addValue("evidenceId", evidence.id()).addValue("reason", reason)
			.addValue("hash", evidence.contentHash()).addValue("canonicalText", evidence.canonicalText()));
		return jdbc.queryForObject("""
			SELECT id FROM company_profile_revision_evidence
			WHERE company_profile_revision_id = :revisionId AND company_evidence_id = :evidenceId
			""", new MapSqlParameterSource().addValue("revisionId", revisionId).addValue("evidenceId", evidence.id()),
			UUID.class);
	}

	/**
	 * 수행 이력 근거. NTIS 연속 과제는 금액 구성 행(연도 행 관측)마다 근거를 두고 행의 evidenceId와 기록의 evidenceIds에 넣는다.
	 * 그 밖(조달·예전 형식 R&amp;D)은 수행 이력 관측 하나가 근거다.
	 */
	private PerformanceRecord linkPerformanceEvidence(UUID companyId, UUID revisionId, Performance performance,
		Map<String, RndYearRecordRepository.YearRecord> rndYearRecords, Instant now) {
		PerformanceRecord record = performance.record(List.of());
		AmountComposition composition = record.amountComposition();
		List<RndYearRecordRepository.YearRecord> years = composition == null ? List.of()
			: composition.lines().stream().map(line -> rndYearRecords.get(line.projectNumber()))
				.filter(Objects::nonNull).toList();
		if (years.isEmpty()) {
			return performance.record(List.of(projectEvidence(companyId, revisionId, record, performance.observationId(),
				performance.field(), performance.scopeJson(), performance.valueJson(), performance.basisDate(),
				performance.verificationStatus(), "", now)));
		}
		Map<String, UUID> evidenceByNumber = new LinkedHashMap<>();
		for (RndYearRecordRepository.YearRecord year : years) {
			evidenceByNumber.put(year.projectNumber(), projectEvidence(companyId, revisionId, record, year.id(),
				NtisProjectCollector.YEAR_FIELD, year.scopeJson(), year.valueJson(), year.basisDate(),
				year.verificationStatus(), " " + year.projectNumber(), now));
		}
		List<AmountLine> lines = composition.lines().stream()
			.map(line -> line.withEvidenceId(evidenceByNumber.get(line.projectNumber()))).toList();
		return record.withEvidence(List.copyOf(evidenceByNumber.values()), composition.withLines(lines));
	}

	// 수행 이력 관측 1건의 근거(049 → 근거·092 연결·056). 버전 근거 ID를 돌려준다
	private UUID projectEvidence(UUID companyId, UUID revisionId, PerformanceRecord record, UUID observationId,
		String field, String scopeJson, String valueJson, LocalDate basisDate, String verificationStatus,
		String suffix, Instant now) {
		Evidence evidence = evidence(companyId, observationId, false, field, scopeJson, valueJson, basisDate,
			verificationStatus, "PROJECT_EXPERIENCE", record.sourceType() + " 수행 이력" + suffix + ": " + record.title());
		linkProjectEvidence(record, evidence, now);
		return insertRevisionEvidence(revisionId, evidence, "수행 이력 근거: " + record.recordId() + suffix);
	}

	// 092 프로젝트 근거(계약이 있으면 계약 증빙, 낙찰만 있으면 그 밖)
	private void linkProjectEvidence(PerformanceRecord record, Evidence evidence, Instant now) {
		jdbc.update("""
			INSERT INTO company_project_evidence (company_project_id, company_evidence_id, evidence_role, linked_at)
			SELECT id, :evidenceId, :role, :now FROM company_projects WHERE id = :projectId
			ON CONFLICT DO NOTHING
			""", new MapSqlParameterSource().addValue("projectId", record.recordId())
			.addValue("evidenceId", evidence.id())
			.addValue("role", record.type() == PerformanceType.PROCUREMENT_CONTRACT ? "CONTRACT_PROOF" : "OTHER")
			.addValue("now", Timestamp.from(now)));
	}

	/**
	 * 내용이 같으면 같은 해시. 근거 범위·항목 사전 버전·대표값(field, scope, 상태, 값, 출처)·출처별 상태와 사유·값 없음 사유·
	 * 수행 이력으로 만든다. 수집 시각(collectedAt·latestAttempt·amountBasisAt)·버전 번호·버전별 근거 ID는 넣지 않는다
	 * (다시 수집해도 값이 같으면 같은 해시).
	 */
	private String profileHash(DataBasis dataBasis, List<Resolution> resolutions, FrozenInputs frozen) {
		StringBuilder text = new StringBuilder();
		text.append("basis\t").append(dataBasis.name()).append('\n');
		text.append("fields\t").append(frozen.profileFieldsVersion()).append('\n');
		resolutions.forEach(resolution -> text.append("value\t").append(resolution.field()).append('\t')
			.append(resolution.scopeKey()).append('\t').append(resolution.status()).append('\t')
			.append(resolution.valueJson()).append('\t').append(resolution.primary().sourceType()).append('\n'));
		frozen.sourceCoverage().forEach(source -> text.append("coverage\t").append(source.source()).append('\t')
			.append(source.state()).append('\t').append(source.reason()).append('\t')
			.append(source.incompleteScopes()).append('\n'));
		frozen.missingFields().forEach(missing -> text.append("missing\t").append(missing.field()).append('\t')
			.append(missing.reason()).append('\t').append(missing.sources()).append('\n'));
		frozen.records().forEach(record -> text.append("record\t").append(String.join("\t", String.valueOf(
			record.recordId()), record.type().name(), record.title(), String.valueOf(record.agencyName()),
			String.valueOf(record.amount()), String.valueOf(record.startDate()), String.valueOf(record.endDate()),
			record.sourceType(), record.verificationStatus(), String.valueOf(record.partyRole()),
			String.valueOf(record.shareRate()), record.amountScope().name(), record.amountBasis().name(),
			String.valueOf(record.amountSourceType()))).append(seriesHash(record)).append(completionHash(record))
			.append(researchHash(record))
			.append('\n'));
		return RequestHasher.sha256(text.toString());
	}

	/**
	 * NTIS 연속 과제 값의 해시 조각. 다른 실적은 빈 문자열(기존 해시 유지). 금액 구성은 {@link AmountComposition#hashText()}.
	 */
	private static String seriesHash(PerformanceRecord record) {
		if (record.linkStatus() == null && record.amountComposition() == null) {
			return "";
		}
		return "\tseries\t" + record.linkStatus() + '\t' + record.periodStatus() + '\t'
			+ (record.amountComposition() == null ? "" : record.amountComposition().hashText());
	}

	/**
	 * 계약일·완료 정보의 해시 조각(010 판정용). 셋 다 없으면 빈 문자열(기존 해시 유지).
	 */
	static String completionHash(PerformanceRecord record) {
		if (record.contractDate() == null && record.completionStatus() == null && record.completedDate() == null) {
			return "";
		}
		return "\tcompletion\t" + record.contractDate() + '\t' + record.completionStatus() + '\t'
			+ record.completedDate();
	}

	/**
	 * NTIS 연구 정보·기관 종류의 해시 조각(과업 적합도 실적 설명용). 둘 다 없으면 빈 문자열(기존 해시 유지).
	 * 수집 시각은 넣지 않아 같은 값을 다시 수집하면 해시가 같다.
	 */
	static String researchHash(PerformanceRecord record) {
		if (record.research() == null && record.agencyKind() == null) {
			return "";
		}
		return "\tresearch\t" + record.agencyKind() + '\t'
			+ (record.research() == null ? "" : record.research().hashText());
	}

	private static Date date(LocalDate date) {
		return date == null ? null : Date.valueOf(date);
	}

	/**
	 * 확정한 버전 하나.
	 *
	 * @param revisionNo  053 revision_no(기업 전체에서 증가). CompanyProfileSnapshot.profileVersion과 같다
	 * @param profileHash 053 profile_hash. 같은 근거 범위의 직전 버전과 같으면 내용 변화가 없다
	 * @param changed           같은 근거 범위의 직전 확정 버전과 내용이 다르거나 첫 버전이면 true
	 * @param dispatchRequestId 재분석 요청 outbox 행 ID. 보내지 않았으면(내용 같음·대상 없음) null
	 */
	public record FinalizedRevision(DataBasis dataBasis, UUID revisionId, long revisionNo, String profileHash,
									boolean changed, UUID dispatchRequestId) {
	}

	/**
	 * 공공 대표값 하나(049 관측).
	 *
	 * @param valueJson  jsonb 정규 문자열
	 * @param sourceType 관측 출처 유형(ProfileSourceTypes)
	 */
	public record PublicValue(UUID observationId, String valueJson, String sourceType, LocalDate basisDate) {
	}

	/**
	 * @param evidenceType 055 evidence_type
	 * @param priority     대표값 출처 우선순위(관측의 출처 유형, ProfileSourceTypes)
	 * @param coverage     값 없음 사유를 판단할 수집 출처(SourceCoverage.source)
	 */
	private record FieldRule(String evidenceType, List<String> priority, List<String> coverage) {

		static FieldRule of(String evidenceType, String... sources) {
			return new FieldRule(evidenceType, List.of(sources), List.of(sources));
		}
	}

	/**
	 * 대표값 후보 하나. 출처 유형별 최신 관측 1건(049) 또는 회원 보완값 1건(050).
	 *
	 * @param id                    049 관측 ID 또는 050 보완값 ID(supplement로 구분)
	 * @param valueJson             jsonb 정규 문자열(값 비교에 그대로 쓴다). 값이 없으면 null
	 * @param supplement            회원 보완값이면 true
	 * @param acknowledgedValueJson 보완값이 공공 값과 달라 회원이 확인할 때 본 공공 값. 관측이거나 확인 기록이 없으면 null
	 */
	private record Candidate(UUID id, String field, String scopeJson, String scopeKey, String valueJson,
							 String valueStatus, String verificationStatus, LocalDate basisDate, String unit,
							 String normalizationVersion, String sourceType, boolean supplement,
							 String acknowledgedValueJson) {

		static Candidate of(SupplementRepository.ActiveSupplement supplement) {
			return new Candidate(supplement.id(), supplement.field(), supplement.scopeJson(), supplement.scopeKey(),
				supplement.valueJson(), "PRESENT", supplement.verificationStatus(), supplement.basisDate(),
				supplement.unit(), SUPPLEMENT_NORMALIZATION, ProfileSourceTypes.ofSupplement(supplement.supplementType()),
				true, supplement.acknowledgedValueJson());
		}

		boolean present() {
			return "PRESENT".equals(valueStatus) && valueJson != null;
		}

		// 052·055의 출처 칸(관측과 보완값 중 하나만 채운다)
		UUID observationId() {
			return supplement ? null : id;
		}

		UUID supplementId() {
			return supplement ? id : null;
		}
	}

	private record Input(Candidate candidate, String role) {
	}

	/**
	 * (field, scope)의 대표값 하나(051 + 052 입력).
	 *
	 * @param basisDate 051 basis_date를 대표 관측의 기준일 대신 쓸 때(직원 수의 "처음 나온 날"). 없으면 primary.basisDate
	 */
	private record Resolution(String field, String scopeJson, String scopeKey, String status, String method,
							  String valueJson, Candidate primary, List<Input> inputs, String reason,
							  String conflictCode, LocalDate basisDate) {

		Resolution {
			Objects.requireNonNull(primary, "primary");
		}

		Resolution(String field, String scopeJson, String scopeKey, String status, String method, String valueJson,
			Candidate primary, List<Input> inputs, String reason, String conflictCode) {
			this(field, scopeJson, scopeKey, status, method, valueJson, primary, inputs, reason, conflictCode, null);
		}
	}

	/**
	 * @param contentHash   이번 확정의 field로 계산한 해시(056 evidence_hash)
	 * @param canonicalText 그 해시에 넣은 문자열(056 canonical_text)
	 */
	private record Evidence(UUID id, String contentHash, String canonicalText) {
	}

	/**
	 * 조달 수행 이력 관측 1건(ProcurementProjects가 남긴 요약 값).
	 */
	private record Performance(UUID observationId, String field, String scopeJson, String valueJson,
							   LocalDate basisDate, String verificationStatus, Instant observedAt, JsonNode value,
							   AmountComposition composition, ResearchDetails research) {

		PerformanceRecord record(List<UUID> evidenceIds) {
			AmountBasis basis = AmountBasis.valueOf(value.path("amountBasis").asString());
			return new PerformanceRecord(UUID.fromString(value.path("projectId").asString()),
				PerformanceType.valueOf(value.path("type").asString()), value.path("title").asString(),
				text("agency"), basis == AmountBasis.NONE || value.path("amount").isNull() ? null
					: value.path("amount").decimalValue().longValue(), null, localDate("startDate"),
				localDate("endDate"),
				text("sourceType") == null ? ProcurementProjects.SOURCE_TYPE : text("sourceType"),
				"VERIFIED".equals(verificationStatus) ? DbCompanyProfileQueryService.PUBLIC_SOURCE_CONFIRMED
					: DbCompanyProfileQueryService.UNVERIFIED,
				text("partyRole") == null ? null : PartyRole.valueOf(text("partyRole")),
				value.path("shareRate").isNumber() ? value.path("shareRate").decimalValue() : null,
				AmountScope.valueOf(value.path("amountScope").asString()), basis,
				basis == AmountBasis.NONE ? null : text("amountSourceType"),
				basis == AmountBasis.NONE ? null : observedAt, evidenceIds,
				text("linkStatus") == null ? null : LinkStatus.valueOf(text("linkStatus")),
				composition == null ? null : composition.completeness(),
				text("periodStatus") == null ? null : PeriodStatus.valueOf(text("periodStatus")), composition,
				localDate("contractDate"), null, null, research,
				text("agencyKind") == null ? null : AgencyKind.valueOf(text("agencyKind")));
		}

		private String text(String field) {
			JsonNode node = value.path(field);
			return node.isNull() || node.isMissingNode() ? null : node.asString();
		}

		private LocalDate localDate(String field) {
			String text = text(field);
			return text == null ? null : LocalDate.parse(text);
		}
	}
}
