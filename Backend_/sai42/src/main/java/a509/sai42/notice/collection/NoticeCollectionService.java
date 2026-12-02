package a509.sai42.notice.collection;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.json.JsonMapper;

import a509.sai42.integration.procurement.notice.BidNoticeApiClient;
import a509.sai42.integration.procurement.notice.BidNoticeApiException;
import a509.sai42.integration.procurement.notice.BidNoticeApiProperties;
import a509.sai42.notice.collection.NoticeCollectionCriteria.StopRule;
import a509.sai42.notice.collection.NoticePageFetcher.PageFetch;
import a509.sai42.notice.collection.NoticeSyncJobService.EnqueueCommand;
import a509.sai42.notice.collection.NoticeSyncJobService.Enqueued;
import a509.sai42.notice.collection.NoticeSyncJobService.FailOutcome;
import a509.sai42.notice.attachment.NoticeDocumentRegistrar;
import a509.sai42.notice.basic.NoticeBasicDataWriter;
import a509.sai42.notice.basic.NoticeBasicDataWriter.SourceRecord;
import a509.sai42.notice.version.CancellationJudgment;
import a509.sai42.notice.version.NoticeDraftInputs;
import a509.sai42.notice.version.NoticeDraftInputs.Lookups;
import a509.sai42.notice.version.NoticeRevisionWriter;
import a509.sai42.notice.version.NoticeRevisionWriter.DraftOutcome;
import a509.sai42.notice.version.NoticeRevisionWriter.DraftRevision;
import a509.sai42.notice.version.NoticeCancellationJudge;
import a509.sai42.notice.version.ObservedServiceNotice;
import a509.sai42.notice.version.OpportunityRegistry;
import a509.sai42.notice.version.OpportunityRegistry.RegistrationOutcome;
import a509.sai42.notice.version.ServiceNoticeObservations;

/**
 * 나라장터 용역 공고 기본 수집 실행기. 한 번 실행하면 조회 범위를 고정한 047 NOTICE 작업을 등록·선점하고,
 * 페이지마다 목록을 받아 정상 판정 공고를 {@link OpportunityRegistry#register}로 002에 등록하고, 같은 페이지 트랜잭션에서
 * 003 DRAFT·015 seq=1({@link NoticeRevisionWriter#createDraftIfAbsent})과 024·025 기관·금액({@link NoticeBasicDataWriter})을 저장한다
 * (2026-11-04, input_components_json ERD 11-04 계약). 139는 DRAFT 단계에서 만들지 않는다.
 * 스케줄({@link NoticeCollectionScheduler})과 테스트가 같은 {@link #collect(CollectionWindow)}를 부른다.
 *
 * <p><b>실행 흐름</b></p>
 * <ol>
 *   <li>서비스키가 없으면 작업을 만들지 않고 건너뛴다(외부 호출 없음).</li>
 *   <li>만료된 NOTICE 점유를 회수한 뒤, 조회 범위(실행 시점 직전 {@code window}, 분 단위)를 고정한 작업을 등록한다.
 *       멱등 키는 조회 범위로 만들므로 같은 분에 여러 서버가 실행해도 작업은 하나다.</li>
 *   <li>도메인의 대기 작업을 하나씩 선점해 실행한다. 재시도 시각이 지난 이전 범위의 실패 작업도 같은 경로로 재개된다
 *       (진행 위치의 다음 페이지부터).</li>
 *   <li>페이지: HTTP 호출은 트랜잭션 밖({@link NoticePageFetcher}, 041 기록). 정상 판정 공고마다 조건 조회 3종도 트랜잭션 밖에서
 *       받는다({@link NoticeLookupFetcher}, 페이지마다 041). 조회 실패·전체 확보 판정 불가면 페이지를 저장하지 않고 작업을 닫는다. 그 뒤 한 트랜잭션에서 점유 확인(행 잠금) →
 *       관측 변환·취소 판정 → NORMAL만 002 등록 → 003 DRAFT·015 → 기관·금액 → 진행 위치 전진(기대 checkpoint CAS)을 커밋한다. 점유를 잃었으면 롤백하고 멈춘다.</li>
 *   <li>종료 규칙 {@link StopRule#DOCUMENTED_EMPTY_PAGE}: 응답 계약({@code BidNoticeApiClient})상 범위 밖 페이지는
 *       {@code totalCount > 0}·빈 items, 조건 불일치는 {@code totalCount = 0}·빈 items로 온다. 빈 페이지를 받아 커밋하면
 *       <b>기본 공고 관측 완료</b>다. 호출 실패는 종료가 아니라 실패 기록이다(중간 페이지 실패를 완료로 보지 않음).</li>
 * </ol>
 *
 * <p><b>공백 보충·재수집</b>: 정기 수집은 같은 정책으로 끝까지 관측한 마지막 범위의 종료 시각부터 이어 받는다({@link #dailyWindow}).
 * 관측 완료로 닫힌 작업(FAILED·{@value #COMPLETION_CRITERIA_UNMET})은 방치되는 것이 아니라 고정 범위(scope·완료 기준)·checkpoint·
 * 041 호출 이력이 남은 "완료 단계 대기" 작업이다. 003·outbox 완료 단계가 붙으면 정책 버전을 올려 같은 범위를 새 작업으로 다시 수집하거나
 * (키에 정책 버전 포함), {@link #collect(CollectionWindow)}에 범위를 넘겨 수동 재수집한다. 041 원문은 보관하지 않으므로(NOT_STORED)
 * 완료는 재호출로 한다.</p>
 *
 * <p><b>수집 완료(2026-11-05).</b> 047 {@code collection_complete = true}(SUCCEEDED)는 ERD 5.2.2 완료 기준을 만족할 때만 쓴다.
 * <ul>
 *   <li>003 정규화 적재: 정상 판정 공고는 모두 페이지 TX에서 003 DRAFT(같은 입력이면 기존 버전)까지 커밋된다 → 미반영 DB 쓰기 0.</li>
 *   <li>{@code mandatory_record_validation}: 받은 기록 중 <b>미처리 기록</b>(판정 보류·같은 응답 안 내용 충돌·식별 키 없음·
 *       취소 반영이 꺼져 ACTIVE로 남는 취소 공고)을 페이지마다 checkpoint {@value #UNRESOLVED_RECORDS}에 누적하고, 0일 때만 완료.
 *       누적 키가 없던 이전 실행의 페이지가 섞이면 알 수 없으므로 완료하지 않는다.</li>
 *   <li>{@code require_outbox_registration}: 139는 003 DRAFT→FINALIZED 전이와 같은 TX에서 기록한다(BE3 확정, DB-02 재협의 제외).
 *       수집 실행은 FINALIZED를 만들지 않으므로 이 실행이 등록해야 할 139는 없다 → 충족. 최종화·139는 최종화 실행기 몫이다.</li>
 * </ul>
 * 미처리 기록이 있으면 재시도 불가 {@value #COMPLETION_CRITERIA_UNMET}로 닫는다(관측 완료, 공백 보충 범위 계산에는 똑같이 쓰임).</p>
 *
 * <p><b>새 버전으로 적재하지 않는 입력</b>: 취소 판정(CANCELLED)·판정 보류(UNDETERMINED)·같은 응답 안 내용 충돌·식별 키
 * 없는 항목은 003 새 버전을 만들지 않는다. 취소 판정은 취소 반영({@code sai42.notice.cancellation.enabled})이 켜져 있으면
 * 같은 페이지 TX에서 {@link a509.sai42.notice.version.NoticeCancellationService}가 002·신청 단위를 CANCELLED로 바꾸고 BE3
 * 무효화를 부르며, 꺼져 있으면 기록만 한다. 보류·충돌·식별 불가는 별도 테이블·JSON 키를 만들지 않고 실행 결과({@link JobRun})와
 * 작업 종료 메시지에 건수를, 로그에 공고번호·사유를 남긴다. 조용히 버리지 않는다.</p>
 */
