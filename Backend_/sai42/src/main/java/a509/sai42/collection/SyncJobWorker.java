package a509.sai42.collection;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.collection.SourceCollector.Completed;
import a509.sai42.collection.SourceCollector.Failed;
import a509.sai42.collection.SourceCollector.LeaseLost;
import a509.sai42.collection.SourceCollector.Outcome;

/**
 * 수집 작업 실행자. 작업을 가져가 출처·도메인에 맞는 수집기에 넘기고 결과를 기록한다. 외부 호출이 있으므로 트랜잭션 밖에서 돈다.
 * 스케줄은 sai42.scheduling.enabled=false(테스트)면 꺼지며, 테스트는 {@link #runOnce()}를 직접 호출한다.
 */
@Component
public class SyncJobWorker {

	static final String NO_COLLECTOR = "NO_COLLECTOR";
	static final String COLLECTOR_ERROR = "COLLECTOR_ERROR";
	private static final Logger log = LoggerFactory.getLogger(SyncJobWorker.class);

	private final SyncJobService jobs;
	private final CollectionProperties properties;
	private final Map<String, SourceCollector> collectors;
	private final TransactionTemplate transactions;
	private final String owner = "worker-" + UUID.randomUUID();

	public SyncJobWorker(SyncJobService jobs, CollectionProperties properties, List<SourceCollector> collectors,
		TransactionTemplate transactions) {
		this.jobs = jobs;
		this.properties = properties;
		this.transactions = transactions;
		this.collectors = collectors.stream()
			.collect(Collectors.toMap(collector -> key(collector.sourceSystem(), collector.domainCode()),
				Function.identity()));
	}

	@Scheduled(fixedDelayString = "${sai42.collection.poll-interval-ms:5000}")
	public void poll() {
		runOnce();
	}

	@Scheduled(fixedDelayString = "${sai42.collection.lease-recovery-interval-ms:60000}")
	public void recover() {
		int recovered = jobs.recoverExpiredLeases();
		if (recovered > 0) {
			log.warn("점유 시간이 지난 수집 작업 {}건을 되돌렸습니다.", recovered);
		}
	}

	/**
	 * 작업을 한 건씩 가져가 실행한다. 한 번에 최대 batch-size건이고, 대기 작업이 없으면 멈춘다.
	 * <p>묶음으로 한꺼번에 가져가면 앞 작업이 오래 걸리는 동안(예: 낙찰 3년 수집) 뒤 작업의 점유가 연장 없이 만료돼, 회수·시도 소진·
	 * 저장 못 하는 외부 호출이 생긴다. 실행 직전에 가져가 점유를 실행 중인 작업에만 둔다.</p>
	 *
	 * @return 처리한 작업 수
	 */
	public int runOnce() {
		int processed = 0;
		while (processed < properties.batchSize()) {
			List<SyncJob> claimed = jobs.claim(owner, 1);
			if (claimed.isEmpty()) {
				break;
			}
			run(claimed.getFirst());
			processed++;
		}
		return processed;
	}

	private void run(SyncJob job) {
		SourceCollector collector = collectors.get(key(job.sourceSystem(), job.domainCode()));
		if (collector == null) {
			jobs.fail(job.id(), job.leaseToken(), NO_COLLECTOR,
				"수집기가 없습니다: " + job.sourceSystem() + "/" + job.domainCode(), false);
			return;
		}
		Outcome outcome;
		try {
			outcome = collector.collect(job, new JobProgress(job));
		} catch (RuntimeException e) {
			log.warn("수집 작업 실패 jobId={} source={}/{} cause={}", job.id(), job.sourceSystem(), job.domainCode(),
				e.getClass().getSimpleName());
			outcome = new Failed(COLLECTOR_ERROR, e.getClass().getSimpleName(), true);
		}
		switch (outcome) {
			case Completed completed -> jobs.complete(job.id(), job.leaseToken(), completed.evidence());
			case Failed failed -> jobs.fail(job.id(), job.leaseToken(), failed.errorCode(), failed.errorMessage(),
				failed.retryable());
			case LeaseLost ignored -> log.info("수집 작업 점유를 잃어 멈췄습니다. jobId={}", job.id());
		}
	}

	// 마지막으로 저장한 위치를 기억해 두고, 다음 저장은 그 위치에서 이어질 때만 반영한다
	private final class JobProgress implements SourceCollector.Progress {

		private final SyncJob job;
		private Map<String, Object> last;

		private JobProgress(SyncJob job) {
			this.job = job;
			this.last = new HashMap<>(job.checkpoint());
		}

		@Override
		public boolean save(Map<String, Object> checkpoint) {
			boolean saved = jobs.saveCheckpoint(job.id(), job.leaseToken(), last, checkpoint);
			if (saved) {
				last = new HashMap<>(checkpoint);
			}
			return saved;
		}

		@Override
		public <T> Optional<T> storeResult(Supplier<T> writes) {
			return transactions.execute(status -> jobs.holdLease(job.id(), job.leaseToken())
				? Optional.of(Objects.requireNonNull(writes.get(), "적재 결과가 null입니다."))
				: Optional.empty());
		}
	}

	private static String key(String sourceSystem, String domainCode) {
		return sourceSystem + "/" + domainCode;
	}
}
