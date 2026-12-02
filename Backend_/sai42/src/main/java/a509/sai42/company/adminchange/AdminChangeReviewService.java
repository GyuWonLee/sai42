package a509.sai42.company.adminchange;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.response.CursorCodec;
import a509.sai42.common.response.CursorPage;
import a509.sai42.company.adminchange.AdminChangeReviewRepository.ReviewRow;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.company.document.DocumentDeletionService;
import a509.sai42.company.profile.ProfileFinalizer;
import a509.sai42.company.profile.supplement.ProfileItemService;

/**
 * 새 관리자의 관리자 변경 재확인(ACC-010): 옛 관리자 자료 보류 목록과 항목별 유지·삭제. 기업 관리자만.
 * <ul>
 *   <li>유지: 보류를 KEPT로(문서면 묶인 항목도) 바꾸고 프로필을 다시 확정해 판정 근거로 되돌린다(재분석 요청)</li>
 *   <li>삭제: 기존 삭제(항목 6.11, 문서 6.12B)를 그대로 부른다. 무효화·재확정·재분석은 그 기능이 하고, 보류는 대상 테이블
 *       트리거가 DELETED로 닫는다</li>
 *   <li>문서에 묶인 항목은 그 문서에서 함께 정한다. 6.11·6.12B로 직접 지우거나 다른 회원이 고쳐도 보류가 닫힌다(트리거)</li>
 * </ul>
 */
@Service
public class AdminChangeReviewService {

	static final String CHANGE_REASON = "ADMIN_CHANGE_REVIEW";
	private static final String PENDING = "PENDING";

	private final MembershipQueryService memberships;
	private final AdminChangeReviewRepository reviews;
	private final ProfileFinalizer finalizer;
	private final ProfileItemService profileItems;
	private final DocumentDeletionService documents;
	private final Clock clock;

	AdminChangeReviewService(MembershipQueryService memberships, AdminChangeReviewRepository reviews,
		ProfileFinalizer finalizer, ProfileItemService profileItems, DocumentDeletionService documents, Clock clock) {
		this.memberships = memberships;
		this.reviews = reviews;
		this.finalizer = finalizer;
		this.profileItems = profileItems;
		this.documents = documents;
		this.clock = clock;
	}

	/**
	 * @param status 기본 PENDING
	 */
	@Transactional(readOnly = true)
	public CursorPage<ReviewView> list(UUID userId, UUID companyId, Status status, String cursor, int size) {
		memberships.requireCompanyAdmin(userId, companyId);
		UUID afterId = cursor == null ? null : CursorCodec.decode(cursor, 1, parts -> UUID.fromString(parts[0]));
		List<ReviewRow> rows = reviews.list(companyId, status.name(), afterId, size + 1);
		boolean hasNext = rows.size() > size;
		List<ReviewRow> page = rows.stream().limit(size).toList();
		Map<UUID, List<ReviewRow>> children = children(companyId, page);
		List<ReviewView> items = page.stream()
			.map(row -> view(row, children.getOrDefault(row.id(), List.of()))).toList();
		return new CursorPage<>(items, hasNext ? CursorCodec.encode(items.getLast().reviewId()) : null, hasNext);
	}

	/**
	 * @throws BusinessException 403(관리자 아님), 404(없는 보류·다른 기업), 409 STATE_CONFLICT(이미 정함·문서에 묶인 항목),
	 *                           412 VERSION_CONFLICT, 503 ANALYSIS_INVALIDATION_FAILED(삭제 때 분석 무효화 실패)
	 */
	@Transactional
	public ReviewView decide(UUID userId, UUID companyId, UUID reviewId, Decision decision, long version) {
		memberships.requireCompanyAdmin(userId, companyId);
		// 관리자 교체·직접 삭제·다른 요청도 기업을 잠그므로, 잠근 뒤 관리자·보류 상태를 다시 본다
		Runnable recheck = () -> {
			memberships.requireCompanyAdmin(userId, companyId);
			decidable(companyId, reviewId, version);
		};
		if (decision == Decision.KEEP) {
			finalizer.lockCompany(companyId);
			recheck.run();
			reviews.keep(companyId, reviewId, version, userId, now());
			finalizer.finalizeForMemberChange(companyId, CHANGE_REASON, userId, false);
		} else {
			// 삭제 기능이 무효화를 기업 잠금 전에 하므로 여기서는 잠그지 않고, 잠근 뒤 확인을 넘긴다
			ReviewRow review = decidable(companyId, reviewId, version);
			if (AdminChangeReviewRepository.DOCUMENT.equals(review.targetType())) {
				documents.delete(userId, companyId, review.targetId(), recheck);
			} else {
				profileItems.delete(userId, companyId, review.targetId(), review.itemVersion(), recheck);
			}
		}
		ReviewRow decided = reviews.find(companyId, reviewId).orElseThrow();
		return view(decided, children(companyId, List.of(decided)).getOrDefault(reviewId, List.of()));
	}

