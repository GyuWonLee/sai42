package a509.sai42.notice.preparation;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 준비·체크리스트 API 요청·응답(API 5.2 PRE-001~008, 4.8 상태 코드).
 */
public final class PreparationViews {

	private PreparationViews() {
	}

	// ---- 요청 ----

	public record StartRequest(UUID noticeId) {
	}

	public record AddItemRequest(String title, String description, Boolean required, String itemType, Instant dueAt) {
	}

	/**
	 * checked·담당자(assigneeUserId, 해제는 unassign: true)는 모든 항목, title·description·required·dueAt은 직접 추가한 항목만.
	 * version = 항목 version.
	 * notApplicable(11-09): PRE-002 기본 항목(defaultItem)만 true/false. true면 필수 개수·완료 판단에서 빠지고(체크 해제 상태),
	 * false면 다시 체크 전 상태. checked와 함께 보낼 수 없다(422), 기본 항목이 아니면 409
	 */
	public record UpdateItemRequest(Boolean checked, String title, String description, Boolean required, Instant dueAt,
									UUID assigneeUserId, Boolean unassign, Long version, Boolean notApplicable) {
	}

	public record ReconfirmRequest(UUID noticeVersionId, Boolean checked, Long version) {
	}

	/** version = 준비 version(체크리스트 lock_version). */
	public record VerificationRequest(UUID noticeVersionId, Boolean noRequiredItemsConfirmed, Long version) {
	}

	// ---- 응답 ----

	/**
	 * PRE-001 준비 시작 응답(7.4).
	 *
	 * @param noticeId       준비 대상(신청 단위가 있으면 그 단위 id, 없으면 공고 id)
	 * @param announcementId 상세 화면 이동용 공고(ANNOUNCEMENT) id(FE 요청 2026-11-06)
	 */
	public record Started(UUID preparationId, boolean created, String status, long lifecycleSeq,
						  String checklistVerificationStatus, int requiredCount, int completedRequiredCount,
						  UUID analyzedNoticeVersionId, UUID noticeId, UUID announcementId) {
	}

	/**
	 * 목록·상세 공통 요약.
	 *
	 * @param noticeStatus           공고 탐색 상태(OPEN·CLOSED·CANCELLED·UNKNOWN, 공고 목록 status와 같음, PRE-006). 공고의 공개 버전이
	 *                               없으면 null. CLOSED여도 준비는 자동 중단되지 않는다
	 * @param noticeStatusReason     UNKNOWN 등의 사유(공고 목록과 같음). 없으면 null
	 * @param representativeDeadline 유효 마감일(공고 목록과 같은 대표 마감 — 입찰 마감, PRE-005·006). 미확정이면 null
	 * @param corrected              공고 정정 여부(공고 목록과 같은 규칙)
	 * @param currentOrder           공고 현재 공개 버전의 원천 차수(003 source_notice_order 원문). 공개 버전이 없으면 null
	 * @param currentVersionFinalizedAt 공고 현재 공개 버전의 확정 시각. 공개 버전이 없으면 null
	 * @param hidden                 조회한 사용자가 이 기업 문맥에서 공고를 숨겼는지(149). 목록 조회에서만 채우고, 그 밖의 응답은 null.
	 *                               알림(BE1)이 숨긴 공고를 빼는 데 쓴다(2026-11-10)
	 * @param organization           공고 기관(공고 목록과 같음, FE 11-12). 공개 버전이 없으면 null
	 */
	/** 준비 삭제 결과(11-16). {@code noticeId}는 준비를 시작한 공고(신청 단위면 그 단위). */
	public record Deleted(UUID preparationId, UUID noticeId) {
	}

