package a509.sai42.company.affiliation;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import a509.sai42.company.affiliation.AffiliationDocumentRepository.DisposalTarget;
import a509.sai42.company.affiliation.AffiliationDocumentRepository.StateRow;
import a509.sai42.company.affiliation.AffiliationEnums.DisposalStatus;
import a509.sai42.company.affiliation.AffiliationEnums.Status;
import a509.sai42.company.document.DocumentRepository;
import a509.sai42.company.document.DocumentUploadCleanupJob;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 종료된 소속 확인 요청의 제출 서류 파기(API 명세 6.6·6.17, OPS-004). 철회·대체·탈퇴·만료·반려·승인 등 종료 처리는 같은
 * 트랜잭션에서 파기 대기(126 disposal_status PENDING)만 남기고, 이 작업이 저장소에서 지운다.
 * <ol>
 *   <li>요청을 PROCESSING으로 선점한다(잠금 5분, 여러 서버에서도 한 번만)</li>
 *   <li>서류마다 파일(076)을 삭제 대기로 두고 저장소에서 지운다(기업 문서와 같은 삭제 메서드, 이미 지웠으면 성공)</li>
 *   <li>다 지우면 SUCCEEDED: 서류 항목의 저장 위치를 지우고 파기 시각을 적는다. 종류·해시·회차만 남는다</li>
 *   <li>하나라도 실패하면 FAILED, 1분부터 두 배씩 최대 1시간 뒤 다시 한다(끝날 때까지)</li>
 * </ol>
 * 로그에는 서류 내용·저장 위치를 남기지 않는다.
 */
@Component
public class AffiliationDocumentDisposalJob {

	private static final Logger log = LoggerFactory.getLogger(AffiliationDocumentDisposalJob.class);
	private static final int BATCH_SIZE = 20;
	private static final Duration LEASE = Duration.ofMinutes(5);
	private static final Duration FIRST_RETRY = Duration.ofMinutes(1);
	private static final Duration MAX_RETRY = Duration.ofHours(1);
	// 076 deletion_reason
	static final String DELETION_REASON = "AFFILIATION_CLOSED";
	private static final String STORAGE_REF = "storage_ref";

	private final AffiliationDocumentRepository disposals;
	private final DocumentRepository files;
	private final DocumentUploadCleanupJob fileCleanup;
	private final JsonMapper jsonMapper;
	private final Clock clock;

	AffiliationDocumentDisposalJob(AffiliationDocumentRepository disposals, DocumentRepository files,
		DocumentUploadCleanupJob fileCleanup, JsonMapper jsonMapper, Clock clock) {
		this.disposals = disposals;
		this.files = files;
		this.fileCleanup = fileCleanup;
		this.jsonMapper = jsonMapper;
		this.clock = clock;
	}

	@Scheduled(fixedDelayString = "${sai42.affiliation.disposal-interval:1m}")
	void run() {
		Result result = disposeDue();
		if (result.succeeded() > 0 || result.failed() > 0) {
			log.info("소속 확인 서류 파기 succeeded={} failed={}", result.succeeded(), result.failed());
		}
	}

	/**
	 * 파기할 요청을 한 번에 최대 {@value #BATCH_SIZE}건 처리한다.
	 */
	Result disposeDue() {
		UUID token = UUID.randomUUID();
		Instant now = now();
		return dispose(disposals.claimDue(token, now, now.plus(LEASE), BATCH_SIZE), token);
	}

	/**
	 * 이 요청의 서류를 바로 파기한다(철회 커밋 직후). 다른 실행이 잡고 있거나 대상이 아니면 아무것도 하지 않는다.
	 */
	public void disposeNow(UUID requestId) {
		UUID token = UUID.randomUUID();
		Instant now = now();
		dispose(disposals.claimOne(requestId, token, now, now.plus(LEASE)), token);
	}