@Component
public class NoticeCollectionService {

	/** 047 {@code domain_code}. NOTICE 값 사전이 없어 BE2가 정한 값(용역 공고 목록). */
	public static final String DOMAIN_CODE = "SERVICE_NOTICE_LIST";
	/** 수집 정책 버전(041 policy_version·047 완료 기준). 실행 직전 window 기간 조회, 빈 페이지 종료. */
	public static final String POLICY_VERSION = "recent-window-v1";
	/** 작업 파티션: 용역 공고 목록 하나. */
	public static final String PARTITION = "service";
	/** 멱등 키 접두어. 정책 버전을 포함해, 완료 단계가 붙은 새 정책은 같은 범위를 새 작업으로 다시 수집할 수 있다. */
	public static final String KEY_PREFIX = "notice-collection:" + DOMAIN_CODE + ":" + POLICY_VERSION + ":";
	/** 공고번호 재확인 정책(NTC-001, inqryDiv=2). 기간 수집 보충 계산에 섞이지 않게 정책을 나눈다. */
	public static final String RECHECK_POLICY_VERSION = "notice-recheck-v1";
	static final String RECHECK_PARTITION_PREFIX = "recheck:";
	static final String RECHECK_KEY_PREFIX = "notice-collection:" + DOMAIN_CODE + ":" + RECHECK_POLICY_VERSION + ":";
	static final String COMPLETION_CRITERIA_UNMET = "COMPLETION_CRITERIA_UNMET";
	/** checkpoint 키: 커밋한 페이지들의 미처리 기록 누적 수(2026-11-05). 0일 때만 수집 완료. */
	static final String UNRESOLVED_RECORDS = "unresolved_records";
	static final String PAGE_LIMIT_EXCEEDED = "PAGE_LIMIT_EXCEEDED";
	static final String COLLECTOR_ERROR = "COLLECTOR_ERROR";
	static final String SKIPPED_NO_SERVICE_KEY = "NO_SERVICE_KEY";
	private static final ZoneId PROVIDER_ZONE = ZoneId.of("Asia/Seoul");
	private static final DateTimeFormatter KEY_FORMAT = DateTimeFormatter.ofPattern("yyyyMMddHHmm");
	private static final Logger log = LoggerFactory.getLogger(NoticeCollectionService.class);

	private final NoticeSyncJobService jobs;
	private final NoticePageFetcher fetcher;
	private final NoticeLookupFetcher lookupFetcher;
	private final OpportunityRegistry registry;
	private final NoticeRevisionWriter revisions;
	private final NoticeBasicDataWriter basicData;
	private final NoticeDocumentRegistrar documents;
	private final JsonMapper jsonMapper;
	private final BidNoticeApiProperties apiProperties;
	private final NoticeCollectionProperties properties;
	private final TransactionTemplate transactions;
	private final Clock clock;
	/** 공고 취소 반영(102, 기본 꺼짐). null이면 취소 공고를 기록만 한다. */
	private final a509.sai42.notice.version.NoticeCancellationService cancellation;
	private final String owner = "notice-collector-" + UUID.randomUUID();

