package a509.sai42.company.document.processing;

import java.time.Instant;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.company.api.CompanyDocumentIndexRecoveryRequested;
import a509.sai42.company.document.processing.DocumentIndexRefreshRepository.Candidate;
import a509.sai42.integration.ai.parse.DocumentProcessProgress;

/**
 * 대화 검색(API 9.5)이 색인 만료(410 RESULT_EXPIRED)나 색인 없음(409 AI_INDEX_NOT_READY)을 받았을 때 보내는 복구 요청을 받는다
 * (만료 전 재등록의 보조 신호).
 * <ul>
 *   <li>검색 요청과 같은 스레드에서 트랜잭션 밖으로 발행되므로 일반 이벤트 리스너로 받고, 별도의 짧은 트랜잭션에서 다음 시각만 당긴다.
 *       실제 재파싱·등록은 처리 작업(DocumentIndexStep)이 한다(검색 응답이 리스너 시간만큼 기다리므로)</li>
 *   <li>후보는 실패한 문서가 아니라 검색 허용 문서 전체다. 후보마다 같은 색인인지 다시 보고, 410은 만료됐거나 갱신 여유 안인 등록 완료
 *       문서만, 409는 아직 등록 전인 문서만 당긴다</li>
 *   <li>실패는 로그만 남긴다(검색은 원래 오류를 그대로 낸다). 색인이 꺼져 있으면 아무것도 하지 않는다</li>
 * </ul>
 */
@Component
class DocumentIndexRecoveryListener {

	private static final String AI_INDEX_NOT_READY = "AI_INDEX_NOT_READY";

	private static final Logger log = LoggerFactory.getLogger(DocumentIndexRecoveryListener.class);

	private final DocumentIndexRefreshRepository refreshes;
	private final TransactionTemplate transactions;
	private final ProcessingWrites writes;
	private final DocumentProcessingProperties properties;

	DocumentIndexRecoveryListener(DocumentIndexRefreshRepository refreshes, TransactionTemplate transactions,
		ProcessingWrites writes, DocumentProcessingProperties properties) {
		this.refreshes = refreshes;
		this.transactions = transactions;
		this.writes = writes;
		this.properties = properties;
	}

	@EventListener
	void onRecoveryRequested(CompanyDocumentIndexRecoveryRequested event) {
		if (!properties.indexEnabled() || event.candidates().isEmpty()) {
			return;
		}
		List<Candidate> candidates = event.candidates().stream()
			.map(target -> new Candidate(target.documentId(), target.contentVersion(), target.observedIndexVersion()))
			.toList();
		try {
			Instant now = writes.now();
			Integer pulled = transactions.execute(status -> switch (event.errorCode()) {
				case DocumentProcessProgress.RESULT_EXPIRED -> refreshes.pullForwardRefresh(event.companyId(), candidates, now,
					now.plus(properties.indexRefreshBefore()), DocumentIndexStep.MAX_REFRESH_FAILURES);
				case AI_INDEX_NOT_READY -> refreshes.pullForwardRegistration(event.companyId(), candidates, now);
				case null, default -> 0;
			});
			log.info("기업 문서 색인 복구 요청 처리 companyId={} code={} candidates={} pulled={}", event.companyId(),
				event.errorCode(), candidates.size(), pulled);
		} catch (RuntimeException e) {
			// 복구는 보조 신호다: 검색 쪽 원래 오류를 바꾸지 않게 던지지 않는다
			log.warn("기업 문서 색인 복구 요청 처리 실패 companyId={} code={} cause={}", event.companyId(), event.errorCode(),
				e.getClass().getSimpleName());
		}
	}
}