	/**
	 * 운영자 수동 재시도 1단계: 파기 대기·실패인 요청을 선점한다(자동 작업과 같은 선점이라 겹치지 않는다). 호출한 쪽 트랜잭션에서
	 * 부르고, 감사 기록과 함께 커밋한 뒤 {@link #disposeClaimed}로 지운다. 커밋 뒤 지우기 전에 멈추면 잠금이 끝난 뒤 자동 작업이 잇는다.
	 *
	 * @return 선점했으면 그 시도. 자동 작업이 먼저 잡았거나 파기할 것이 없으면 empty
	 */
	public Optional<RetryClaim> claimForRetry(UUID requestId) {
		UUID token = UUID.randomUUID();
		Instant now = now();
		return disposals.claimForRetry(requestId, token, now, now.plus(LEASE)).stream().findFirst()
			.map(target -> new RetryClaim(token, target));
	}

	/**
	 * 운영자 수동 재시도 2단계: 선점한 요청의 서류를 지운다(트랜잭션 밖).
	 *
	 * @return 이 시도가 자기 선점 토큰으로 기록한 파기 상태(다시 읽지 않아 뒤따른 시도의 상태가 섞이지 않는다).
	 *         결과를 기록하기 전에 잠금을 잃었으면(다른 실행이 이어받음) empty
	 */
	public Optional<AffiliationDisposal> disposeClaimed(RetryClaim claim) {
		return disposeOne(claim.target, claim.attemptId).recorded().map(this::disposal);
	}

	/**
	 * 수동 재시도로 선점한 시도. attemptId는 선점 잠금 토큰이며 시작·결과 감사 기록을 잇는다.
	 */
	public static final class RetryClaim {

		private final UUID attemptId;
		private final DisposalTarget target;

		private RetryClaim(UUID attemptId, DisposalTarget target) {
			this.attemptId = attemptId;
			this.target = target;
		}

		public UUID attemptId() {
			return attemptId;
		}
	}

	/**
	 * 요청의 지금 파기 상태(DB에서 바로 읽음). 없는 요청이면 empty.
	 */
	public Optional<State> state(UUID requestId) {
		return disposals.state(requestId)
			.map(row -> new State(row.companyId(), Status.valueOf(row.status()), disposal(row)));
	}

	private AffiliationDisposal disposal(StateRow row) {
		return AffiliationDisposal.of(DisposalStatus.valueOf(row.disposalStatus()), row.attemptCount(),
			row.nextRetryAt(), jsonMapper.readTree(row.documentsJson()));
	}

	/**
	 * @param requestStatus 소속 확인 요청 상태(진행 중이면 파기 대상이 아님)
	 */
	public record State(UUID companyId, Status requestStatus, AffiliationDisposal disposal) {
	}

