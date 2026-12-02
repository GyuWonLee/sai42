package a509.sai42.user.notification.delivery;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Component;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.exception.ErrorCode;
import a509.sai42.common.response.CursorPage;
import a509.sai42.company.api.CompanyRole;
import a509.sai42.company.api.CurrentMembership;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.notice.preparation.PreparationService;
import a509.sai42.notice.preparation.PreparationViews.Summary;
import a509.sai42.notice.query.NoticeViews.RepresentativeDeadline;
import a509.sai42.notice.saved.SavedNoticeService;
import a509.sai42.notice.saved.SavedNoticeViews.SavedItem;
import a509.sai42.notice.status.NoticeStatus;
import a509.sai42.recommendation.dto.RecommendationFilters;
import a509.sai42.recommendation.dto.response.RecommendationCardResponse;
import a509.sai42.recommendation.service.RecommendationListQueryService;
import a509.sai42.recommendation.service.RecommendationSummaryService;
import a509.sai42.recommendation.service.RecommendationSummaryService.Snapshot;

/**
 * 알림 대상 공고를 다른 모듈 조회 서비스로 읽는다(읽기만, `notice`·`recommendation` 표를 직접 읽지 않음). 모두 사용자 ID로 불러 각 서비스가 권한을
 * 확인한다.
 * <ul>
 *   <li>아침 요약: 추천 요약(숨긴 공고 제외, 개수·상위 몇 개)과 추천 목록(상위 카드를 찾을 때까지)</li>
 *   <li>마감·정정: 본인 저장 공고(현재 기업·열람 가능) + 현재 기업의 활성 준비 공고(중단 제외). 같은 공고는 하나로 합친다.
 *       숨긴 공고는 표시만 하고 거르는 것은 부르는 쪽이 한다(사유를 남기려고)</li>
 * </ul>
 */
@Component
class NotificationTargetReader {

	private static final int SAVED_PAGE_SIZE = SavedNoticeService.MAX_SIZE;
	// 아침 요약 카드 내용을 찾을 때 읽는 추천 목록 페이지 크기(목록 API 최대). 보통 첫 페이지에서 끝난다
	private static final int CARD_PAGE_SIZE = 100;
	// 활성 준비(IN_PROGRESS·COMPLETED)는 대상, 중단만 뺀다(COMPLETED는 체크리스트 완료일 뿐 제출 완료가 아님)
	private static final String PREPARATION_STOPPED = "STOPPED";
	// 추천을 볼 권한이 없어진 경우(보낼 대상 아님). 그 밖의 오류는 조회 장애라 그대로 던져 다시 시도하게 한다
	private static final Set<ErrorCode> ACCESS_LOST = Set.of(CommonErrorCode.AUTHENTICATION_REQUIRED,
		CommonErrorCode.COMPANY_ACCESS_DENIED, CommonErrorCode.ROLE_NOT_ALLOWED,
		CommonErrorCode.AFFILIATION_VERIFICATION_REQUIRED);

	private final MembershipQueryService memberships;
	private final RecommendationSummaryService summaries;
	private final RecommendationListQueryService recommendations;
	private final SavedNoticeService savedNotices;
	private final PreparationService preparations;

	NotificationTargetReader(MembershipQueryService memberships, RecommendationSummaryService summaries,
		RecommendationListQueryService recommendations, SavedNoticeService savedNotices,
		PreparationService preparations) {
		this.memberships = memberships;
		this.summaries = summaries;
		this.recommendations = recommendations;
		this.savedNotices = savedNotices;
		this.preparations = preparations;
	}

	/**
	 * 현재 기업의 노출 가능한 추천(숨긴 공고 제외). 기업 연결이 없거나(가입 대기 등), 추천을 볼 권한이 없거나, 추천이 없으면 빈 값.
	 * 추천 조회 장애는 예외로 던진다(호출한 쪽이 다시 시도).
	 *
	 * @param topCount 담을 상위 추천 수
	 */
	Optional<Digest> digest(UUID userId, int topCount) {
		Optional<CurrentMembership> membership = memberships.findCurrentMembership(userId)
			.filter(m -> m.isConnectedMember() || m.companyRole() == CompanyRole.ADMIN_CANDIDATE);
		if (membership.isEmpty()) {
			return Optional.empty();
		}
		UUID companyId = membership.get().companyId();
		Snapshot snapshot;
		Map<UUID, RecommendationCardResponse> cards;
		try {
			snapshot = summaries.summarize(userId, companyId, topCount);
			if (snapshot.previewNoticeIds().isEmpty()) {
				return Optional.empty();
			}
			cards = cards(userId, companyId, Set.copyOf(snapshot.previewNoticeIds()));
		} catch (BusinessException e) {
			if (ACCESS_LOST.contains(e.getErrorCode())) {
				return Optional.empty();
			}
			throw e;
		}
		List<RecommendationCardResponse> top = snapshot.previewNoticeIds().stream().map(cards::get)
			.filter(Objects::nonNull).toList();
		if (top.isEmpty()) {
			return Optional.empty();
		}
		long total = snapshot.groupCounts().values().stream().mapToLong(Long::longValue).sum();
		return Optional.of(new Digest(companyId, top, total));
	}