	// 문서 보류에 묶인 항목 보류를 문서별로 묶는다(한 번에 읽는다)
	private Map<UUID, List<ReviewRow>> children(UUID companyId, List<ReviewRow> rows) {
		List<UUID> documents = rows.stream()
			.filter(row -> AdminChangeReviewRepository.DOCUMENT.equals(row.targetType())).map(ReviewRow::id).toList();
		return reviews.children(companyId, documents).stream()
			.collect(Collectors.groupingBy(ReviewRow::parentReviewId));
	}

	// 정할 수 있는 보류인지: 없음 404, 문서에 묶인 항목·이미 정함 409, version 412
	private ReviewRow decidable(UUID companyId, UUID reviewId, long version) {
		ReviewRow review = reviews.find(companyId, reviewId)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
		if (review.parentReviewId() != null) {
			throw new BusinessException(CommonErrorCode.STATE_CONFLICT, "문서에서 나온 항목은 그 문서에서 함께 정해 주세요.");
		}
		if (!PENDING.equals(review.status())) {
			throw new BusinessException(CommonErrorCode.STATE_CONFLICT, "이미 정한 항목입니다.");
		}
		if (review.version() != version) {
			throw new BusinessException(CommonErrorCode.VERSION_CONFLICT);
		}
		return review;
	}

	private static ReviewView view(ReviewRow row, List<ReviewRow> children) {
		List<LinkedItem> linked = children.stream()
			.map(child -> new LinkedItem(child.id(), child.targetId(), child.itemField(), child.itemLabel(),
				Status.valueOf(child.status()))).toList();
		return new ReviewView(row.id(), TargetType.valueOf(row.targetType()), row.targetId(), row.itemField(),
			row.itemLabel(), row.documentName(), row.documentType(), linked, row.previousAuthorName(),
			Status.valueOf(row.status()), row.decidedByName(), row.decidedAt(), row.createdAt(), row.version());
	}

	private Instant now() {
		return clock.instant().truncatedTo(ChronoUnit.MICROS);
	}

	public enum Decision {
		KEEP, DELETE
	}

	public enum Status {
		PENDING, KEPT, DELETED
	}

	public enum TargetType {
		PROFILE_ITEM, DOCUMENT
	}

	/**
	 * @param targetId           항목이면 6.11 항목 ID, 문서면 문서 ID
	 * @param itemField          항목 종류(6.11 field). 문서면 null
	 * @param itemLabel          항목 이름 요약(실적 제목·인증명 등). 없으면 null
	 * @param documentName       문서 표시 이름. 항목이면 null
	 * @param linkedItems        문서에서 나온 항목(문서와 함께 정한다). 항목이면 빈 목록
	 * @param previousAuthorName 옛 관리자 이름(탈퇴면 "탈퇴한 회원")
	 * @param decidedByName      정한 사람(시스템 정리면 null)
	 * @param version            유지·삭제 때 그대로 보낸다
	 */
	public record ReviewView(UUID reviewId, TargetType targetType, UUID targetId, String itemField, String itemLabel,
							 String documentName, String documentType, List<LinkedItem> linkedItems,
							 String previousAuthorName, Status status, String decidedByName, Instant decidedAt,
							 Instant createdAt, long version) {
	}

	public record LinkedItem(UUID reviewId, UUID itemId, String itemField, String itemLabel, Status status) {
	}
}
