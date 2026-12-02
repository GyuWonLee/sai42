package a509.sai42.notice.saved;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 개인 저장(API 7.3, SAV-001~003)·공고 사용자 상태(DTL-008) 응답.
 */
public final class SavedNoticeViews {

	private SavedNoticeViews() {
	}

	/**
	 * 저장(PUT) 결과.
	 *
	 * @param savedNoticeId 저장 행(ERD 120) id
	 * @param companyId     저장한 기업 문맥(현재 연결 기업)
	 * @param created       이번 요청으로 새로 저장했으면 true, 이미 저장돼 있어 기존 행을 돌려주면 false
	 */
	public record Saved(UUID savedNoticeId, UUID noticeId, UUID companyId, boolean saved, Instant savedAt,
						boolean created) {
	}

	/**
	 * 해제(DELETE) 결과. 해제할 활성 저장이 없어도 200으로 {@code saved=false}를 돌려준다.
	 *
	 * @param savedNoticeId 이번에 해제한 저장 행 id. 해제할 행이 없었으면 null
	 * @param released      이번 요청으로 해제했으면 true
	 */
	public record Released(UUID noticeId, UUID savedNoticeId, boolean saved, boolean released) {
	}

	/**
	 * 저장 목록 항목. 과거 소속(현재 연결 기업이 아닌 문맥)의 저장은 저장 ID·시각·공개 공고 정보만 담고 {@code companyId}는 null이다.
	 *
	 * @param currentCompany 지금 연결된 기업 문맥의 저장인지
	 * @param companyId      현재 연결 기업 문맥일 때만 값이 있다
	 * @param accessible     현재 공개 공고(FINALIZED 버전이 있는 ANNOUNCEMENT)인지. false면 {@code notice}는 null
	 * @param preparations   준비 여부(SAV-003): 현재 연결 기업 문맥의 저장일 때만, 그 기업의 이 공고(또는 연결된 신청 단위) 준비.
	 *                       과거 소속 저장이면 기업 데이터를 노출하지 않으므로 빈 배열
	 * @param hidden         사용자가 현재 연결 기업 문맥에서 이 공고를 숨겼는지(149). 과거 소속 저장이면 false.
	 *                       알림(BE1)이 숨긴 공고를 빼는 데 쓴다(2026-11-10)
	 */
	public record SavedItem(UUID savedNoticeId, UUID noticeId, Instant savedAt, boolean currentCompany, UUID companyId,
							boolean accessible, NoticeSummary notice, List<Preparation> preparations, boolean hidden) {

		/** hidden 추가 전 호환(숨기지 않음). */
		public SavedItem(UUID savedNoticeId, UUID noticeId, Instant savedAt, boolean currentCompany, UUID companyId,
						 boolean accessible, NoticeSummary notice, List<Preparation> preparations) {
			this(savedNoticeId, noticeId, savedAt, currentCompany, companyId, accessible, notice, preparations, false);
		}
	}

	/**
	 * 저장 목록의 공개 공고 정보(현재 공개 버전 기준). 상태·대표 마감·정정은 공고 목록(7.1)과 같은 규칙이다(SAV-003).
	 *
	 * @param status                 OPEN·CLOSED·CANCELLED·UNKNOWN(공고 목록 status와 같음)
	 * @param statusReason           UNKNOWN 등의 사유. 없으면 null
	 * @param representativeDeadline 대표 마감(입찰 마감). 미확정이면 null
	 * @param corrected              정정 여부
	 * @param currentOrder           현재 공개 버전의 원천 차수(003 source_notice_order 원문)
	 * @param currentVersionFinalizedAt 현재 공개 버전의 확정 시각. 정정 알림이 저장 뒤의 정정인지 가르는 데 쓴다
	 * @param organization           공고 기관(공고 목록과 같음). 없으면 null
	 */
	public record NoticeSummary(String bidNoticeNumber, UUID currentVersionId, String title, boolean cancelled,
								a509.sai42.notice.status.NoticeStatus status,
								a509.sai42.notice.status.NoticeStatusReason statusReason,
								a509.sai42.notice.query.NoticeViews.RepresentativeDeadline representativeDeadline,
								boolean corrected, String currentOrder, Instant currentVersionFinalizedAt, String organization) {

		/** 기관 추가 전 호환(FE 11-12). organization은 null. */
		public NoticeSummary(String bidNoticeNumber, UUID currentVersionId, String title, boolean cancelled,
							 a509.sai42.notice.status.NoticeStatus status,
							 a509.sai42.notice.status.NoticeStatusReason statusReason,
							 a509.sai42.notice.query.NoticeViews.RepresentativeDeadline representativeDeadline,
							 boolean corrected, String currentOrder, Instant currentVersionFinalizedAt) {
			this(bidNoticeNumber, currentVersionId, title, cancelled, status, statusReason, representativeDeadline, corrected,
				currentOrder, currentVersionFinalizedAt, null);
		}

		/** 차수·확정 시각 추가 전 호환. */
		public NoticeSummary(String bidNoticeNumber, UUID currentVersionId, String title, boolean cancelled,
							 a509.sai42.notice.status.NoticeStatus status,
							 a509.sai42.notice.status.NoticeStatusReason statusReason,
							 a509.sai42.notice.query.NoticeViews.RepresentativeDeadline representativeDeadline,
							 boolean corrected) {
			this(bidNoticeNumber, currentVersionId, title, cancelled, status, statusReason, representativeDeadline, corrected,
				null, null);
		}
	}

	/**
	 * 공고 사용자 상태(DTL-008). 저장·준비는 현재 연결 기업 문맥 기준이다.
	 *
	 * @param saved         현재 연결 기업 문맥에서 이 공고를 저장했는지
	 * @param savedNoticeId 그 저장 행 id(저장 안 했으면 null)
	 * @param canSave       지금 새로 저장할 수 있는지(기업에 연결된 일반 회원·관리자)
	 * @param preparations  현재 연결 기업의 이 공고(또는 연결된 신청 단위) 준비. 연결된 일반 회원·관리자가 아니면 빈 배열
	 */
	public record UserState(UUID noticeId, boolean saved, UUID savedNoticeId, Instant savedAt, boolean canSave,
							List<Preparation> preparations) {
	}

	/**
	 * @param opportunityId 준비 대상(공고 또는 신청 단위) id
	 * @param status        IN_PROGRESS·COMPLETED·STOPPED
	 */
	public record Preparation(UUID preparationId, UUID opportunityId, String status, boolean active) {
	}
}