	public record Summary(UUID preparationId, UUID noticeId, UUID announcementId, String noticeNo, String title,
						  boolean noticeCancelled, UUID currentNoticeVersionId, String status, String checklistVerificationStatus,
						  int requiredCount, int completedRequiredCount, int reconfirmationCount, Instant startedAt,
						  UUID startedByUserId, Instant closedAt, long lifecycleSeq, long version,
						  a509.sai42.notice.status.NoticeStatus noticeStatus,
						  a509.sai42.notice.status.NoticeStatusReason noticeStatusReason,
						  a509.sai42.notice.query.NoticeViews.RepresentativeDeadline representativeDeadline,
						  boolean corrected, String currentOrder, Instant currentVersionFinalizedAt, Boolean hidden,
						  String organization) {

		/** 기관 추가 전 호환(FE 11-12). organization은 null. */
		public Summary(UUID preparationId, UUID noticeId, UUID announcementId, String noticeNo, String title,
					   boolean noticeCancelled, UUID currentNoticeVersionId, String status, String checklistVerificationStatus,
					   int requiredCount, int completedRequiredCount, int reconfirmationCount, Instant startedAt,
					   UUID startedByUserId, Instant closedAt, long lifecycleSeq, long version,
					   a509.sai42.notice.status.NoticeStatus noticeStatus,
					   a509.sai42.notice.status.NoticeStatusReason noticeStatusReason,
					   a509.sai42.notice.query.NoticeViews.RepresentativeDeadline representativeDeadline,
					   boolean corrected, String currentOrder, Instant currentVersionFinalizedAt, Boolean hidden) {
			this(preparationId, noticeId, announcementId, noticeNo, title, noticeCancelled, currentNoticeVersionId, status,
				checklistVerificationStatus, requiredCount, completedRequiredCount, reconfirmationCount, startedAt,
				startedByUserId, closedAt, lifecycleSeq, version, noticeStatus, noticeStatusReason, representativeDeadline,
				corrected, currentOrder, currentVersionFinalizedAt, hidden, null);
		}

		/** 차수·확정 시각·숨김 추가 전 호환. */
		public Summary(UUID preparationId, UUID noticeId, UUID announcementId, String noticeNo, String title,
					   boolean noticeCancelled, UUID currentNoticeVersionId, String status, String checklistVerificationStatus,
					   int requiredCount, int completedRequiredCount, int reconfirmationCount, Instant startedAt,
					   UUID startedByUserId, Instant closedAt, long lifecycleSeq, long version,
					   a509.sai42.notice.status.NoticeStatus noticeStatus,
					   a509.sai42.notice.status.NoticeStatusReason noticeStatusReason,
					   a509.sai42.notice.query.NoticeViews.RepresentativeDeadline representativeDeadline,
					   boolean corrected) {
			this(preparationId, noticeId, announcementId, noticeNo, title, noticeCancelled, currentNoticeVersionId, status,
				checklistVerificationStatus, requiredCount, completedRequiredCount, reconfirmationCount, startedAt,
				startedByUserId, closedAt, lifecycleSeq, version, noticeStatus, noticeStatusReason, representativeDeadline,
				corrected, null, null, null);
		}

		/** 숨김 여부만 채운 사본. */
		public Summary withHidden(boolean value) {
			return new Summary(preparationId, noticeId, announcementId, noticeNo, title, noticeCancelled, currentNoticeVersionId,
				status, checklistVerificationStatus, requiredCount, completedRequiredCount, reconfirmationCount, startedAt,
				startedByUserId, closedAt, lifecycleSeq, version, noticeStatus, noticeStatusReason, representativeDeadline,
				corrected, currentOrder, currentVersionFinalizedAt, value, organization);
		}
	}

	/**
	 * @param requirementSource 공고 제출 서류 출처: EXTRACTED(공고에서 만든 항목 있음) / NONE_FOUND(공고를 처리했으나 제출 서류 0건) /
	 *                          NOT_EXTRACTED(추출 결과가 아직 없음 — "확인 필요"로 표시, FE 요청 2026-11-06)
	 */
	public record Detail(Summary preparation, List<Item> items, Verification latestVerification, String requirementSource) {
	}

