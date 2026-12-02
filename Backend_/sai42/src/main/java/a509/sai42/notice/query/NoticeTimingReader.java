package a509.sai42.notice.query;

import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.notice.query.NoticeQueryRepository.Row;
import a509.sai42.notice.query.NoticeViews.RepresentativeDeadline;
import a509.sai42.notice.status.NoticeStatus;
import a509.sai42.notice.status.NoticeStatusReason;
import a509.sai42.notice.status.NoticeStatusResult;

/**
 * 여러 공고의 탐색 상태·대표 마감·정정 여부를 한 번에 읽는다(저장 목록 SAV-003, 준비 현황 PRE-005·006).
 * 공고 목록(7.1)과 <b>같은 SQL·같은 규칙</b>({@code notice-deadline/v1}, 상태 우선순위, 정정 v1)을 쓴다. 권한 검사는 하지 않으므로
 * 부르는 쪽이 대상 공고를 이미 확인한 뒤 쓴다.
 */
@Component
public class NoticeTimingReader {

	private final NoticeQueryRepository repository;
	private final Clock clock;

	public NoticeTimingReader(NoticeQueryRepository repository, Clock clock) {
		this.repository = repository;
		this.clock = clock;
	}

	/**
	 * @param status                OPEN·CLOSED·CANCELLED·UNKNOWN(공고 목록 status와 같음)
	 * @param statusReason          UNKNOWN 등의 사유(공고 목록과 같음). 없으면 null
	 * @param representativeDeadline 대표 마감(입찰 마감). 미확정이면 null
	 * @param corrected             정정 여부(공고 목록과 같은 v1 규칙)
	 * @param currentOrder          현재 공개 버전의 원천 차수(003 source_notice_order 원문)
	 * @param currentVersionFinalizedAt 현재 공개 버전의 확정 시각(003 finalized_at)
	 * @param organization          공고 기관(공고 목록 organization과 같음). 없으면 null
	 * @param publishedAt           현재 공개 버전의 게시일(공고 목록 publishedAt과 같음). 없으면 null
	 */
	public record NoticeTiming(NoticeStatus status, NoticeStatusReason statusReason,
							   RepresentativeDeadline representativeDeadline, boolean corrected, String currentOrder,
							   Instant currentVersionFinalizedAt, String organization, Instant publishedAt) {

		/** 기관·게시일 추가 전 호환(FE 11-12). */
		public NoticeTiming(NoticeStatus status, NoticeStatusReason statusReason, RepresentativeDeadline representativeDeadline,
							boolean corrected, String currentOrder, Instant currentVersionFinalizedAt) {
			this(status, statusReason, representativeDeadline, corrected, currentOrder, currentVersionFinalizedAt, null, null);
		}
	}

	/**
	 * @param announcementIds 공고(ANNOUNCEMENT) id. 공개 버전이 없거나 공고가 아닌 id는 결과에 없다
	 */
	@Transactional(readOnly = true)
	public Map<UUID, NoticeTiming> read(Collection<UUID> announcementIds) {
		Objects.requireNonNull(announcementIds, "announcementIds");
		Map<UUID, NoticeTiming> timings = new HashMap<>();
		if (announcementIds.isEmpty()) {
			return timings;
		}
		Instant now = clock.instant();
		java.util.List<Row> rows = repository.findCurrentAll(new LinkedHashSet<>(announcementIds), now);
		Map<UUID, Instant> finalizedAt = repository.findFinalizedAt(rows.stream().map(Row::revisionId).toList());
		for (Row row : rows) {
			NoticeStatusResult status = NoticeQueryService.status(row, now);
			timings.put(row.noticeId(), new NoticeTiming(status.status(), status.statusReason(),
				NoticeQueryService.representativeDeadline(row), row.corrected(), row.sourceNoticeOrder(),
				finalizedAt.get(row.revisionId()), row.organization(), row.publishedAt()));
		}
		return timings;
	}

	/**
	 * 사용자가 그 기업 문맥에서 숨긴 공고(149). 알림·목록에서 숨긴 공고를 구분하는 데 쓴다.
	 *
	 * @return 숨긴 공고(ANNOUNCEMENT) id
	 */
	@Transactional(readOnly = true)
	public java.util.Set<UUID> hidden(UUID userId, UUID companyId, Collection<UUID> announcementIds) {
		Objects.requireNonNull(announcementIds, "announcementIds");
		if (userId == null || companyId == null) {
			return java.util.Set.of();
		}
		return repository.findHidden(userId, companyId, new LinkedHashSet<>(announcementIds));
	}
}
