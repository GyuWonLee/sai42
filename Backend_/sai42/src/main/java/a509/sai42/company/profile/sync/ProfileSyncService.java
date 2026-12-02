package a509.sai42.company.profile.sync;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.collection.SyncJobService;
import a509.sai42.collection.SyncJobService.EnqueueCommand;
import a509.sai42.collection.SyncJobService.JobSummary;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.response.ErrorBody.FieldErrorDetail;
import a509.sai42.company.Company;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.company.profile.collect.SourceRecords;

/**
 * 기업 프로필 수집 요청·상태(API 명세 6.10). 한 번의 요청(syncId)은 켜진 출처·도메인마다 수집 작업(ERD 047) 1건으로 나뉜다.
 * <ul>
 *   <li>syncId는 별도 테이블 없이 각 작업의 scope_json에 둔다(요청 모드·요청 출처 목록·사업자번호와 함께)</li>
 *   <li>같은 기업에 진행 중인 수집이 있으면 새로 만들지 않고 그 수집을 돌려준다. 기업 행 FOR UPDATE로 동시 요청을 한 번만 등록한다
 *       (ERD 5.3 기업 업무 잠금 순서)</li>
 *   <li>수집기가 없는 출처와 DART는 작업을 만들지 않고 SKIPPED로 알린다</li>
 * </ul>
 */
@Service
public class ProfileSyncService {

	static final String SCOPE_SYNC_ID = "syncId";
	static final String SCOPE_MODE = SourceRecords.SCOPE_MODE;
	static final String SCOPE_REQUESTED_SOURCES = "requestedSources";
	static final String SCOPE_BIZNO = "bizno";
	// 정기 갱신이 만든 수집이면 SCHEDULED(관리자 요청·최초 수집은 이 키가 없다)
	static final String SCOPE_TRIGGER = "trigger";
	static final String TRIGGER_SCHEDULED = "SCHEDULED";
	static final String SOURCE_EXCLUDED = "SOURCE_EXCLUDED";
	static final String SOURCE_DISABLED = "SOURCE_DISABLED";

	private final SyncJobService jobs;
	private final ProfileSyncSources sources;
	private final CompanyRepository companies;
	private final MembershipQueryService membership;
	private final TransactionTemplate transactionTemplate;
	private final ProfileRefreshRepository refreshes;

	public ProfileSyncService(SyncJobService jobs, ProfileSyncSources sources, CompanyRepository companies,
		MembershipQueryService membership, TransactionTemplate transactionTemplate,
		ProfileRefreshRepository refreshes) {
		this.jobs = jobs;
		this.sources = sources;
		this.companies = companies;
		this.membership = membership;
		this.transactionTemplate = transactionTemplate;
		this.refreshes = refreshes;
	}

	/**
	 * 기업 관리자의 수집 요청. 켜진 출처가 하나도 없으면 503 TEMPORARILY_UNAVAILABLE(돌려줄 syncId를 남길 작업이 없다).
	 *
	 * @param requested 출처 코드. null이나 빈 목록이면 전체. 모르는 코드나 수집하지 않는 출처(DART)만 있으면 422
	 */
	public ProfileSyncView request(UUID userId, UUID companyId, ProfileSyncMode mode, List<String> requested) {
		membership.requireCompanyAdmin(userId, companyId);
		List<ProfileSource> targets = parse(requested);
		return transactionTemplate.execute(status -> {
			Company company = companies.findByIdForUpdate(companyId)
				.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
			Optional<UUID> running = runningSyncId(companyId);
			if (running.isPresent()) {
				return view(companyId, running.get()).orElseThrow();
			}
			return start(company, mode, targets, StartOptions.ALL)
				.orElseThrow(() -> new BusinessException(CommonErrorCode.TEMPORARILY_UNAVAILABLE));
		});
	}

