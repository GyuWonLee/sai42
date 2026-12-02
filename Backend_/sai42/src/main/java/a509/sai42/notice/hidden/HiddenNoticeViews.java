package a509.sai42.notice.hidden;

import java.time.Instant;
import java.util.UUID;

/**
 * 개인 숨김·해제·숨긴 공고 목록 응답(ERD 149).
 */
public final class HiddenNoticeViews {

	private HiddenNoticeViews() {
	}

	/**
	 * 숨김(PUT) 결과.
	 *
	 * @param companyId 숨긴 기업 문맥(현재 연결 기업)
	 * @param created   이번 요청으로 숨겼으면 true, 이미 숨겨져 있어 그대로 돌려주면 false
	 */
	public record Hidden(UUID noticeId, UUID companyId, boolean hidden, Instant hiddenAt, boolean created) {
	}

	/**
	 * 해제(DELETE) 결과. 숨기지 않은 공고여도 200으로 {@code hidden=false}를 돌려준다.
	 *
	 * @param released 이번 요청으로 해제했으면 true
	 */
	public record Unhidden(UUID noticeId, UUID companyId, boolean hidden, boolean released) {
	}

	/**
	 * 숨긴 공고 목록 항목(현재 연결 기업 문맥).
	 *
	 * @param accessible 현재 공개 공고(FINALIZED 버전이 있는 ANNOUNCEMENT)인지. false면 {@code notice}는 null
	 */
	public record HiddenItem(UUID noticeId, Instant hiddenAt, boolean accessible, NoticeSummary notice) {
	}

	/**
	 * 숨긴 목록의 공개 공고 정보(현재 공개 버전 기준). 상태·대표 마감·기관은 저장 공고 요약과 같은 규칙(FE 11-12).
	 *
	 * @param status                 OPEN·CLOSED·CANCELLED·UNKNOWN(공고 목록과 같음)
	 * @param statusReason           UNKNOWN 등의 사유. 없으면 null
	 * @param representativeDeadline 대표 마감(공고 목록과 같음). 미확정이면 null
	 * @param organization           공고 기관. 없으면 null
	 */
	public record NoticeSummary(String bidNoticeNumber, UUID currentVersionId, String title, boolean cancelled,
								a509.sai42.notice.status.NoticeStatus status,
								a509.sai42.notice.status.NoticeStatusReason statusReason,
								a509.sai42.notice.query.NoticeViews.RepresentativeDeadline representativeDeadline,
								String organization) {

		/** 상태·마감·기관 추가 전 호환. */
		public NoticeSummary(String bidNoticeNumber, UUID currentVersionId, String title, boolean cancelled) {
			this(bidNoticeNumber, currentVersionId, title, cancelled, null, null, null, null);
		}
	}
}