	/** 취소 반영 없이 만든다(테스트·기존 호출). 취소 공고는 기록만 한다. */
	public NoticeCollectionService(NoticeSyncJobService jobs, NoticePageFetcher fetcher,
		NoticeLookupFetcher lookupFetcher, OpportunityRegistry registry,
		NoticeRevisionWriter revisions, NoticeBasicDataWriter basicData, NoticeDocumentRegistrar documents,
		JsonMapper jsonMapper,
		BidNoticeApiProperties apiProperties, NoticeCollectionProperties properties,
		PlatformTransactionManager transactionManager, Clock clock) {
		this(jobs, fetcher, lookupFetcher, registry, revisions, basicData, documents, jsonMapper, apiProperties, properties,
			transactionManager, clock, null);
	}

	@org.springframework.beans.factory.annotation.Autowired
	public NoticeCollectionService(NoticeSyncJobService jobs, NoticePageFetcher fetcher,
		NoticeLookupFetcher lookupFetcher, OpportunityRegistry registry,
		NoticeRevisionWriter revisions, NoticeBasicDataWriter basicData, NoticeDocumentRegistrar documents,
		JsonMapper jsonMapper,
		BidNoticeApiProperties apiProperties, NoticeCollectionProperties properties,
		PlatformTransactionManager transactionManager, Clock clock,
		a509.sai42.notice.version.NoticeCancellationService cancellation) {
		this.cancellation = cancellation;
		this.jobs = jobs;
		this.fetcher = fetcher;
		this.lookupFetcher = lookupFetcher;
		this.registry = registry;
		this.revisions = revisions;
		this.basicData = basicData;
		this.documents = documents;
		this.jsonMapper = jsonMapper;
		this.apiProperties = apiProperties;
		this.properties = properties;
		this.transactions = new TransactionTemplate(transactionManager);
		this.clock = clock;
	}

	/**
	 * 정기 수집 1회. 기본 범위는 실행 시점 직전 {@code window}(24시간)이지만, 같은 정책으로 끝까지 관측한 마지막 범위의 종료 시각이
	 * 그보다 이르면 거기서부터 이어 받는다(서버 중단으로 cron이 빠졌거나 이전 작업이 최종 실패한 공백 보충). 보충은
	 * {@code maxBackfill}(기본 7일)까지만 자동이고, 더 오래된 범위는 {@link #collect(CollectionWindow)}로 수동 재수집한다.
	 * 범위가 겹쳐도 002는 UNIQUE·ON CONFLICT로 한 행이다.
	 */
	public RunReport collectDaily() {
		// 나라장터 목록 조회는 조회 기간이 길면 07(입력범위값 초과)로 거절한다(2026-11-12 운영: 7일 구간 실패, 24시간 정상).
		// 보충 범위가 window보다 길면 window 단위로 잘라 오래된 구간부터 순서대로 수집한다. 한 구간이 끝까지 관측되지 않으면
		// 거기서 멈춘다(뒤 구간을 먼저 덮으면 마지막 관측 범위 끝이 앞질러 가서 빈 구간이 남는다).
		List<CollectionWindow> windows = dailyWindows(now());
		RunReport last = null;
		int recovered = 0;
		List<JobRun> runs = new ArrayList<>();
		for (CollectionWindow window : windows) {
			last = collect(window);
			if (last.skipped()) {
				return last;
			}
			recovered += last.recoveredLeases();
			runs.addAll(last.runs());
			UUID jobId = last.enqueued().jobId();
			boolean observed = last.runs().stream().anyMatch(r -> r.jobId().equals(jobId)
				&& (r.status() == JobRun.Status.COMPLETED || r.status() == JobRun.Status.OBSERVED));
			if (!observed) {
				if (windows.size() > 1) {
					log.warn("공고 보충 수집을 구간 {}~{}에서 멈춥니다(끝까지 관측하지 못함). 다음 실행이 이 구간부터 다시 받습니다.",
						window.inquiryFrom(), window.inquiryTo());
				}
				break;
			}
		}
		return new RunReport(null, last.enqueued(), recovered, runs);
	}

	/** {@link #dailyWindow} 범위를 {@code window}(24시간) 이하 구간으로 자른 목록(오래된 순). */
	List<CollectionWindow> dailyWindows(Instant now) {
		CollectionWindow whole = dailyWindow(now);
		List<CollectionWindow> windows = new ArrayList<>();
		Instant from = whole.inquiryFrom();
		while (from.plus(properties.window()).isBefore(whole.inquiryTo())) {
			Instant to = from.plus(properties.window());
			windows.add(CollectionWindow.between(from, to));
			from = to;
		}
		windows.add(CollectionWindow.between(from, whole.inquiryTo()));
		return windows;
	}

	CollectionWindow dailyWindow(Instant now) {
		Instant to = now.truncatedTo(ChronoUnit.MINUTES);
		Instant from = to.minus(properties.window());
		Instant floor = to.minus(properties.maxBackfill());
		Optional<Instant> covered = jobs.latestCoveredInquiryTo(DOMAIN_CODE, POLICY_VERSION, COMPLETION_CRITERIA_UNMET);
		if (covered.isPresent() && covered.get().isBefore(from)) {
			Instant resume = covered.get().isBefore(floor) ? floor : covered.get();
			log.warn("마지막 관측 범위 끝({})이 기본 범위 시작({})보다 일러 {}부터 이어 받습니다(최대 보충 {}).", covered.get(),
				from, resume, properties.maxBackfill());
			from = resume;
		}
		return CollectionWindow.between(from, to);
	}