	/**
	 * 새 기업 가입의 최초 수집. 가입 트랜잭션 안에서 기업 행을 잠근 뒤 호출한다. 켜진 출처가 없으면 empty.
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public Optional<ProfileSyncSummary> startInitialBuild(UUID companyId) {
		Company company = companies.findById(companyId).orElseThrow();
		return start(company, ProfileSyncMode.INITIAL_BUILD, List.of(ProfileSource.values()), StartOptions.ALL)
			.map(ProfileSyncView::summary);
	}

	/**
	 * 정리된 기업에 다시 사람이 붙을 때(관리자 후보 등록·첫 관리자 확정)의 최초 수집. 공공 자료 기준 시각 뒤 수집이 없을 때만
	 * 한다. 호출자가 기업 행을 잠근 트랜잭션에서 부른다. 대상이 아니거나 켜진 출처가 없으면 empty.
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public Optional<ProfileSyncSummary> startAfterReset(UUID companyId) {
		if (!refreshes.needsRebuildAfterReset(companyId)) {
			return Optional.empty();
		}
		return startInitialBuild(companyId);
	}

	/**
	 * 정기 갱신(ProfileRefreshService). 기업 행을 잠그고, 진행 중인 수집이 있으면 건너뛴다(empty). 주기가 된 도메인만 수집한다.
	 * 같은 날 다시 돌아도(재시작·재배포) 그날 이미 등록한 도메인은 빼서 도메인마다 하루 한 번만 등록한다(작업 멱등 키에 날짜).
	 *
	 * @param dueKeys 수집할 "출처/도메인"
	 * @param today   오늘(KST)
	 */
	@Transactional
	public Optional<ProfileSyncSummary> startScheduledRefresh(UUID companyId, Set<String> dueKeys, LocalDate today) {
		Company company = companies.findByIdForUpdate(companyId).orElseThrow();
		if (runningSyncId(companyId).isPresent()) {
			return Optional.empty();
		}
		String keyPrefix = "profile-refresh:" + today + ":" + companyId;
		Set<String> existing = refreshes.existingKeys(dueKeys.stream().map(key -> jobKey(keyPrefix, key)).toList());
		Predicate<String> include = key -> dueKeys.contains(key) && !existing.contains(jobKey(keyPrefix, key));
		List<ProfileSource> targets = Arrays.stream(ProfileSource.values())
			.filter(source -> source.domains().stream().anyMatch(domain -> include.test(source.name() + "/" + domain)))
			.toList();
		return start(company, ProfileSyncMode.REFRESH, targets,
			new StartOptions(include, Map.of(SCOPE_TRIGGER, TRIGGER_SCHEDULED), keyPrefix))
			.map(ProfileSyncView::summary);
	}

	/**
	 * 가입으로 새로 시작한 기업의 최초 수집. 정리가 끝난 기업은 관리자·후보 연결 때 이미 시작했으니(startAfterReset) 그것을
	 * 돌려주고, 없으면 새로 시작한다. 가입 트랜잭션 안에서 기업 행을 잠근 뒤 호출한다. 켜진 출처가 없으면 empty.
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public Optional<ProfileSyncSummary> startOrFindInitialBuild(UUID companyId) {
		return findInitialBuild(companyId).or(() -> startInitialBuild(companyId));
	}

	/**
	 * 가입 재요청(같은 멱등 키) 응답용. 기업의 첫 최초 수집(정리한 기업은 공공 자료 기준 시각 뒤의 첫 최초 수집).
	 */
	@Transactional(readOnly = true)
	public Optional<ProfileSyncSummary> findInitialBuild(UUID companyId) {
		Optional<Instant> resetAt = refreshes.publicDataResetAt(companyId);
		return jobs.findCompanyJobs(companyId, Map.of(SCOPE_MODE, ProfileSyncMode.INITIAL_BUILD.name())).stream()
			.filter(job -> resetAt.map(reset -> !job.requestedAt().isBefore(reset)).orElse(true))
			.findFirst()
			.flatMap(job -> view(companyId, syncId(job)))
			.map(ProfileSyncView::summary);
	}

	/**
	 * 수집 상태. 기업 연결 사용자·관리자 후보가 볼 수 있다. 다른 기업의 syncId는 404.
	 */
	@Transactional(readOnly = true)
	public ProfileSyncView get(UUID userId, UUID companyId, UUID syncId) {
		membership.requirePublicViewer(userId, companyId);
		return view(companyId, syncId).orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
	}