	/**
	 * @param requiredCondition 조건부 필수 서류의 조건 원문(예: "공동수급 시"). 공고 106의 required_condition, 없거나 사용자 항목이면 null.
	 *                          CONDITIONAL(조건 충족 시 필수)과 OPTIONAL(조건부 선택)에만 온다. 어느 쪽인지는 requiredness로 판단한다
	 * @param requiredness      공고 106의 필수 여부 원값(사용자 항목이면 null) — 표시·판단 기준은 이 값:
	 *                          MANDATORY 필수 · OPTIONAL 선택 · CONDITIONAL 조건 충족 시 필수 · UNKNOWN 필수 여부 미확정.
	 *                          required는 호환용이며 MANDATORY·CONDITIONAL일 때만 true(DB 제약)
	 * @param requirednessUnconfirmed true면 공고에서 필수 여부를 아직 확정하지 못한 서류(UNKNOWN) — FE는 "필수 여부 확인 필요"로 표시한다.
	 *                          필수 개수·준비 완료 판단에는 필수로 세지 않는다
	 * @param defaultItem       true면 공고에서 제출 서류를 추출하지 못해 넣은 기본 항목(PRE-002, 키 {@code default:…}, 필수 공고 항목).
	 *                          FE는 "기본 항목 — 원문과 대조해 확인" 안내를 붙인다. 실제 제출 서류가 생기면 재확인 필요로 바뀐다
	 * @param assigneeConnected 담당자가 지금도 이 기업의 연결 회원·관리자인지(11-08). 담당자가 없으면 null. false면 기업을 떠난 회원
	 *                          (일반 회원 제외·탈퇴·관리자 이의제기 연결 종료) → FE는 "담당자 없음(기업을 떠난 회원)"으로 보이고 다시 지정하게 한다.
	 *                          assigneeUserId는 이력으로 그대로 둔다
	 * @param assigneeName      담당자 표시 이름(BE1 공용 표기, BE1 11-12 요청). 담당자가 없으면 null, 탈퇴한 회원은 "탈퇴한 회원".
	 *                          기업을 떠난 회원도 이름은 그대로 주고 assigneeConnected=false로 구분한다
	 * @param notApplicable     기본 항목을 사용자가 "해당 없음"으로 표시함(11-09). true면 required는 그대로지만 필수 개수·완료 판단에서 빠진다.
	 *                          FE는 "해당 없음"으로 보이고 해제할 수 있게 한다
	 */
	public record Item(UUID itemId, String itemKey, String itemType, String title, String description, boolean required,
					   Instant dueAt, String status, boolean checked, String creationSource, UUID submissionRequirementId,
					   UUID assigneeUserId, int displayOrder, long version, List<LinkedDocument> documents,
					   String requiredCondition, String requiredness, boolean requirednessUnconfirmed, boolean defaultItem,
					   Boolean assigneeConnected, boolean notApplicable, String assigneeName) {

		/** 담당자 이름 추가 전 호환(BE1 11-12). assigneeName은 null. */
		public Item(UUID itemId, String itemKey, String itemType, String title, String description, boolean required,
					Instant dueAt, String status, boolean checked, String creationSource, UUID submissionRequirementId,
					UUID assigneeUserId, int displayOrder, long version, List<LinkedDocument> documents,
					String requiredCondition, String requiredness, boolean requirednessUnconfirmed, boolean defaultItem,
					Boolean assigneeConnected, boolean notApplicable) {
			this(itemId, itemKey, itemType, title, description, required, dueAt, status, checked, creationSource,
				submissionRequirementId, assigneeUserId, displayOrder, version, documents, requiredCondition, requiredness,
				requirednessUnconfirmed, defaultItem, assigneeConnected, notApplicable, null);
		}
	}

	/** 내 담당 항목(PRE-004 담당자). */
	public record AssignedItem(UUID preparationId, String preparationStatus, String noticeTitle, Item item) {
	}

	/**
	 * PRE-003B 새로 만든 연결 제안(PROPOSED).
	 *
	 * @param score       0~1(이름 일치 0.7 또는 0.5 + 유형 일치 0.3)
	 * @param reasons     NAME_EXACT / NAME_TOKEN / TYPE
	 * @param rulesVersion 제안 규칙 버전
	 * @param validity    공고 마감일(한국 날짜, 미확정이면 오늘) 기준 인증 유효 상태: VALID / UNKNOWN(새 추천에는 이 둘만 나온다)
	 * @param validUntil  판정에 쓴 인증의 끝나는 날. 없으면 null
	 */
	public record DocumentSuggestion(UUID itemId, UUID documentId, java.math.BigDecimal score, List<String> reasons,
									 String rulesVersion, String validity, java.time.LocalDate validUntil) {
	}

	/**
	 * @param linkStatus PROPOSED(자동 제안, 사용자 확인 전) / CONFIRMED(연결됨)
	 * @param validity   공고 마감일(한국 날짜, 미확정이면 오늘) 기준 인증 유효 상태(PRE-003B 2차):
	 *                   VALID / EXPIRED(만료) / NOT_YET_VALID(시작 전) / UNKNOWN(인증 값 없음). 이미 연결된 서류는 상태만 표시
	 * @param validUntil 판정에 쓴 인증의 끝나는 날. 없으면 null
	 * @param reviewPending true면 관리자 변경으로 새 관리자의 재확인을 기다리는 서류(BE1 보류, 11-08) — "재확인 대기"로 표시.
	 *                      보류 중인 인증 값은 빠지므로 validity는 대개 UNKNOWN. 새 제안에서는 빠진다
	 */
	public record LinkedDocument(UUID documentId, String linkStatus, Instant linkedAt, String validity,
								 java.time.LocalDate validUntil, boolean reviewPending) {
	}

	public record Verification(UUID verificationId, UUID noticeVersionId, Instant verifiedAt, UUID verifiedByUserId,
							   boolean noRequiredItemsConfirmed, int requiredItemCount, String hashSchemaVersion,
							   boolean current) {
	}

	/** 항목 변경 응답: 항목 + 준비 진행 현황(7.6). */
	public record ItemChanged(Item item, Summary preparation) {
	}

	public record Verified(Verification verification, boolean reused, Summary preparation) {
	}
}