	/**
	 * 주어진 조회 범위의 작업을 등록하고, 이 도메인의 대기 작업을 모두 실행한다. 외부 호출은 트랜잭션 밖에서 한다.
	 */
	public RunReport collect(CollectionWindow window) {
		Objects.requireNonNull(window, "window");
		if (!apiProperties.hasServiceKey()) {
			log.warn("나라장터 서비스키가 없어 공고 수집을 건너뜁니다(작업 미등록).");
			return new RunReport(SKIPPED_NO_SERVICE_KEY, null, 0, List.of());
		}
		int recovered = jobs.recoverExpiredLeases();
		if (recovered > 0) {
			log.warn("점유 시간이 지난 공고 수집 작업 {}건을 되돌렸습니다.", recovered);
		}
		Enqueued enqueued = jobs.enqueue(new EnqueueCommand(DOMAIN_CODE, window.scope(), window.criteria(),
			window.idempotencyKey(), properties.maxAttempts()));
		List<JobRun> runs = new ArrayList<>();
		while (true) {
			List<NoticeSyncJob> claimed = jobs.claim(DOMAIN_CODE, owner, 1, properties.lease());
			if (claimed.isEmpty()) {
				break;
			}
			runs.add(run(claimed.getFirst()));
		}
		return new RunReport(null, enqueued, recovered, runs);
	}

	private JobRun run(NoticeSyncJob claimed) {
		NoticeSyncJob job = claimed;
		Counts counts = Counts.ZERO;
		while (true) {
			if (job.nextPageNo() > properties.maxPages()) {
				return finish(job, counts, PAGE_LIMIT_EXCEEDED,
					"페이지 상한(" + properties.maxPages() + ")을 넘어 중단. " + counts.describe(), false);
			}
			PageFetch page;
			try {
				page = fetcher.fetchNextPage(job, properties.pageSize());
			} catch (BidNoticeApiException e) {
				return finish(job, counts, e.failureType().name(), e.getMessage(), e.retryable());
			} catch (IllegalStateException e) {
				return finish(job, counts, COLLECTOR_ERROR, e.getMessage(), false);
			} catch (RuntimeException e) {
				log.warn("공고 페이지 처리 실패 jobId={} pageNo={} cause={}", job.id(), job.nextPageNo(),
					e.getClass().getSimpleName());
				return finish(job, counts, COLLECTOR_ERROR, e.getClass().getSimpleName(), true);
			}
			// 조건 조회 3종은 페이지 트랜잭션 밖에서 받는다. 실패하거나 전체 확보를 판정할 수 없으면 이 페이지를 저장하지 않고
			// (checkpoint 유지, 041 보존) 기존 오류 분류대로 작업을 닫는다. 재시도하면 같은 페이지부터 다시 받는다
			Map<Integer, Lookups> lookups;
			try {
				lookups = fetchLookups(job, page);
			} catch (BidNoticeApiException e) {
				return finish(job, counts, e.failureType().name(), e.getMessage(), e.retryable());
			} catch (NoticeLookupFetcher.LookupIncompleteException e) {
				return finish(job, counts, e.errorCode(), e.getMessage(), e.retryable());
			} catch (RuntimeException e) {
				log.warn("공고 조건 조회 실패 jobId={} pageNo={} cause={}", job.id(), page.pageNo(),
					e.getClass().getSimpleName());
				return finish(job, counts, COLLECTOR_ERROR, e.getClass().getSimpleName(), true);
			}
			Optional<PageCommit> committed;
			try {
				committed = commitPage(job, page, lookups);
			} catch (RuntimeException e) {
				// 페이지 트랜잭션(002·003·015·024·025·checkpoint)은 이미 롤백됐다. 진행 위치는 그대로 두고 재시도 가능 실패로 닫는다
				log.warn("공고 페이지 저장 실패 jobId={} pageNo={} cause={}", job.id(), page.pageNo(),
					e.getClass().getSimpleName());
				return finish(job, counts, COLLECTOR_ERROR, "페이지 저장 실패: " + e.getClass().getSimpleName(), true);
			}
			if (committed.isEmpty()) {
				log.info("공고 수집 작업 점유를 잃어 멈췄습니다. jobId={} pageNo={}", job.id(), page.pageNo());
				return new JobRun(job.id(), JobRun.Status.LEASE_LOST, counts, null, null);
			}
			counts = counts.plus(committed.get().counts());
			job = job.withCheckpoint(committed.get().checkpoint());
			if (page.result().outcome().isEmpty()) {
				// DOCUMENTED_EMPTY_PAGE: 빈 페이지를 커밋했으면 기본 관측 완료. 미처리 기록이 없을 때만 수집 완료(047 SUCCEEDED)
				return closeObserved(job, page, counts);
			}
		}
	}

