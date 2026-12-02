package a509.sai42.company.document.processing;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.company.document.processing.DocumentIndexRefreshRepository.RefreshTarget;
import a509.sai42.company.document.processing.DocumentProcessingRepository.IndexDeletion;
import a509.sai42.company.document.processing.DocumentProcessingRepository.IndexTarget;
import a509.sai42.integration.ai.index.DocumentIndexApiClient;
import a509.sai42.integration.ai.index.DocumentIndexApiClient.IndexRequest;
import a509.sai42.integration.ai.index.DocumentIndexApiClient.IndexResult;
import a509.sai42.integration.ai.index.DocumentIndexApiException;
import a509.sai42.integration.ai.parse.DocumentParseApiClient;
import a509.sai42.integration.ai.parse.DocumentParseApiException;
import a509.sai42.integration.ai.parse.DocumentProcessContract.Status;
import a509.sai42.integration.ai.parse.DocumentProcessProgress;
import a509.sai42.integration.ai.parse.DocumentProcessProgress.Decision;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.Correlation;
import a509.sai42.integration.storage.FileStorage;

/**
 * 파싱 결과를 저장한 기업 문서를 AI 검색 색인에 등록하고, 색인이 참조하는 파싱 결과가 만료되기 전에 다시 등록하는 단계
 * (API 9.7, ERD 075 index_*). 처리 작업과 같은 주기에 돌고 설정(indexEnabled)이 켜졌을 때만 일한다.
 * <ul>
 *   <li>등록: 파싱 결과를 저장하면 그 작업이 색인 대상이 되고 문서는 등록 대기(QUEUED)가 된다. 점유(PROCESSING) → 등록 → 완료(READY,
 *       색인 버전·만료 시각 저장). 실패하면 FAILED와 오류 코드를 남기고 indexRetryBackoff 뒤 다시 한다</li>
 *   <li>등록이 만료(410 RESULT_EXPIRED)나 옛 작업(409 AI_INDEX_STALE_ATTEMPT)으로 거절되면 같은 작업으로 다시 등록하지 않고 색인 전용
 *       재파싱으로 넘긴다</li>
 *   <li>색인 전용 재파싱(REFRESHING): 만료 시각보다 indexRefreshBefore 먼저, 077 시도를 만들지 않고 같은 파일을 다시 파싱해 새 작업으로
 *       다시 등록한다. 문서 처리 상태·확인 결과·GMS는 건드리지 않는다. 연속 {@value #MAX_REFRESH_FAILURES}번 실패하면 멈춘다
 *       (다시 처리로 새 파싱 결과가 생기면 다시 시작)</li>
 * </ul>
 * 지운 문서(DELETE_PENDING)는 같은 주기에 먼저 AI 색인에서 뺀다(성공·404면 DELETED, 그 밖은 재시도). 색인은 값 후보 추출·
 * 문서 처리 상태와 따로 움직인다(색인 실패가 처리 결과를 바꾸지 않는다).
 */
@Component
class DocumentIndexStep {

	/** 연속 재파싱 실패 상한(등록 거절로 시작한 재파싱 포함). 넘으면 다시 처리 전까지 멈춘다 */
	static final int MAX_REFRESH_FAILURES = 3;

	private static final String PARSE_RESULT_MISSING = "PARSE_RESULT_MISSING";
	private static final String INDEX_REQUEST_FAILED = "INDEX_REQUEST_FAILED";
	// 등록 거절 중 같은 작업으로 다시 하면 안 되고 새 파싱 결과가 필요한 것
	private static final Set<String> NEEDS_NEW_PARSE = Set.of(DocumentProcessProgress.RESULT_EXPIRED, "AI_INDEX_STALE_ATTEMPT");
	private static final String REFRESH_SUBMIT_FAILED = "INDEX_REFRESH_SUBMIT_FAILED";
	private static final String REFRESH_TIMEOUT = "INDEX_REFRESH_TIMEOUT";
	private static final String AI_RESPONSE_REJECTED = "AI_RESPONSE_REJECTED";

	private static final Logger log = LoggerFactory.getLogger(DocumentIndexStep.class);

	private final ObjectProvider<DocumentIndexApiClient> clients;
	private final ObjectProvider<DocumentParseApiClient> parseClients;
	private final DocumentProcessingRepository runs;
	private final DocumentIndexRefreshRepository refreshes;
	private final FileStorage fileStorage;
	private final TransactionTemplate transactions;
	private final ProcessingWrites writes;
	private final DocumentProcessingProperties properties;