	/**
	 * 지금 트랜잭션이 커밋된 뒤 이 요청의 서류를 바로 파기한다(철회·만료·승인). 실패해도 종료는 끝났고 파기 작업이 다시 한다.
	 */
	public void disposeAfterCommit(UUID requestId) {
		TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
			@Override
			public void afterCommit() {
				try {
					disposeNow(requestId);
				} catch (RuntimeException e) {
					log.warn("종료한 소속 확인 서류를 바로 파기하지 못했습니다(파기 작업이 다시 시도): requestId={} cause={}",
						requestId, e.getClass().getSimpleName());
				}
			}
		});
	}

	private Result dispose(List<DisposalTarget> targets, UUID token) {
		int succeeded = 0;
		int failed = 0;
		for (DisposalTarget target : targets) {
			if (disposeOne(target, token).deleted()) {
				succeeded++;
			} else {
				failed++;
			}
		}
		return new Result(succeeded, failed);
	}

	// 예상 못 한 오류(서류 목록 형식 등)도 실패로 남겨 PROCESSING에 멈추지 않게 한다.
	// 실패하면 아직 못 지운 서류 항목에 실패 사유 코드·시각을 적는다(운영자 상세 disposal, 원문·예외 메시지는 남기지 않음)
	private Outcome disposeOne(DisposalTarget target, UUID token) {
		ArrayNode items = null;
		List<ObjectNode> failed;
		String error;
		try {
			items = (ArrayNode)jsonMapper.readTree(target.documentsJson());
			failed = deleteFiles(items);
			if (failed.isEmpty()) {
				return new Outcome(true, markSucceeded(target, token, items));
			}
			error = AffiliationDisposal.STORAGE_DELETE_FAILED;
		} catch (RuntimeException e) {
			log.warn("소속 확인 서류 파기 중 오류: requestId={} cause={}", target.requestId(),
				e.getClass().getSimpleName());
			failed = items == null ? List.of() : remaining(items);
			error = AffiliationDisposal.UNEXPECTED_ERROR;
		}
		Instant now = now();
		Instant nextRetryAt = now.plus(retryDelay(target.attemptCount()));
		log.warn("소속 확인 서류를 파기하지 못했습니다(다시 시도): requestId={} attempt={} nextRetryAt={} error={}",
			target.requestId(), target.attemptCount() + 1, nextRetryAt, error);
		for (ObjectNode document : failed) {
			document.put(AffiliationDisposal.ERROR, error).put(AffiliationDisposal.FAILED_AT, now.toString());
		}
		return new Outcome(false, disposals.markFailed(target.requestId(), token, nextRetryAt,
			items == null ? null : jsonMapper.writeValueAsString(items)));
	}

	/**
	 * @return 지우지 못한 서류 항목. 모두 지웠으면 빈 목록
	 */
	private List<ObjectNode> deleteFiles(ArrayNode items) {
		List<ObjectNode> failed = new ArrayList<>();
		for (ObjectNode document : remaining(items)) {
			// 이미 지운 파일(빈 값)은 지울 것이 없다. 실패하면 076은 DELETE_FAILED로 남아 정리 작업도 다시 지운다
			boolean deleted = files.markForDisposal(UUID.fromString(document.path(STORAGE_REF).asString()),
				DELETION_REASON).map(fileCleanup::deleteStored).orElse(true);
			if (!deleted) {
				failed.add(document);
			}
		}
		return failed;
	}

	// 저장 위치가 남은(아직 지우지 않은) 서류 항목
	private static List<ObjectNode> remaining(ArrayNode items) {
		List<ObjectNode> documents = new ArrayList<>();
		for (JsonNode item : items) {
			if (item.hasNonNull(STORAGE_REF)) {
				documents.add((ObjectNode)item);
			}
		}
		return documents;
	}

	// 서류 항목의 저장 위치·실패 기록을 지우고 파기 시각을 적는다. 종류·해시·회차만 남는다
	private Optional<StateRow> markSucceeded(DisposalTarget target, UUID token, ArrayNode items) {
		String disposedAt = now().toString();
		for (ObjectNode document : remaining(items)) {
			document.remove(STORAGE_REF);
			document.put("disposal_status", DisposalStatus.SUCCEEDED.name()).put("disposed_at", disposedAt);
		}
		for (JsonNode item : items) {
			((ObjectNode)item).remove(List.of(AffiliationDisposal.ERROR, AffiliationDisposal.FAILED_AT));
		}
		return disposals.markSucceeded(target.requestId(), token, jsonMapper.writeValueAsString(items));
	}

	// 1분, 2분, 4분 … 최대 1시간
	private static Duration retryDelay(int attemptCount) {
		Duration delay = FIRST_RETRY.multipliedBy(1L << Math.min(attemptCount, 10));
		return delay.compareTo(MAX_RETRY) > 0 ? MAX_RETRY : delay;
	}

	private Instant now() {
		return clock.instant().truncatedTo(ChronoUnit.MICROS);
	}

	record Result(int succeeded, int failed) {
	}

	/**
	 * @param deleted  서류를 모두 지웠는지
	 * @param recorded 이 선점 토큰으로 기록한 결과 행. 잠금을 잃어 기록하지 못했으면 empty
	 */
	private record Outcome(boolean deleted, Optional<StateRow> recorded) {
	}
}