	/**
	 * 관측 완료 작업을 닫는다. checkpoint에 누적한 미처리 기록(보류·같은 응답 안 충돌·식별 키 없음·반영 안 된 취소)이 0일 때만
	 * 완료 증거와 함께 SUCCEEDED로, 아니면(또는 누적 값이 없는 이전 실행이면) {@value #COMPLETION_CRITERIA_UNMET}로 닫는다.
	 */
	private JobRun closeObserved(NoticeSyncJob job, PageFetch page, Counts counts) {
		Object unresolved = job.checkpoint().get(UNRESOLVED_RECORDS);
		if (unresolved == null) {
			return finish(job, counts, COMPLETION_CRITERIA_UNMET, "기본 공고 관측 완료. " + counts.describe()
				+ " 미처리 기록 누적 전 실행의 페이지가 있어 수집 완료를 판정하지 않음.", false);
		}
		long unresolvedCount = number(unresolved);
		if (unresolvedCount > 0) {
			return finish(job, counts, COMPLETION_CRITERIA_UNMET, "기본 공고 관측 완료. " + counts.describe()
				+ " 미처리 기록 " + unresolvedCount + "건(판정 보류·응답 안 충돌·식별 키 없음·반영 안 된 취소)이 있어 수집 완료로 표시하지 않음.",
				false);
		}
		CollectionCompletionEvidence evidence = new CollectionCompletionEvidence(now(), page.apiCallId(),
			NoticeCollectionCriteria.StopRule.DOCUMENTED_EMPTY_PAGE.name(), number(job.checkpoint().get("committed_pages")),
			number(job.checkpoint().get("committed_records")), page.result().totalCount(), 0, 0, true);
		if (!jobs.complete(job.id(), job.leaseToken(), evidence)) {
			log.info("공고 수집 완료 기록 전에 점유를 잃었습니다. jobId={}", job.id());
			return new JobRun(job.id(), JobRun.Status.LEASE_LOST, counts, null, null);
		}
		log.info("공고 수집 완료 jobId={} {}", job.id(), counts.describe());
		return new JobRun(job.id(), JobRun.Status.COMPLETED, counts, null, null);
	}

	private JobRun finish(NoticeSyncJob job, Counts counts, String errorCode, String message, boolean retryable) {
		FailOutcome outcome = jobs.fail(job.id(), job.leaseToken(), errorCode, message, retryable,
			properties.retryDelay());
		JobRun.Status status = switch (outcome) {
			case REQUEUED -> JobRun.Status.REQUEUED;
			case FAILED -> COMPLETION_CRITERIA_UNMET.equals(errorCode) ? JobRun.Status.OBSERVED : JobRun.Status.FAILED;
			case LEASE_REJECTED -> JobRun.Status.LEASE_LOST;
		};
		if (status == JobRun.Status.OBSERVED) {
			log.info("공고 기본 관측 완료 jobId={} {}", job.id(), counts.describe());
		} else {
			log.warn("공고 수집 작업 종료 jobId={} status={} errorCode={} {}", job.id(), status, errorCode,
				counts.describe());
		}
		return new JobRun(job.id(), status, counts, errorCode, message);
	}

	/**
	 * 한 페이지의 DB 반영: 점유 확인(행 잠금) → 판정·등록 → 진행 위치 전진을 한 트랜잭션으로. 점유를 잃었거나 진행 위치가
	 * 그사이 바뀌었으면 전부 롤백하고 empty.
	 */
	private Optional<PageCommit> commitPage(NoticeSyncJob job, PageFetch page, Map<Integer, Lookups> lookups) {
		return Optional.ofNullable(transactions.execute(status -> {
			if (!jobs.renewLease(job.id(), job.leaseToken(), properties.lease())) {
				status.setRollbackOnly();
				return null;
			}
			Instant observedAt = now();
			int[] unresolved = new int[1];
			Counts counts = register(job, page, observedAt, lookups, unresolved);
			Map<String, Object> next = advance(job.checkpoint(), page, counts.registered(), unresolved[0], observedAt);
			if (!jobs.commitPage(job.id(), job.leaseToken(), job.checkpoint(), next, properties.lease())) {
				status.setRollbackOnly();
				return null;
			}
			return new PageCommit(next, counts);
		}));
	}

	/**
	 * 정상 판정 공고마다 조건 조회 3종을 받는다(트랜잭션 밖). 키는 응답 안 위치(itemIndex).
	 */
	private Map<Integer, Lookups> fetchLookups(NoticeSyncJob job, PageFetch page) {
		Map<Integer, Lookups> lookups = new LinkedHashMap<>();
		for (ServiceNoticeObservations.LocatedNotice located : ServiceNoticeObservations.of(page.result().items())
			.located()) {
			ObservedServiceNotice notice = located.notice();
			if (NoticeCancellationJudge.judge(notice).kind() == CancellationJudgment.Kind.NORMAL) {
				lookups.put(located.itemIndex(), lookupFetcher.fetch(job, notice.identity().noticeNo(),
					notice.sourceNoticeOrder(), properties.pageSize(), properties.maxPages()));
			}
		}
		return lookups;
	}