	DocumentIndexStep(ObjectProvider<DocumentIndexApiClient> clients, ObjectProvider<DocumentParseApiClient> parseClients,
		DocumentProcessingRepository runs, DocumentIndexRefreshRepository refreshes, FileStorage fileStorage,
		TransactionTemplate transactions, ProcessingWrites writes, DocumentProcessingProperties properties) {
		this.clients = clients;
		this.parseClients = parseClients;
		this.runs = runs;
		this.refreshes = refreshes;
		this.fileStorage = fileStorage;
		this.transactions = transactions;
		this.writes = writes;
		this.properties = properties;
	}

	/**
	 * 지울 문서를 먼저 색인에서 빼고, 등록할 문서와 재파싱할 문서를 점유해 하나씩 처리한다. 꺼져 있거나 색인 클라이언트가 없으면
	 * 아무것도 하지 않는다. 파싱 클라이언트가 없으면 재파싱은 건너뛴다(점유하지 않음).
	 *
	 * @return 다룬 문서 수
	 */
	int runOnce() {
		DocumentIndexApiClient client = clients.getIfAvailable();
		if (!properties.indexEnabled() || client == null) {
			return 0;
		}
		DocumentParseApiClient parseClient = parseClients.getIfAvailable();
		Instant now = writes.now();
		Instant leaseUntil = now.plus(properties.lease());
		Claimed claimed = transactions.execute(status -> new Claimed(
			runs.claimIndexDeletes(now, leaseUntil, properties.batchSize()),
			runs.claimIndexDue(now, leaseUntil, properties.batchSize()),
			parseClient == null ? List.of() : claimRefreshes(now, leaseUntil)));
		claimed.deletions().forEach(target -> remove(client, target));
		claimed.registrations().forEach(target -> register(client, target));
		claimed.refreshes().forEach(target -> refresh(parseClient, target));
		return claimed.deletions().size() + claimed.registrations().size() + claimed.refreshes().size();
	}

	private record Claimed(List<IndexDeletion> deletions, List<IndexTarget> registrations, List<RefreshTarget> refreshes) {
	}

	// 확인할 때가 된 재파싱과, 만료가 다가와 새로 시작할 재파싱
	private List<RefreshTarget> claimRefreshes(Instant now, Instant leaseUntil) {
		List<RefreshTarget> due = new ArrayList<>(refreshes.claimToCheck(now, leaseUntil, properties.batchSize()));
		due.addAll(refreshes.claimToStart(now, now.plus(properties.indexRefreshBefore()), leaseUntil, MAX_REFRESH_FAILURES,
			properties.batchSize()));
		return due;
	}

	private void remove(DocumentIndexApiClient client, IndexDeletion target) {
		String errorCode = deleteFromIndex(client, target);
		if (errorCode == null) {
			writes.write(() -> runs.completeIndexDelete(target));
			return;
		}
		Instant retryAt = writes.now().plus(properties.indexRetryBackoff());
		log.info("기업 문서 색인 제거 실패 documentId={} code={} retryAt={}", target.documentId(), errorCode, retryAt);
		writes.write(() -> runs.failIndexDelete(target, errorCode, retryAt));
	}

	// AI에서 지운다. AI가 404(이미 없음)를 주면 지울 것이 없으니 성공이다
	// @return 성공이면 null, 실패면 오류 코드
	private static String deleteFromIndex(DocumentIndexApiClient client, IndexDeletion target) {
		try {
			client.delete(target.documentId().toString());
			return null;
		} catch (DocumentIndexApiException e) {
			return e.notFound() ? null : e.code();
		} catch (RuntimeException e) {
			log.warn("기업 문서 색인 제거 실패 documentId={} cause={}", target.documentId(), e.getClass().getSimpleName());
			return INDEX_REQUEST_FAILED;
		}
	}

	private void register(DocumentIndexApiClient client, IndexTarget target) {
		if (target.aiJobId() == null) {
			fail(target, PARSE_RESULT_MISSING);
			return;
		}
		try {
			IndexResult result = client.register(target.documentId().toString(), IndexRequest.company(
				target.aiJobId(), target.contentVersion(), target.companyId().toString()));
			writes.write(() -> runs.completeIndex(target, result.indexVersion(), result.expiresAt()));
		} catch (DocumentIndexApiException e) {
			if (NEEDS_NEW_PARSE.contains(e.code())) {
				startRefresh(target, e.code());
			} else {
				fail(target, e.code());
			}
		} catch (RuntimeException e) {
			log.warn("기업 문서 색인 등록 실패 documentId={} cause={}", target.documentId(), e.getClass().getSimpleName());
			fail(target, INDEX_REQUEST_FAILED);
		}
	}

