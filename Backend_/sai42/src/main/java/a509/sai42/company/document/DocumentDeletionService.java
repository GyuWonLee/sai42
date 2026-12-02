package a509.sai42.company.document;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import a509.sai42.common.analysis.AnalysisInvalidation;
import a509.sai42.common.analysis.AnalysisInvalidation.Target;
import a509.sai42.common.analysis.AnalysisInvalidator;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.company.document.DocumentRepository.CleanupTarget;
import a509.sai42.company.document.DocumentRepository.DeletionTarget;
import a509.sai42.company.document.DocumentRepository.Row;
import a509.sai42.company.profile.ProfileChangeOutbox.Cause;
import a509.sai42.company.profile.ProfileFinalizer;
import a509.sai42.company.profile.supplement.DocumentReviewSupplements;
import a509.sai42.company.profile.supplement.DocumentReviewSupplements.DocumentItems;
import a509.sai42.notice.retention.ChecklistDocumentLinkReleaser;

/**
 * 기업 문서 삭제(API 6.12B, DOC-003). 기업 연결 회원이면 누구나 지울 수 있고 지운 회원을 남긴다. 한 트랜잭션에서:
 * <ol>
 *   <li>분석 무효화(COMPANY_EVIDENCE_DELETED·COMPANY_DOCUMENT). 기업 잠금 전에 부르고 실패하면 전체를 되돌린다(503)</li>
 *   <li>기업 잠금 → 문서 잠금 → 문서 DELETED, 진행 중 AI 처리 취소, 문서 본문(파싱·GMS 원문) 비움(후보·확인 기록은 남김)</li>
 *   <li>이 문서 확인값이 최신인 프로필 항목에 삭제 버전(확인 뒤 회원이 고친 항목은 남김)</li>
 *   <li>재확정 + 재분석 요청(COMPANY_EVIDENCE_DELETED·REMOVED, 프로필이 같아도 연결 회원용은 남김)</li>
 *   <li>저장 파일 삭제 대기, AI 색인 삭제 대기(등록한 적 없으면 바로 DELETED), 준비 항목의 문서 연결 해제</li>
 * </ol>
 * 커밋 뒤 저장 파일을 바로 지우고, 실패하면 파일 정리 작업이 다시 한다. 과거 확정 프로필·근거는 지우지 않는다(ERD 786).
 */
@Service
public class DocumentDeletionService {

	private static final String USER_DELETED = "USER_DELETED";
	// 마지막 회원이 떠난 기업 정리(075 deletion_reason)
	private static final String ABANDONED = "COMPANY_ABANDONED";
	private static final String INVALIDATION_REASON = "COMPANY_EVIDENCE_DELETED";
	private static final String INVALIDATION_TARGET = "COMPANY_DOCUMENT";
	// 053 change_reason, 076 deletion_reason
	private static final String CHANGE_REASON = "DOCUMENT_DELETED";

	private static final Logger log = LoggerFactory.getLogger(DocumentDeletionService.class);

	private final MembershipQueryService memberships;
	private final DocumentRepository documents;
	private final DocumentReviewSupplements reviewSupplements;
	private final AnalysisInvalidator invalidator;
	private final ProfileFinalizer finalizer;
	private final DocumentUploadCleanupJob files;
	private final ChecklistDocumentLinkReleaser checklistLinks;
	private final DocumentPreviewRepository previews;
	private final Clock clock;

	DocumentDeletionService(MembershipQueryService memberships, DocumentRepository documents,
		DocumentReviewSupplements reviewSupplements, AnalysisInvalidator invalidator, ProfileFinalizer finalizer,
		DocumentUploadCleanupJob files, ChecklistDocumentLinkReleaser checklistLinks,
		DocumentPreviewRepository previews, Clock clock) {
		this.previews = previews;
		this.memberships = memberships;
		this.documents = documents;
		this.reviewSupplements = reviewSupplements;
		this.invalidator = invalidator;
		this.finalizer = finalizer;
		this.files = files;
		this.checklistLinks = checklistLinks;
		this.clock = clock;
	}