	/**
	 * @param unresolvedOut [0]에 이 페이지의 미처리 기록 수(보류 + 응답 안 충돌 + 식별 키 없음 + 반영 안 된 취소)를 담는다
	 */
	private Counts register(NoticeSyncJob job, PageFetch page, Instant observedAt, Map<Integer, Lookups> lookups,
		int[] unresolvedOut) {
		ServiceNoticeObservations observations = ServiceNoticeObservations.of(page.result().items());
		List<Map<String, Object>> rawItems = observations.located().isEmpty() ? List.of() : rawItems(page);
		int created = 0;
		int updated = 0;
		int cancelled = 0;
		int undetermined = 0;
		int staleCancelled = 0;
		for (ServiceNoticeObservations.LocatedNotice located : observations.located()) {
			// 응답 안 원래 위치. 003 생성·기관·금액 저장(NoticeBasicDataWriter.SourceRecord) 연결 시 원천 위치로 쓴다
			ObservedServiceNotice notice = located.notice();
			CancellationJudgment judgment = NoticeCancellationJudge.judge(notice);
			RegistrationOutcome outcome = registry.register(judgment, observedAt);
			switch (outcome) {
				case RegistrationOutcome.Registered registered -> {
					if (registered.registration().created()) {
						created++;
					} else {
						updated++;
					}
					storeRevision(job, page, registered.registration().id(), located, rawItems,
						lookups.get(located.itemIndex()), observedAt);
				}
				case RegistrationOutcome.NotRegistered notRegistered -> {
					if (notRegistered.kind() == CancellationJudgment.Kind.CANCELLED) {
						cancelled++;
						// 102: 켜져 있으면 같은 페이지 TX에서 공고·신청 단위 CANCELLED + BE3 무효화(실패 시 페이지 전체 롤백)
						if (cancellation != null && cancellation.enabled()) {
							// 사건 원장 키: 이 취소 항목 원문의 지문(같은 항목을 다시 받으면 같은 사건)
							cancellation.cancel(judgment, observedAt, new a509.sai42.notice.version.NoticeCancellationService.Source(
								page.apiCallId(), located.itemIndex(),
								a509.sai42.notice.version.NoticeInputComponents.listItemSha256(rawItems.get(located.itemIndex()))));
						} else if (cancellation == null || cancellation.isActiveRegistered(judgment)) {
							// 취소 반영이 꺼져 ACTIVE로 남는 공고(또는 확인할 수 없음) — 수집 완료를 막는 미처리 기록
							staleCancelled++;
						}
					} else {
						undetermined++;
					}
					log.info("공고 미등록(저장 구조 없음) jobId={} pageNo={} itemIndex={} noticeNo={} kind={} observedKind={} reason={}",
						job.id(), page.pageNo(), located.itemIndex(), notice.identity().noticeNo(), notRegistered.kind(),
						judgment.observedKind(), judgment.undeterminedReason().map(Enum::name).orElse(null));
				}
			}
		}
		for (List<ObservedServiceNotice> group : observations.conflicts()) {
			log.warn("같은 응답 안 같은 공고·차수의 내용이 달라 저장하지 않음 jobId={} pageNo={} noticeNo={} order={} count={}",
				job.id(), page.pageNo(), group.getFirst().identity().noticeNo(), group.getFirst().sourceNoticeOrder(),
				group.size());
		}
		for (ServiceNoticeObservations.Rejected rejected : observations.rejected()) {
			log.warn("식별 키를 읽을 수 없어 저장하지 않음 jobId={} pageNo={} index={} reason={}", job.id(), page.pageNo(),
				rejected.index(), rejected.reason());
		}
		unresolvedOut[0] = undetermined + observations.conflicts().size() + observations.rejected().size() + staleCancelled;
		return new Counts(1, created, updated, cancelled, undetermined, observations.conflicts().size(),
			observations.rejected().size());
	}

	/**
	 * 등록된 정상 공고의 003 DRAFT·015 seq=1 생성(같은 입력이면 기존 버전) → DRAFT면 024·025 기관·금액 저장과
	 * 파일명·URL이 모두 있는 규격서의 006 PENDING·032 연결 행 등록(다운로드는 하지 않음). 페이지 트랜잭션 안에서
	 * 실행되므로 어느 단계든 실패하면 002 등록·checkpoint 전진까지 함께 롤백된다. 139는 만들지 않는다(최종화 때 기록).
	 * 이미 FINALIZED인 같은 입력은 재관측이라 하위 행을 쓰지 않는다.
	 */
	private void storeRevision(NoticeSyncJob job, PageFetch page, UUID opportunityId,
		ServiceNoticeObservations.LocatedNotice located, List<Map<String, Object>> rawItems, Lookups lookups,
		Instant observedAt) {
		if (lookups == null) {
			throw new IllegalStateException("정상 판정 공고의 조건 조회 결과가 없습니다. itemIndex=" + located.itemIndex());
		}
		ObservedServiceNotice notice = located.notice();
		int itemIndex = located.itemIndex();
		Map<String, Object> rawItem = rawItems.get(itemIndex);
		if (!notice.identity().noticeNo().equals(rawItem.get("bidNtceNo"))
			|| !Objects.equals(notice.sourceNoticeOrder(), rawItem.get("bidNtceOrd"))) {
			throw new IllegalStateException("응답 원문 위치와 관측 항목이 맞지 않습니다. itemIndex=" + itemIndex);
		}
		Optional<DraftRevision> draft = NoticeDraftInputs.fromListItem(opportunityId, notice, rawItem, page.apiCallId(),
			itemIndex, lookups, observedAt);
		if (draft.isEmpty()) {
			log.warn("공고명이 비어 공고 버전을 만들지 않음 jobId={} pageNo={} itemIndex={} noticeNo={}", job.id(),
				page.pageNo(), itemIndex, notice.identity().noticeNo());
			return;
		}
		DraftOutcome outcome = revisions.createOrRefreshDraft(draft.get());
		if ("DRAFT".equals(outcome.revisionStatus())) {
			basicData.write(outcome.revisionId(), notice.item(), new SourceRecord(page.apiCallId(), itemIndex));
			basicData.writeRestrictions(outcome.revisionId(), lookups);
			NoticeDocumentRegistrar.Result registered = documents.register(outcome.revisionId(), rawItem,
				page.apiCallId(), itemIndex);
			if (!registered.skippedSlots().isEmpty()) {
				log.info("파일명 또는 URL이 없어 문서 등록을 보류한 규격서 jobId={} noticeNo={} slots={}", job.id(),
					notice.identity().noticeNo(), registered.skippedSlots());
			}
		}
	}

