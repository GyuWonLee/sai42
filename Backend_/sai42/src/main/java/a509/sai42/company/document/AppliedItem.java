package a509.sai42.company.document;

import java.util.List;
import java.util.UUID;

import a509.sai42.company.profile.supplement.DocumentReviewSupplements.DocumentItems;

/**
 * 문서 확인값으로 프로필에 들어가 있는 항목(자료함 appliedItems, 삭제 영향 removedProfileItems).
 *
 * @param itemId 6.11 항목 ID
 * @param field  project(수행 이력)·certifications(인증)
 * @param label  화면 안내용 이름(실적 제목·인증명). 없으면 null
 */
public record AppliedItem(UUID itemId, String field, String label) {

	static List<AppliedItem> of(DocumentItems items) {
		return items.applied().stream().map(item -> new AppliedItem(item.itemId(), item.field(), item.label()))
			.toList();
	}
}