	/**
	 * 삭제 영향 조회(삭제 확인 창). 바꾸는 것은 없다. 무효화될 분석 수는 `analysis` 모듈이 실제로 무효화해야 알 수 있어 삭제 응답에서 준다.
	 *
	 * @throws BusinessException 404 RESOURCE_NOT_FOUND(없거나 삭제된 문서, 다른 기업)
	 */
	@Transactional(readOnly = true)
	public DeletionImpact impact(UUID userId, UUID companyId, UUID documentId) {
		Row row = requireDocument(userId, companyId, documentId);
		DocumentItems items = reviewSupplements.applied(companyId, documentId);
		boolean processing = DocumentProcessingView.of(row.documentType(), row.latestRun()).status()
			== DocumentProcessingView.Status.PROCESSING;
		return new DeletionImpact(documentId, AppliedItem.of(items), items.editedCount(), processing);
	}

	/**
	 * 회원이 문서를 지운다.
	 *
	 * @throws BusinessException 404 RESOURCE_NOT_FOUND, 503 ANALYSIS_INVALIDATION_FAILED(분석 무효화 실패·미연결)
	 */
	@Transactional
	public DeletionResult delete(UUID userId, UUID companyId, UUID documentId) {
		return delete(userId, companyId, documentId, () -> {
		});
	}

	/**
	 * 기업·문서를 잠근 뒤 호출한 쪽 확인을 한 번 더 하고 지운다(관리자 변경 재확인 삭제: 관리자·보류 상태 재확인).
	 * 확인이 예외를 던지면 무효화까지 함께 되돌린다.
	 *
	 * @param afterLock 잠근 뒤 실행할 확인
	 */
	@Transactional
	public DeletionResult delete(UUID userId, UUID companyId, UUID documentId, Runnable afterLock) {
		// 분석 무효화를 부르기 전에 연결 회원·문서를 먼저 본다(없는 문서·다른 기업으로 무효화를 일으키지 않게)
		requireDocument(userId, companyId, documentId);
		return deleteDocument(companyId, documentId, userId, USER_DELETED, afterLock);
	}

	/**
	 * 삭제 본체. 호출한 쪽 트랜잭션 안에서 부른다.
	 *
	 * @param actorId   지운 회원(문서를 잠근 뒤 연결을 다시 보고 삭제자로 남긴다). 시스템 정리면 null(삭제자·재분석 요청자 없음,
	 *                  프로필 항목 삭제자는 마지막 작성자)
	 * @param afterLock 잠근 뒤 실행할 호출한 쪽 확인
	 */
	DeletionResult deleteDocument(UUID companyId, UUID documentId, UUID actorId, String reason, Runnable afterLock) {
		Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
		Long invalidated = invalidate(companyId, documentId, now);
		finalizer.lockCompany(companyId);
		DeletionTarget target = documents.lockForDelete(companyId, documentId)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
		// 잠금을 기다리는 사이 내보내졌거나 탈퇴했으면 막는다
		if (actorId != null) {
			memberships.requireConnectedMember(actorId, companyId);
		}
		afterLock.run();
		List<UUID> removed = remove(companyId, documentId, target, actorId, reason, now);
		UUID dispatchRequestId = finalizer.finalizeForMemberChange(companyId, CHANGE_REASON, actorId,
			Cause.evidenceDeleted(documentId, target.contentVersion()));
		return new DeletionResult(true, invalidated, dispatchRequestId, removed);
	}

	/**
	 * 마지막 회원이 떠난 기업 정리 1단계: 지우지 않은 문서마다 분석 무효화. 기업 잠금 전에 부른다(같은 트랜잭션).
	 *
	 * @return 무효화한 문서. 기업을 잠근 뒤 {@link #removeAllForAbandonment}에 넘긴다
	 */
	public List<UUID> invalidateAllForAbandonment(UUID companyId, Instant now) {
		List<UUID> documentIds = documents.findUndeletedIds(companyId);
		documentIds.forEach(documentId -> invalidate(companyId, documentId, now));
		return documentIds;
	}