	/** 응답 원문의 {@code response.body.items} 원소(필드 없음과 빈 문자열을 구분하려고 DTO가 아닌 원문을 쓴다). */
	@SuppressWarnings("unchecked")
	private List<Map<String, Object>> rawItems(PageFetch page) {
		String raw = page.result().rawResponse();
		if (raw == null) {
			throw new IllegalStateException("응답 원문이 없어 공고 입력 해시를 만들 수 없습니다.");
		}
		Map<String, Object> root = jsonMapper.readValue(raw, Map.class);
		Object items = root.get("response") instanceof Map<?, ?> response && response.get("body") instanceof Map<?, ?> body
			? body.get("items") : null;
		if (!(items instanceof List<?> list) || list.size() != page.result().items().size()) {
			throw new IllegalStateException("응답 원문 items가 매핑 결과와 맞지 않습니다.");
		}
		return (List<Map<String, Object>>) list;
	}

	/**
	 * ERD 5.2.2 checkpoint 전진: 커밋한 페이지의 041 호출 ID, 페이지·등록 수 누적, 다음 페이지 번호, 커밋 시각.
	 */
	static Map<String, Object> advance(Map<String, Object> checkpoint, PageFetch page, int registered,
		int unresolved, Instant committedAt) {
		Map<String, Object> next = new LinkedHashMap<>(checkpoint);
		next.put("last_committed_api_call_id", page.apiCallId().toString());
		long committedPages = number(checkpoint.get("committed_pages"));
		next.put("committed_pages", committedPages + 1);
		next.put("committed_records", number(checkpoint.get("committed_records")) + registered);
		// 미처리 기록 누적. 누적 키가 없는데 이미 커밋한 페이지가 있으면(이 값을 쓰기 전 실행) 알 수 없음(null)으로 남긴다
		Object previous = checkpoint.get(UNRESOLVED_RECORDS);
		next.put(UNRESOLVED_RECORDS, previous == null && committedPages > 0 ? null : number(previous) + unresolved);
		Map<String, Object> position = new LinkedHashMap<>();
		position.put("mode", "PAGE");
		position.put("next_page_no", page.pageNo() + 1);
		next.put("position", position);
		next.put("committed_at", committedAt.toString());
		return next;
	}

	private static long number(Object value) {
		return value instanceof Number n ? n.longValue() : 0L;
	}

	private Instant now() {
		return clock.instant().truncatedTo(ChronoUnit.MICROS);
	}

	private record PageCommit(Map<String, Object> checkpoint, Counts counts) {
	}

	/**
	 * 고정 조회 범위. 멱등 키는 범위(Asia/Seoul 분 단위, 원천 조회 파라미터와 같은 정밀도)로 만든다.
	 *
	 * @param idempotencyKey 047 멱등 키. 같은 범위를 다시 수집하려면(관측이 끝난 작업은 FAILED로 닫혀 있음) 다른 키를 준다
	 */
	public record CollectionWindow(Instant inquiryFrom, Instant inquiryTo, String idempotencyKey, String noticeNo) {

		public CollectionWindow(Instant inquiryFrom, Instant inquiryTo, String idempotencyKey) {
			this(inquiryFrom, inquiryTo, idempotencyKey, null);
		}

		/**
		 * 공고번호 재확인 작업(NTC-001, {@code inqryDiv=2}). 같은 공고·같은 분이면 같은 키. 정책 버전이 기간 수집과 달라
		 * 기간 수집의 "마지막 관측 범위"(보충 계산)에 섞이지 않는다.
		 */
		public static CollectionWindow recheck(String noticeNo, Instant at) {
			Instant to = at.truncatedTo(ChronoUnit.MINUTES);
			return new CollectionWindow(to, to, RECHECK_KEY_PREFIX + noticeNo + ":" + keyPart(to), noticeNo);
		}

		public CollectionWindow {
			Objects.requireNonNull(inquiryFrom, "inquiryFrom");
			Objects.requireNonNull(inquiryTo, "inquiryTo");
			if (inquiryFrom.isAfter(inquiryTo)) {
				throw new IllegalArgumentException("조회 시작은 종료보다 늦을 수 없습니다.");
			}
			if (idempotencyKey == null || idempotencyKey.isBlank()) {
				throw new IllegalArgumentException("idempotencyKey는 비어 있을 수 없습니다.");
			}
		}

		/**
		 * {@code end}(분 단위 절사) 직전 {@code window} 범위. 같은 분에 만들면 같은 키다.
		 */
		public static CollectionWindow endingAt(Instant end, Duration window) {
			Instant to = end.truncatedTo(ChronoUnit.MINUTES);
			return between(to.minus(window), to);
		}

