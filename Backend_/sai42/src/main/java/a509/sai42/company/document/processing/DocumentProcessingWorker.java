package a509.sai42.company.document.processing;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.company.document.processing.DocumentProcessingRepository.ClaimedRun;
import a509.sai42.company.document.processing.DocumentProcessingRepository.Stage;
import a509.sai42.integration.ai.parse.DocumentParseApiClient;
import a509.sai42.integration.ai.parse.DocumentParseApiException;
import a509.sai42.integration.ai.parse.DocumentProcessContract.Request;
import a509.sai42.integration.ai.parse.DocumentProcessContract.Status;
import a509.sai42.integration.ai.parse.DocumentProcessProgress;
import a509.sai42.integration.ai.parse.DocumentProcessProgress.Decision;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.Correlation;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.VerifiedResult;
import a509.sai42.integration.storage.FileStorage;
import tools.jackson.databind.json.JsonMapper;

/**
 * 업로드된 기업 문서를 AI로 처리하는 백그라운드 작업(API 9.1·9.2, ERD 077). 파싱 결과를 저장하고, 실적·인증 값 후보 추출은
 * {@link DocumentExtractionStep}이, 검색 색인 등록은 {@link DocumentIndexStep}이 같은 주기에 이어서 한다(결과를 저장할 때 색인 대기로 표시).
 * <ol>
 *   <li>시작: 업로드됐고 처리 기록이 없는 문서에 첫 시도(QUEUED)를 만들고 문서를 PROCESSING으로 둔다.
 *       AI가 꺼져 있을 때 올라온 문서도 AI가 켜지면 여기서 이어서 처리된다</li>
 *   <li>접수: 서명 URL로 AI에 맡기고 AI 작업 ID를 남긴다</li>
 *   <li>확인: 주기(기본 2초)마다 상태를 보고, 끝나면 결과를 검증해 저장한다(최신 시도·내용 버전·파일 해시가 그대로일 때만)</li>
 *   <li>실패: 다시 할 만하면(서명 URL 만료·다운로드 실패·연결 실패·AI 5xx·retryable) 새 시도로 최대 maxAttempts번,
 *       아니면 문서를 PROCESSING_FAILED로 둔다</li>
 * </ol>
 * AI 주소가 설정되지 않아 클라이언트가 없으면 아무것도 하지 않는다. AI 호출은 트랜잭션 밖에서 한다.
 */
@Component
@EnableConfigurationProperties(DocumentProcessingProperties.class)
class DocumentProcessingWorker {

	private static final String STALE_PROCESSING_ATTEMPT = "STALE_PROCESSING_ATTEMPT";
	private static final String AI_RESPONSE_REJECTED = "AI_RESPONSE_REJECTED";
	private static final String SUBMIT_FAILED = "SUBMIT_FAILED";
	private static final String PROCESSING_TIMEOUT = "PROCESSING_TIMEOUT";

	private static final Logger log = LoggerFactory.getLogger(DocumentProcessingWorker.class);

	private final ObjectProvider<DocumentParseApiClient> clients;
	private final DocumentProcessingRepository runs;
	private final FileStorage fileStorage;
	private final JsonMapper jsonMapper;
	private final TransactionTemplate transactions;
	private final ProcessingWrites writes;
	private final DocumentProcessingProperties properties;
	private final DocumentExtractionStep extraction;
	private final DocumentIndexStep indexing;

	DocumentProcessingWorker(ObjectProvider<DocumentParseApiClient> clients, DocumentProcessingRepository runs,
		FileStorage fileStorage, JsonMapper jsonMapper, TransactionTemplate transactions, ProcessingWrites writes,
		DocumentProcessingProperties properties, DocumentExtractionStep extraction, DocumentIndexStep indexing) {
		this.clients = clients;
		this.runs = runs;
		this.fileStorage = fileStorage;
		this.jsonMapper = jsonMapper;
		this.transactions = transactions;
		this.writes = writes;
		this.properties = properties;
		this.extraction = extraction;
		this.indexing = indexing;
	}

	@Scheduled(fixedDelayString = "${sai42.document.processing.interval:2s}")
	void run() {
		try {
			runOnce();
		} catch (RuntimeException e) {
			log.warn("기업 문서 처리 작업 실패(다음 주기에 다시 시도) cause={}", e.getClass().getSimpleName());
		}
	}

	/**
	 * 한 번 돌린다(시작 → 점유한 시도마다 접수 또는 확인). 테스트도 이 메서드로 부른다.
	 *
	 * @return 다룬 시도 수
	 */
	int runOnce() {
		DocumentParseApiClient client = clients.getIfAvailable();
		if (client == null) {
			return 0;
		}
		Instant now = writes.now();
		boolean extract = extraction.available();
		Claimed claimed = transactions.execute(status -> {
			runs.startUploaded(now, properties.batchSize());
			Instant leaseUntil = now.plus(properties.lease());
			return new Claimed(runs.claimDue(Stage.PARSE, now, leaseUntil, properties.batchSize()),
				extract ? runs.claimDue(Stage.EXTRACT, now, leaseUntil, properties.batchSize()) : List.of());
		});
		for (ClaimedRun run : claimed.parse()) {
			if (run.aiJobId() == null) {
				submit(client, run);
			} else {
				poll(client, run);
			}
		}
		claimed.extract().forEach(extraction::process);
		return claimed.parse().size() + claimed.extract().size() + indexing.runOnce();
	}

	private record Claimed(List<ClaimedRun> parse, List<ClaimedRun> extract) {
	}

