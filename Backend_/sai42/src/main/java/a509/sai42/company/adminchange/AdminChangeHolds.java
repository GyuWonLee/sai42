package a509.sai42.company.adminchange;

import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.company.profile.supplement.DocumentReviewSupplements;
import a509.sai42.company.profile.supplement.DocumentReviewSupplements.DocumentItem;

/**
 * 관리자 이의제기 인정 때 옛 관리자 자료를 재확인 보류로 만든다(ACC-010). 인정 트랜잭션 안에서 기업 잠금 뒤 부른다.
 * <ul>
 *   <li>옛 관리자가 올리고 지우지 않은 문서 → DOCUMENT 보류</li>
 *   <li>그 문서에서 확인된 뒤 고치지 않은 항목(문서 삭제 때 함께 빠지는 항목과 같은 기준) → 그 문서에 묶인 PROFILE_ITEM 보류</li>
 *   <li>최신 버전 작성자가 옛 관리자이고 ACTIVE인 항목 → PROFILE_ITEM 보류</li>
 * </ul>
 * 이미 보류 중인 대상은 그대로 둔다(같은 대상 보류 중은 하나).
 */
@Service
public class AdminChangeHolds {

	private final AdminChangeReviewRepository reviews;
	private final DocumentReviewSupplements reviewSupplements;

	AdminChangeHolds(AdminChangeReviewRepository reviews, DocumentReviewSupplements reviewSupplements) {
		this.reviews = reviews;
		this.reviewSupplements = reviewSupplements;
	}

	/**
	 * @return 새로 만든 보류 수(문서·항목)
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public Created holdPreviousAdminData(UUID companyId, UUID requestId, UUID previousAdminUserId) {
		int documents = 0;
		int items = 0;
		for (UUID documentId : reviews.documentsUploadedBy(companyId, previousAdminUserId)) {
			UUID documentHold = AdminChangeReviewRepository.newId();
			if (!reviews.insertPending(documentHold, companyId, requestId, AdminChangeReviewRepository.DOCUMENT,
				documentId, null, previousAdminUserId)) {
				continue;
			}
			documents++;
			for (DocumentItem item : reviewSupplements.findDocumentItems(companyId, documentId)) {
				items += hold(companyId, requestId, item.itemId(), documentHold, previousAdminUserId);
			}
		}
		for (UUID itemId : reviews.itemsAuthoredBy(companyId, previousAdminUserId)) {
			items += hold(companyId, requestId, itemId, null, previousAdminUserId);
		}
		return new Created(documents, items);
	}

	private int hold(UUID companyId, UUID requestId, UUID itemId, UUID parentId, UUID previousAdminUserId) {
		return reviews.insertPending(AdminChangeReviewRepository.newId(), companyId, requestId,
			AdminChangeReviewRepository.PROFILE_ITEM, itemId, parentId, previousAdminUserId) ? 1 : 0;
	}

	/**
	 * @param documents 새로 보류한 문서 수
	 * @param items     새로 보류한 프로필 항목 수(문서에 묶인 항목 포함)
	 */
	public record Created(int documents, int items) {
	}
}