	/**
	 * 마지막 회원이 떠난 기업 정리 2단계: 기업을 잠근 뒤 문서를 지운다(삭제자 없음, 사유 COMPANY_ABANDONED). 재확정·재분석
	 * 요청은 호출한 쪽이 한 번에 한다.
	 */
	public void removeAllForAbandonment(UUID companyId, List<UUID> documentIds, Instant now) {
		for (UUID documentId : documentIds) {
			documents.lockForDelete(companyId, documentId)
				.ifPresent(target -> remove(companyId, documentId, target, null, ABANDONED, now));
		}
	}

	private Long invalidate(UUID companyId, UUID documentId, Instant now) {
		return invalidator.invalidate(new AnalysisInvalidation(IdGenerator.newId(), INVALIDATION_REASON, companyId,
			new Target(INVALIDATION_TARGET, documentId.toString()), now));
	}

	// 기업·문서를 잠근 뒤: DELETED·처리 취소·본문 비움·문서 확인 항목 삭제·준비 항목 연결 해제·원본과 변환본 PDF 삭제 대기
	private List<UUID> remove(UUID companyId, UUID documentId, DeletionTarget target, UUID actorId, String reason,
		Instant now) {
		documents.markDocumentDeleted(documentId, actorId, reason, now);
		documents.cancelAndPurgeRuns(documentId, now);
		List<UUID> removed = reviewSupplements.deleteDocumentItems(companyId, documentId, actorId, now);
		checklistLinks.releaseByCompanyDocument(documentId, now);
		if (target.fileId() != null) {
			deleteFile(new CleanupTarget(target.fileId(), target.storageUri()));
		}
		previews.removeForDocument(documentId).ifPresent(this::deleteFile);
		return removed;
	}

	private void deleteFile(CleanupTarget file) {
		documents.markFileDeletePending(file.fileId(), CHANGE_REASON);
		deleteFileAfterCommit(file);
	}

	// 커밋 뒤 저장소에서 바로 지운다. 실패해도 삭제는 이미 끝났고 정리 작업이 다시 한다
	private void deleteFileAfterCommit(CleanupTarget file) {
		TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
			@Override
			public void afterCommit() {
				try {
					files.deleteStored(file);
				} catch (RuntimeException e) {
					log.warn("삭제한 문서 파일을 바로 지우지 못했습니다(정리 작업이 다시 시도) fileId={} cause={}", file.fileId(),
						e.getClass().getSimpleName());
				}
			}
		});
	}

	private Row requireDocument(UUID userId, UUID companyId, UUID documentId) {
		memberships.requireConnectedMember(userId, companyId);
		return documents.findOne(companyId, documentId)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
	}

	/**
	 * @param removedProfileItems 함께 빠질 프로필 항목(이 문서 확인값이 최신인 항목)
	 * @param keptEditedItemCount 이 문서에서 나왔지만 회원이 고쳐 남는 항목 수
	 * @param processingCancelled AI 처리 중이라 삭제하면 처리가 취소되는지
	 */
	public record DeletionImpact(UUID documentId, List<AppliedItem> removedProfileItems, int keptEditedItemCount,
								 boolean processingCancelled) {
	}

	/**
	 * @param invalidatedAnalysisCount `analysis` 모듈이 무효로 바꾼 분석 수. 분석 무효화 연결이 없는 로컬·테스트면 null
	 * @param dispatchRequestId        재분석 요청 ID. 연결 회원이 없으면 null
	 * @param removedProfileItemIds    함께 뺀 프로필 항목 ID(6.11 항목 ID)
	 */
	public record DeletionResult(boolean deleted, Long invalidatedAnalysisCount, UUID dispatchRequestId,
								 List<UUID> removedProfileItemIds) {
	}
}