		/** 범위(분 단위)로 키를 만든 고정 조회 범위. */
		public static CollectionWindow between(Instant from, Instant to) {
			return new CollectionWindow(from, to, KEY_PREFIX + keyPart(from) + "-" + keyPart(to));
		}

		public NoticeCollectionCriteria criteria() {
			return new NoticeCollectionCriteria(noticeNo == null ? POLICY_VERSION : RECHECK_POLICY_VERSION,
				ObservedServiceNotice.SOURCE_SYSTEM, BidNoticeApiClient.SERVICE_NAME,
				BidNoticeApiClient.SERVICE_NOTICE_LIST_OPERATION, NoticePageFetcher.ADAPTER_VERSION, inquiryFrom, inquiryTo,
				noticeNo == null ? PARTITION : RECHECK_PARTITION_PREFIX + noticeNo, StopRule.DOCUMENTED_EMPTY_PAGE, noticeNo);
		}

		public Map<String, Object> scope() {
			Map<String, Object> scope = new LinkedHashMap<>();
			scope.put("kind", noticeNo == null ? "service-notice-list" : "service-notice-recheck");
			scope.put("inquiry_from", inquiryFrom.toString());
			scope.put("inquiry_to", inquiryTo.toString());
			scope.put("partition", noticeNo == null ? PARTITION : RECHECK_PARTITION_PREFIX + noticeNo);
			if (noticeNo != null) {
				scope.put("notice_no", noticeNo);
			}
			return scope;
		}

		private static String keyPart(Instant instant) {
			return KEY_FORMAT.format(instant.atZone(PROVIDER_ZONE));
		}
	}

	/**
	 * 한 번의 {@link #collect} 결과.
	 *
	 * @param skippedReason 작업을 만들지 않고 건너뛴 이유(서비스키 없음). null이면 실행했다
	 * @param enqueued      이번 범위의 작업(새로 만들었는지 여부 포함). 건너뛰었으면 null
	 * @param recoveredLeases 되돌린 만료 점유 수
	 * @param runs          이번 호출에서 선점·실행한 작업들(이전 범위의 재시도 작업 포함)
	 */
	public record RunReport(String skippedReason, Enqueued enqueued, int recoveredLeases, List<JobRun> runs) {

		public RunReport {
			runs = List.copyOf(runs);
		}

		public boolean skipped() {
			return skippedReason != null;
		}

		public String summary() {
			if (skipped()) {
				return "건너뜀(" + skippedReason + ")";
			}
			StringBuilder text = new StringBuilder("작업 ").append(enqueued.jobId())
				.append(enqueued.created() ? "(신규)" : "(기존)").append(", 실행 ").append(runs.size()).append("건");
			for (JobRun run : runs) {
				text.append("; ").append(run.jobId()).append(' ').append(run.status()).append(' ')
					.append(run.counts().describe());
				if (run.errorCode() != null) {
					text.append(" code=").append(run.errorCode());
				}
			}
			return text.toString();
		}
	}

	/**
	 * 작업 하나의 실행 결과. 등록·갱신·취소·보류·충돌·거절 건수를 구분한다.
	 */
	public record JobRun(UUID jobId, Status status, Counts counts, String errorCode, String errorMessage) {

		public enum Status {
			/** 빈 페이지까지 커밋했고 미처리 기록이 없어 수집 완료. 047 SUCCEEDED·collection_complete = true(완료 증거 포함) */
			COMPLETED,
			/** 빈 페이지까지 커밋해 기본 공고 관측은 끝났지만 미처리 기록이 있음. 047은 완료 기준 미충족(COMPLETION_CRITERIA_UNMET)으로 닫힘 */
			OBSERVED,
			/** 재시도 가능 실패. 진행 위치를 보존한 채 QUEUED(재시도 대기) */
			REQUEUED,
			/** 재시도 불가 또는 시도 수 소진. 진행 위치 보존, FAILED */
			FAILED,
			/** 점유를 잃어 멈춤(다른 실행자가 이어서 함). 상태 변경 없음 */
			LEASE_LOST
		}
	}

	/**
	 * @param pages             커밋한 페이지 수(빈 종료 페이지 포함)
	 * @param registeredNew     002 신규 등록(정상 판정)
	 * @param registeredUpdated 002 관측 갱신(이미 있던 공고)
	 * @param cancelled         취소 판정이라 등록하지 않음
	 * @param undetermined      판정 보류라 등록하지 않음
	 * @param conflicting       같은 응답 안 내용 충돌 그룹 수(등록하지 않음)
	 * @param rejected          식별 키 없는 항목 수(등록하지 않음)
	 */
	public record Counts(int pages, int registeredNew, int registeredUpdated, int cancelled, int undetermined,
						 int conflicting, int rejected) {

		public static final Counts ZERO = new Counts(0, 0, 0, 0, 0, 0, 0);

		public int registered() {
			return registeredNew + registeredUpdated;
		}

		public Counts plus(Counts other) {
			return new Counts(pages + other.pages, registeredNew + other.registeredNew,
				registeredUpdated + other.registeredUpdated, cancelled + other.cancelled,
				undetermined + other.undetermined, conflicting + other.conflicting, rejected + other.rejected);
		}

		public String describe() {
			return "페이지 " + pages + ", 등록 " + registeredNew + ", 갱신 " + registeredUpdated + ", 취소 " + cancelled
				+ ", 보류 " + undetermined + ", 충돌 " + conflicting + ", 거절 " + rejected + ".";
		}
	}
}