	private Optional<ProfileSyncView> start(Company company, ProfileSyncMode mode, List<ProfileSource> targets,
		StartOptions options) {
		UUID syncId = IdGenerator.newId();
		Map<String, Object> scope = new HashMap<>(options.extraScope());
		scope.putAll(Map.of(SCOPE_SYNC_ID, syncId.toString(), SCOPE_MODE, mode.name(),
			SCOPE_REQUESTED_SOURCES, targets.stream().map(Enum::name).toList(),
			SCOPE_BIZNO, company.getBusinessRegistrationNo()));
		String prefix = options.keyPrefix() != null ? options.keyPrefix() : "profile-sync:" + syncId;
		boolean any = false;
		for (ProfileSource source : targets) {
			for (String domain : sources.enabledDomains(source)) {
				String key = source.name() + "/" + domain;
				if (!options.include().test(key)) {
					continue;
				}
				jobs.enqueue(new EnqueueCommand(company.getId(), source.name(), domain, scope, Map.of(),
					jobKey(prefix, key)));
				any = true;
			}
		}
		return any ? view(company.getId(), syncId) : Optional.empty();
	}

	// 작업 멱등 키: 앞부분 + ":출처:도메인"
	private static String jobKey(String prefix, String sourceDomain) {
		return prefix + ":" + sourceDomain.replace('/', ':');
	}

	/**
	 * 수집 시작 방식.
	 *
	 * @param include    수집할 도메인("출처/도메인")인지
	 * @param extraScope 작업 범위에 더할 값
	 * @param keyPrefix  작업 멱등 키 앞부분. null이면 "profile-sync:{syncId}"(요청마다 새 작업)
	 */
	private record StartOptions(Predicate<String> include, Map<String, Object> extraScope, String keyPrefix) {

		// 켜진 도메인 전부, 요청마다 새 작업(관리자 요청·최초 수집)
		static final StartOptions ALL = new StartOptions(key -> true, Map.of(), null);
	}

	private Optional<UUID> runningSyncId(UUID companyId) {
		return jobs.findActiveCompanyJobs(companyId).stream()
			.filter(job -> job.scope().containsKey(SCOPE_SYNC_ID))
			.max(Comparator.comparing(JobSummary::requestedAt))
			.map(ProfileSyncService::syncId);
	}

	private Optional<ProfileSyncView> view(UUID companyId, UUID syncId) {
		List<JobSummary> syncJobs = jobs.findCompanyJobs(companyId, Map.of(SCOPE_SYNC_ID, syncId.toString()));
		if (syncJobs.isEmpty()) {
			return Optional.empty();
		}
		Map<String, Object> scope = syncJobs.getFirst().scope();
		List<SourceStatus> statuses = new ArrayList<>();
		for (Object name : (List<?>)scope.get(SCOPE_REQUESTED_SOURCES)) {
			ProfileSource source = ProfileSource.valueOf(name.toString());
			List<JobSummary> sourceJobs = syncJobs.stream()
				.filter(job -> job.sourceSystem().equals(source.name()))
				.toList();
			statuses.add(sourceJobs.isEmpty() ? SourceStatus.skipped(source, skipReason(source))
				: SourceStatus.of(source, sourceJobs));
		}
		Instant requestedAt = syncJobs.stream().map(JobSummary::requestedAt).min(Comparator.naturalOrder())
			.orElseThrow();
		return Optional.of(new ProfileSyncView(syncId, ProfileSyncMode.valueOf(scope.get(SCOPE_MODE).toString()),
			SyncStatus.of(syncJobs), requestedAt, statuses));
	}

	private static String skipReason(ProfileSource source) {
		return source.excluded() ? SOURCE_EXCLUDED : SOURCE_DISABLED;
	}

	private static UUID syncId(JobSummary job) {
		return UUID.fromString(job.scope().get(SCOPE_SYNC_ID).toString());
	}

