package a509.sai42.company.document.processing;

import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.company.document.DocumentPreviewRepository;
import a509.sai42.company.document.DocumentErrorCode;
import a509.sai42.company.document.processing.DocumentProcessingRepository.ReprocessTarget;

/**
	* 문서 다시 처리. 최신 시도가 실패로 끝난 문서(처리 실패·자동 추출 미지원·읽을 수 없음)에 새 시도를 만든다. 처리 작업이 2초 안에
	* 이어서 처리한다. 지원 범위가 늘거나 OCR이 켜진 뒤에도 이 경로로 다시 돌린다(미지원은 AI 추출을 부르지 않아 비용이 없다).
	* 원본 보기용 PDF 변환이 실패로 끝났으면(157) 변환도 다시 대기에 넣는다. 실패한 쪽만 다시 한다.
	* <ul>
	*   <li>기업 연결 회원이면 누구나(다른 기업 정보와 같음)</li>
	*   <li>없는 문서·다른 기업·삭제된 문서는 404 RESOURCE_NOT_FOUND</li>
	*   <li>AI 처리와 PDF 변환 모두 실패가 아니면(처리 중·성공·변환 대상 아님) 409 STATE_CONFLICT</li>
	* </ul>
	*/
@Service
public class DocumentReprocessService {

	private final MembershipQueryService memberships;
	private final DocumentProcessingRepository runs;
	private final ProcessingWrites writes;
	private final DocumentPreviewRepository previews;

	DocumentReprocessService(MembershipQueryService memberships, DocumentProcessingRepository runs,
		ProcessingWrites writes, DocumentPreviewRepository previews) {
		this.memberships = memberships;
		this.runs = runs;
		this.writes = writes;
		this.previews = previews;
	}

	@Transactional
	public void reprocess(UUID userId, UUID companyId, UUID documentId) {
		memberships.requireConnectedMember(userId, companyId);
		// 문서 행을 잠근다(삭제·다른 다시 처리와 겹치지 않음)
		ReprocessTarget target = runs.lockForReprocess(companyId, documentId)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
		boolean securityBlocked = target.latestContentMatches()
			&& DocumentProcessingReasons.securityReason(target.latestErrorCode()) != null;
		boolean processingFailed = "FAILED".equals(target.latestRunStatus()) && !securityBlocked;
		boolean previewRequeued = previews.requeueFailed(documentId, writes.now());
		if (!processingFailed && !previewRequeued) {
			throw new BusinessException(securityBlocked ? DocumentErrorCode.DOCUMENT_SECURITY_REPROCESS_BLOCKED
				: CommonErrorCode.STATE_CONFLICT);
		}
		if (processingFailed) {
			runs.requeue(target, writes.now());
		}
	}
}