	// 상위 추천의 카드 내용: 숨긴 공고가 많으면 2페이지 이후에 있을 수 있어, 모두 찾거나 마지막 페이지까지 다음 페이지를 읽는다
	private Map<UUID, RecommendationCardResponse> cards(UUID userId, UUID companyId, Set<UUID> wanted) {
		Map<UUID, RecommendationCardResponse> found = new HashMap<>();
		String cursor = null;
		do {
			CursorPage<RecommendationCardResponse> page = recommendations.get(userId, companyId,
				new RecommendationFilters(null, null, null), cursor, CARD_PAGE_SIZE);
			for (RecommendationCardResponse card : page.items()) {
				if (wanted.contains(card.noticeId())) {
					found.putIfAbsent(card.noticeId(), card);
				}
			}
			String next = page.hasNext() ? page.nextCursor() : null;
			if (next != null && next.equals(cursor)) {
				throw new IllegalStateException("추천 목록 커서가 넘어가지 않습니다.");
			}
			cursor = next;
		} while (cursor != null && found.size() < wanted.size());
		return found;
	}

	/**
	 * 마감·정정 알림 대상: 본인 저장 공고(현재 연결 기업, 열람 가능) + 현재 기업의 활성 준비 공고(중단 제외). 공고 ID(ANNOUNCEMENT)로
	 * 합친다.
	 */
	List<TrackedNotice> tracked(UUID userId) {
		Map<UUID, TrackedNotice> byNotice = new LinkedHashMap<>();
		String cursor = null;
		do {
			CursorPage<SavedItem> page = savedNotices.list(userId, cursor, SAVED_PAGE_SIZE);
			for (SavedItem item : page.items()) {
				if (item.currentCompany() && item.accessible() && item.notice() != null) {
					var notice = item.notice();
					merge(byNotice, new TrackedNotice(item.noticeId(), notice.currentVersionId(), item.companyId(),
						notice.title(), notice.bidNoticeNumber(), notice.status(), deadline(notice.representativeDeadline()),
						notice.corrected(), notice.currentOrder(), notice.currentVersionFinalizedAt(), item.hidden(),
						item.savedAt(), EnumSet.of(Source.SAVED), null));
				}
			}
			cursor = page.hasNext() ? page.nextCursor() : null;
		} while (cursor != null);

		Optional<CurrentMembership> membership = memberships.findCurrentMembership(userId)
			.filter(CurrentMembership::isConnectedMember);
		if (membership.isPresent()) {
			UUID companyId = membership.get().companyId();
			for (Summary summary : preparations.list(userId, companyId, null)) {
				if (PREPARATION_STOPPED.equals(summary.status())) {
					continue;
				}
				merge(byNotice, new TrackedNotice(summary.announcementId(), summary.currentNoticeVersionId(), companyId,
					summary.title(), summary.noticeNo(), summary.noticeStatus(), deadline(summary.representativeDeadline()),
					summary.corrected(), summary.currentOrder(), summary.currentVersionFinalizedAt(),
					Boolean.TRUE.equals(summary.hidden()), summary.startedAt(), EnumSet.of(Source.PREPARATION),
					new Progress(summary.completedRequiredCount(), summary.requiredCount())));
			}
		}
		return new ArrayList<>(byNotice.values());
	}

	// 저장과 준비가 같은 공고면 출처를 합치고, 추적 시작은 더 이른 쪽, 버전·제목은 먼저 읽은 쪽(저장), 진행률은 준비 쪽을 쓴다.
	// 숨김은 어느 쪽이든 숨겼으면 숨긴 것으로 본다
	private static void merge(Map<UUID, TrackedNotice> byNotice, TrackedNotice next) {
		byNotice.merge(next.noticeId(), next, (first, second) -> {
			Set<Source> sources = EnumSet.copyOf(first.sources());
			sources.addAll(second.sources());
			Instant since = first.since().isBefore(second.since()) ? first.since() : second.since();
			return new TrackedNotice(first.noticeId(), first.versionId(), first.companyId(), first.title(),
				first.noticeNo(), first.status(), first.deadlineAt(), first.corrected() || second.corrected(),
				first.currentOrder(), first.finalizedAt(), first.hidden() || second.hidden(), since, sources,
				first.progress() != null ? first.progress() : second.progress());
		});
	}

	private static Instant deadline(RepresentativeDeadline deadline) {
		return deadline == null ? null : deadline.at();
	}

	enum Source {
		SAVED, PREPARATION
	}

	/**
	 * @param top   담을 상위 추천(숨긴 공고 제외)
	 * @param total 지금 노출되는 추천 전체 수(숨긴 공고 제외)
	 */
	record Digest(UUID companyId, List<RecommendationCardResponse> top, long total) {
	}

	/**
	 * @param noticeId     공고(ANNOUNCEMENT) ID
	 * @param versionId    지금 공고 버전
	 * @param deadlineAt   대표 마감 시각. 정할 수 없으면 null
	 * @param currentOrder 지금 버전의 나라장터 공고 차수(예: "002"). 없으면 null
	 * @param finalizedAt  지금 버전의 확정 시각. 정정 알림이 저장·준비 시작 뒤의 정정인지 가른다
	 * @param hidden       사용자가 이 기업 문맥에서 숨긴 공고(알림에서 뺀다)
	 * @param since        저장 시각 또는 준비 시작 시각(둘 다면 이른 쪽)
	 * @param progress     준비 공고의 필수 항목 진행(저장만 한 공고는 null)
	 */
	record TrackedNotice(UUID noticeId, UUID versionId, UUID companyId, String title, String noticeNo,
						 NoticeStatus status, Instant deadlineAt, boolean corrected, String currentOrder,
						 Instant finalizedAt, boolean hidden, Instant since, Set<Source> sources, Progress progress) {
	}

	record Progress(int completedRequired, int required) {
	}
}