	private void submit(DocumentParseApiClient client, ClaimedRun run) {
		try {
			// AI attemptNo는 접수 직전에 문서별 번호 칸에서 받는다(색인 전용 재파싱과 겹치지 않게). 이미 받았으면(접수 중 종료 뒤
			// 다시 잡음) 같은 번호로 다시 보낸다: AI는 같은 (serviceJobId, attemptNo) 재전송을 같은 작업으로 받는다
			Integer aiAttemptNo = run.aiAttemptNo() != null ? run.aiAttemptNo() : issueAiAttempt(run);
			if (aiAttemptNo == null) {
				log.info("기업 문서 AI 번호를 받지 못해 접수하지 않음(점유를 잃음) runId={}", run.runId());
				return;
			}
			Request request = CompanyParseRequests.company(fileStorage, properties.signedUrlTtl(), writes.now(),
				run.runId().toString(), aiAttemptNo, run.documentId().toString(), run.contentVersion(),
				run.companyId().toString(), run.storageUri(), run.fileFormat(), run.originalName(), run.byteSize(),
				run.fileHash());
			String aiJobId = client.submit(request).aiJobId();
			Instant now = writes.now();
			writes.write(() -> runs.recordSubmitted(run, aiJobId, now, now.plus(properties.pollInterval())));
		} catch (DocumentParseApiException e) {
			fail(run, e.code(), CompanyParseRequests.retryable(e));
		} catch (DocumentProcessVerifier.Violation e) {
			fail(run, AI_RESPONSE_REJECTED, false);
		} catch (RuntimeException e) {
			// 서명 URL 발급 등 BE 쪽 일시 문제
			log.warn("기업 문서 AI 접수 실패 runId={} cause={}", run.runId(), e.getClass().getSimpleName());
			fail(run, SUBMIT_FAILED, true);
		}
	}

	// 번호를 발급하고 시도에 남긴다. 점유를 잃었으면 발급도 취소한다
	private Integer issueAiAttempt(ClaimedRun run) {
		return transactions.execute(status -> {
			Integer issued = runs.issueAiAttempt(run);
			if (issued == null) {
				status.setRollbackOnly();
			}
			return issued;
		});
	}

	private void poll(DocumentParseApiClient client, ClaimedRun run) {
		Correlation expected = CompanyParseRequests.correlation(run.runId().toString(), run.sentAttemptNo(),
			run.documentId().toString(), run.contentVersion(), run.fileHash());
		try {
			Status status = client.status(expected, run.aiJobId());
			Decision decision = DocumentProcessProgress.decide(status);
			switch (decision.action()) {
				case POLL -> waitOrTimeOut(run);
				case FETCH_RESULT -> store(run, DocumentProcessVerifier.verifyResult(expected, status,
					client.resultBytes(run.aiJobId()), jsonMapper));
				case RESULT_EXPIRED -> fail(run, decision.errorCode(), true);
				case FINISH_FAILED -> fail(run, orDefault(decision.errorCode(), "AI_DOCUMENT_PARSE_FAILED"),
					Boolean.TRUE.equals(decision.retryableHint()));
				case FINISH_CANCELLED -> fail(run, orDefault(decision.errorCode(), "AI_JOB_CANCELLED"), true);
			}
		} catch (DocumentParseApiException e) {
			if (CompanyParseRequests.retryable(e)) {
				// 같은 AI 작업을 잠시 뒤 다시 확인한다
				waitOrTimeOut(run);
			} else {
				fail(run, e.code(), false);
			}
		} catch (DocumentProcessVerifier.Violation e) {
			fail(run, AI_RESPONSE_REJECTED, false);
		}
	}

	private void store(ClaimedRun run, VerifiedResult result) {
		Instant now = writes.now();
		boolean stored = Boolean.TRUE.equals(transactions.execute(status -> {
			if (!runs.storeParseResult(run, result.parseResultId(), result.resultContentSha256(),
				result.documentStatus().name(), new String(result.rawBody(), StandardCharsets.UTF_8), now)) {
				return false;
			}
			runs.queueIndex(run.documentId(), run.aiJobId(), run.sentAttemptNo(), now);
			return true;
		}));
		if (!stored) {
			// 그사이 새 시도가 생겼거나 문서가 바뀌었다(또는 점유를 잃었다): 결과를 버리고 이 시도만 닫는다
			writes.write(() -> runs.close(run, "CANCELLED", STALE_PROCESSING_ATTEMPT, null, writes.now()));
		}
	}

	// 오래 끝나지 않는 작업은 실패로 보고 새 시도로 넘긴다
	private void waitOrTimeOut(ClaimedRun run) {
		Instant now = writes.now();
		if (properties.timedOut(run.startedAt(), now)) {
			fail(run, PROCESSING_TIMEOUT, true);
		} else {
			writes.write(() -> runs.reschedule(run, now.plus(properties.pollInterval())));
		}
	}

	private void fail(ClaimedRun run, String errorCode, boolean retryable) {
		Instant now = writes.now();
		boolean again = retryable && run.attemptNo() < properties.maxAttempts();
		Instant retryAt = again ? properties.retryAt(now, run.attemptNo()) : null;
		log.info("기업 문서 처리 시도 실패 runId={} attempt={} code={} retry={}", run.runId(), run.attemptNo(), errorCode,
			again);
		writes.write(() -> {
			if (!runs.close(run, "FAILED", errorCode, null, now)) {
				return false;
			}
			if (retryAt != null) {
				runs.retry(run, retryAt);
			} else {
				runs.markDocument(run.documentId(), "PROCESSING_FAILED");
			}
			return true;
		});
	}


	private static String orDefault(String code, String fallback) {
		return code == null ? fallback : code;
	}


}