	private static List<ProfileSource> parse(List<String> requested) {
		if (requested == null || requested.isEmpty()) {
			return List.of(ProfileSource.values());
		}
		Set<ProfileSource> parsed = new LinkedHashSet<>();
		for (String code : requested) {
			try {
				parsed.add(ProfileSource.valueOf(code.strip()));
			} catch (IllegalArgumentException e) {
				throw new BusinessException(CommonErrorCode.VALIDATION_ERROR, CommonErrorCode.VALIDATION_ERROR.message(),
					List.of(new FieldErrorDetail("sources", "알 수 없는 출처 코드입니다: " + code)));
			}
		}
		if (parsed.stream().allMatch(ProfileSource::excluded)) {
			throw new BusinessException(CommonErrorCode.VALIDATION_ERROR, CommonErrorCode.VALIDATION_ERROR.message(),
				List.of(new FieldErrorDetail("sources", "수집하지 않는 출처만 요청했습니다.")));
		}
		// 응답 순서를 출처 선언 순서로 맞춘다
		return parsed.stream().sorted().toList();
	}

	/**
	 * 수집 상태. 작업 여러 건을 하나로 합친다.
	 * <ul>
	 *   <li>진행 중인 작업이 있으면: 하나라도 시작했거나 끝났으면 PROCESSING, 모두 시작 전이면 QUEUED. 재시도 대기는 시작한 것으로 본다</li>
	 *   <li>모두 끝났으면: 전부 성공 SUCCEEDED, 성공 없음 FAILED, 일부 성공 PARTIAL</li>
	 *   <li>SKIPPED는 출처별 상태에만 쓴다(작업을 만들지 않은 출처)</li>
	 * </ul>
	 */
	public enum SyncStatus {
		QUEUED, PROCESSING, SUCCEEDED, PARTIAL, FAILED, SKIPPED;

		static SyncStatus of(List<JobSummary> jobs) {
			boolean active = jobs.stream().anyMatch(SyncStatus::isActive);
			if (active) {
				boolean started = jobs.stream()
					.anyMatch(job -> !"QUEUED".equals(job.jobStatus()) || job.attemptCount() > 0);
				return started ? PROCESSING : QUEUED;
			}
			long succeeded = jobs.stream().filter(job -> "SUCCEEDED".equals(job.jobStatus())).count();
			if (succeeded == jobs.size()) {
				return SUCCEEDED;
			}
			return succeeded == 0 ? FAILED : PARTIAL;
		}

		private static boolean isActive(JobSummary job) {
			return "QUEUED".equals(job.jobStatus()) || "PROCESSING".equals(job.jobStatus());
		}
	}

	/**
	 * @param jobStatus      전체 상태(작업을 만든 출처만으로 계산)
	 * @param sourceStatuses 요청한 출처별 상태. 출처 선언 순서
	 */
	public record ProfileSyncView(UUID syncId, ProfileSyncMode mode, SyncStatus jobStatus, Instant requestedAt,
								  List<SourceStatus> sourceStatuses) {

		public ProfileSyncSummary summary() {
			return new ProfileSyncSummary(syncId, jobStatus);
		}
	}

	/**
	 * 가입 응답(API 명세 6.2 profileSync)용 요약.
	 */
	public record ProfileSyncSummary(UUID syncId, SyncStatus jobStatus) {
	}

	/**
	 * @param reason      SKIPPED 사유(SOURCE_EXCLUDED: 수집하지 않기로 한 출처, SOURCE_DISABLED: 지금 수집기·인증키가 없음).
	 *                    그 밖에는 null
	 * @param startedAt   이 출처의 작업이 처음 시작한 시각. 아직 시작 전이면 null
	 * @param completedAt 이 출처의 작업이 모두 끝난 시각. 진행 중이면 null
	 */
	public record SourceStatus(ProfileSource source, SyncStatus status, String reason, Instant startedAt,
							   Instant completedAt) {

		static SourceStatus skipped(ProfileSource source, String reason) {
			return new SourceStatus(source, SyncStatus.SKIPPED, reason, null, null);
		}

		static SourceStatus of(ProfileSource source, List<JobSummary> jobs) {
			SyncStatus status = SyncStatus.of(jobs);
			Instant startedAt = jobs.stream().map(JobSummary::startedAt).filter(Objects::nonNull)
				.min(Comparator.naturalOrder()).orElse(null);
			boolean finished = status != SyncStatus.QUEUED && status != SyncStatus.PROCESSING;
			Instant completedAt = finished ? jobs.stream().map(JobSummary::completedAt).filter(Objects::nonNull)
				.max(Comparator.naturalOrder()).orElse(null) : null;
			return new SourceStatus(source, status, null, startedAt, completedAt);
		}
	}
}