	// 같은 작업으로 다시 등록하지 않고 재파싱으로 넘긴다. 실패 상한이면 멈춘다(다음 시도 없음)
	private void startRefresh(IndexTarget target, String errorCode) {
		Instant now = writes.now();
		if (writes.write(() -> refreshes.startFromRegistration(target, errorCode, now, MAX_REFRESH_FAILURES))) {
			log.info("기업 문서 색인 등록이 새 파싱을 요구해 색인 전용 재파싱으로 넘김 documentId={} code={}", target.documentId(),
				errorCode);
			return;
		}
		log.warn("기업 문서 색인 재파싱으로 넘기지 못해 멈춤(실패 상한이면 다시 처리 전까지, 점유를 잃었으면 기록 안 됨) "
			+ "documentId={} code={}", target.documentId(), errorCode);
		writes.write(() -> runs.failIndex(target, errorCode, null));
	}

	private void fail(IndexTarget target, String errorCode) {
		Instant retryAt = writes.now().plus(properties.indexRetryBackoff());
		log.info("기업 문서 색인 등록 실패 documentId={} code={} retryAt={}", target.documentId(), errorCode, retryAt);
		writes.write(() -> runs.failIndex(target, errorCode, retryAt));
	}

	private void refresh(DocumentParseApiClient client, RefreshTarget target) {
		if (target.aiJobId() == null) {
			submitRefresh(client, target);
		} else {
			checkRefresh(client, target);
		}
	}

	// 같은 파일을 새 serviceJobId·새 번호로 다시 파싱하게 한다(077 시도 없음)
	private void submitRefresh(DocumentParseApiClient client, RefreshTarget target) {
		try {
			String aiJobId = client.submit(CompanyParseRequests.company(fileStorage, properties.signedUrlTtl(), writes.now(),
				target.serviceJobId().toString(), target.attemptNo(), target.documentId().toString(), target.contentVersion(),
				target.companyId().toString(), target.storageUri(), target.fileFormat(), target.originalName(),
				target.byteSize(), target.fileHash())).aiJobId();
			Instant now = writes.now();
			writes.write(() -> refreshes.recordSubmitted(target, aiJobId, now.plus(properties.pollInterval())));
		} catch (DocumentParseApiException | DocumentProcessVerifier.Violation e) {
			// 같은 (serviceJobId, attemptNo)로 다시 보내면 AI가 같은 작업으로 받으니 일시 오류는 다시 보낸다
			onAiError(target, e);
		} catch (RuntimeException e) {
			log.warn("기업 문서 색인 재파싱 접수 실패 documentId={} cause={}", target.documentId(), e.getClass().getSimpleName());
			failRefresh(target, REFRESH_SUBMIT_FAILED);
		}
	}

	// 결과 본문은 받지 않는다(AI 색인이 AI 쪽 결과를 쓴다). 끝났는지만 보고 색인 대상을 바꾼다
	private void checkRefresh(DocumentParseApiClient client, RefreshTarget target) {
		if (properties.timedOut(target.startedAt(), writes.now())) {
			failRefresh(target, REFRESH_TIMEOUT);
			return;
		}
		Correlation expected = CompanyParseRequests.correlation(target.serviceJobId().toString(), target.attemptNo(),
			target.documentId().toString(), target.contentVersion(), target.fileHash());
		try {
			Status status = client.status(expected, target.aiJobId());
			Decision decision = DocumentProcessProgress.decide(status);
			switch (decision.action()) {
				case POLL -> later(target);
				case FETCH_RESULT -> writes.write(() -> refreshes.complete(target, writes.now()));
				case RESULT_EXPIRED, FINISH_FAILED, FINISH_CANCELLED -> failRefresh(target,
					decision.errorCode() == null ? decision.terminal() : decision.errorCode());
			}
		} catch (DocumentParseApiException | DocumentProcessVerifier.Violation e) {
			onAiError(target, e);
		}
	}

	// 일시 오류(연결·서버·AI가 다시 해도 된다고 한 것)는 실패로 세지 않고 다시, 그 밖의 거절·응답 불일치는 실패 1회
	private void onAiError(RefreshTarget target, RuntimeException e) {
		if (e instanceof DocumentParseApiException api) {
			if (CompanyParseRequests.retryable(api)) {
				later(target);
			} else {
				failRefresh(target, api.code());
			}
		} else {
			failRefresh(target, AI_RESPONSE_REJECTED);
		}
	}

	private void later(RefreshTarget target) {
		writes.write(() -> refreshes.reschedule(target, writes.now().plus(properties.pollInterval())));
	}

	private void failRefresh(RefreshTarget target, String errorCode) {
		Instant now = writes.now();
		log.info("기업 문서 색인 재파싱 실패 documentId={} code={}", target.documentId(), errorCode);
		writes.write(() -> refreshes.fail(target, errorCode, now, now.plus(properties.indexRetryBackoff()),
			MAX_REFRESH_FAILURES));
	}
}
