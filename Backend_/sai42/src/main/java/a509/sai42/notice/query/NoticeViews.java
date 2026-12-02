package a509.sai42.notice.query;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import a509.sai42.notice.deadline.ScheduleRole;
import a509.sai42.notice.deadline.ScheduleType;
import a509.sai42.notice.status.NoticeStatus;
import a509.sai42.notice.status.NoticeStatusReason;

/**
 * 공고 목록·기본 상세 응답(API 7.1·7.2). 아직 원천·계약이 없는 항목은 명세의 null/빈 값 계약을 따른다
 * (임의 기본값 없음). 각 항목의 출처·미연결 사유는 {@link NoticeQueryService} 설명 참조.
 */
public final class NoticeViews {

	private NoticeViews() {
	}

	/**
	 * 7.1 목록 항목.
	 *
	 * @param currentVersionId       현재 공개 버전(최신 FINALIZED 003) id. 공고 ID와 구분한다
	 * @param currentOrder           원천 차수(003 source_notice_order 원문)
	 * @param organization           기관. 024 NOTICE_AGENCY의 이 공고 원문 이름(수요기관으로 대체하지 않음). 저장 행이 없으면 null
	 * @param representativeDeadline 대표 마감. 후보·필수 판정 정책(3.12) 합의 전이라 null(미확정)
	 * @param amount                 추정금액. 025 ESTIMATED_PRICE(배정예산·VAT로 대체하지 않음). 행이 없거나 정수가 아니면 null.
	 *                               통화가 저장돼 있지 않으면 currency null
	 * @param corrected              정정 여부 v1: 공개 버전이 2개 이상이거나 현재 차수가 000이 아니면 true
	 * @param oneLineSummary         미생성·미채택이면 null(3.12)
	 * @param serviceScope           서비스 범위 분류(상세와 같은 값, NTC-008 "분야 분류 전"·범위 표시). 분류 전이면 null
	 * @param publishedAt            현재 공개 버전의 게시일(003 notice_published_at, 게시일순 정렬 기준). 채워지지 않은 옛 버전은 null
	 * @param unread                 현재 기업 문맥에서 현재 공개 버전을 아직 열지 않았으면 true(읽음 상태 API와 같은 규칙). 기업 문맥이 없으면 null
	 * @param saved                  현재 연결 기업 문맥에서 이 사용자가 저장했으면 true(저장 상태 API와 같은 규칙). 연결 기업이 없으면 null
	 */
	public record ListItem(UUID noticeId, String bidNoticeNumber, UUID currentVersionId, String currentOrder,
						   String title, String organization, NoticeStatus status, NoticeStatusReason statusReason,
						   RepresentativeDeadline representativeDeadline, Amount amount, Boolean corrected,
						   OneLineSummary oneLineSummary, ServiceScope serviceScope, Instant publishedAt, Boolean unread,
						   Boolean saved) {

		/** 게시일·안 읽음·저장 추가 전 호환(FE 11-12). 세 칸은 null. */
		public ListItem(UUID noticeId, String bidNoticeNumber, UUID currentVersionId, String currentOrder,
						String title, String organization, NoticeStatus status, NoticeStatusReason statusReason,
						RepresentativeDeadline representativeDeadline, Amount amount, Boolean corrected,
						OneLineSummary oneLineSummary, ServiceScope serviceScope) {
			this(noticeId, bidNoticeNumber, currentVersionId, currentOrder, title, organization, status, statusReason,
				representativeDeadline, amount, corrected, oneLineSummary, serviceScope, null, null, null);
		}

		/** 사용자별 칸만 채운 사본. */
		public ListItem withUser(Boolean unreadValue, Boolean savedValue) {
			return new ListItem(noticeId, bidNoticeNumber, currentVersionId, currentOrder, title, organization, status,
				statusReason, representativeDeadline, amount, corrected, oneLineSummary, serviceScope, publishedAt, unreadValue,
				savedValue);
		}
	}

	/**
	 * 7.2 기본 상세. {@code basicSummary}(011·AI 추출)·{@code jointContract}는 041 원문의 공동수급 원천 값(원문 없으면 available false).
	 * {@code schedules}(123)·{@code restrictions}(020·028~030)·{@code baseAmounts}(017)·{@code originalUrl}(canonical v2)은 연결됨.
	 *
	 * @param noticeId         ANNOUNCEMENT 002 id. 분석·저장·준비 요청에 그대로 쓰지 않는다(그쪽은 신청 단위 id)
	 * @param applicationUnits 이 공고에 연결된 신청 단위(FINALIZED 버전이 있는 것만). 없거나 여러 개여도 그대로 돌려주고 임의로 만들거나
	 *                         고르지 않는다. 빈 배열이면 분석·준비를 요청할 대상이 없다
	 * @param serviceScope     서비스 범위 분류(NTC-002·NTC-008 제외 사유 표시). 현재 공개 버전이 아직 분류되지 않았으면 null
	 * @param bidInfo          공고 게시일·계약 방법·낙찰자 결정 방법·입찰 방식 원천 값({@link NoticeBidInfoReader}, FE 11-10 요청 8·9번)
	 */
	public record Detail(UUID noticeId, String bidNoticeNumber, UUID currentVersionId, String currentOrder,
						 String title, String organization, NoticeStatus status, NoticeStatusReason statusReason,
						 OneLineSummary oneLineSummary, Map<String, Object> basicSummary, Amount amount,
						 List<BaseAmount> baseAmounts,
						 RepresentativeDeadline representativeDeadline, List<Object> schedules,
						 List<Object> restrictions, Map<String, Object> jointContract, Map<String, Object> bidInfo,
						 String originalUrl,
						 List<ApplicationUnit> applicationUnits, Instant updatedAt, ServiceScope serviceScope) {

		public Detail {
			baseAmounts = baseAmounts == null ? List.of() : List.copyOf(baseAmounts);
		}
	}

	/**
	 * 서비스 범위 분류(124 {@code opportunity_classifications}, NTC-002 규칙 기반 v1). 추천 제외 공고도 전체 공고에서 조회되며
	 * 상세에서 이 값으로 제외 사유를 보여 준다(NTC-008). 추천 자체의 제외 사유(자격 등)는 BE3 분석 상세에서 본다.
	 *
	 * @param status             IN_SERVICE_SCOPE(서비스 범위) / OUT_OF_SERVICE_SCOPE(범위 밖 — 추천 대상 아님) /
	 *                           REVIEW_REQUIRED(경계 사례 — 내부 검토 대상)
	 * @param reason             분류 사유(화면에 그대로 보여 줄 수 있는 문장, 예: "정보화·AI 관련 단어 없음")
	 * @param businessFieldCodes 관심 분야 코드(코드표 v1). 범위 밖이면 빈 배열
	 * @param rulesVersion       분류 규칙 버전
	 */
	public record ServiceScope(String status, String reason, List<String> businessFieldCodes, String rulesVersion) {

		public ServiceScope {
			businessFieldCodes = businessFieldCodes == null ? List.of() : List.copyOf(businessFieldCodes);
		}
	}

	/**
	 * 7.2 기초금액(2026-11-05, 017 — 기초금액 조건 조회 원문 기준). 입찰 분류마다 하나. 추정가격({@code amount})과 다른 값이며 서로
	 * 대체하지 않는다.
	 *
	 * @param classificationNo 원천 입찰 분류 번호({@code bidClsfcNo})
	 * @param amount           기초금액. 원문이 정수 금액이 아니면 null(원문은 {@code raw})
	 * @param raw              원천 {@code bssamt} 그대로
	 * @param openedAt         기초금액 공개 시각({@code bssamtOpenDt})
	 * @param reservePriceRange 예비가격 범위 비율(원천 % 값 그대로, 예: -3·+3). 원천에 없으면 null
	 */
	public record BaseAmount(String classificationNo, Amount amount, String raw, Instant openedAt,
							 ReservePriceRange reservePriceRange) {
	}

	/** @param minRate 시작 비율(%), @param maxRate 끝 비율(%) — 원천 값 그대로(부호 포함) */
	public record ReservePriceRange(java.math.BigDecimal minRate, java.math.BigDecimal maxRate) {
	}

	/**
	 * 공고에 연결된 신청 단위(ERD 002 APPLICATION_UNIT, 4.3 v_opportunity_application_units).
	 *
	 * @param applicationUnitId 신청 단위 002 id — 분석·저장·준비 요청에 쓰는 id
	 * @param currentVersionId  신청 단위의 최신 FINALIZED 003 id
	 * @param currentOrder      그 버전의 원천 차수 원문
	 * @param sourceUnitKey     원천 단위 키(002 source_unit_key) 원문
	 * @param title             그 버전의 제목 원문
	 * @param cancelled         신청 단위가 공식 취소(002 CANCELLED)됐는지. 취소 단위의 신규 준비·온디맨드 분석은 기존 계약대로 차단
	 * @param bidClassificationNo 입찰 분류 번호(단위 키 {@code CLS:{번호}}의 번호, 8.1 카드와 같은 칸 이름). DEFAULT 단위면 null.
	 *                          단위 제목이 공고 제목과 같아 이 값으로 단위를 구분한다(BE3 11-13 요청)
	 * @param defaultUnit       분류 번호가 없어 만든 DEFAULT 단위인지(단위 키 {@code DEFAULT})
	 */
	public record ApplicationUnit(UUID applicationUnitId, UUID currentVersionId, String currentOrder, String sourceUnitKey,
								  String title, boolean cancelled, String bidClassificationNo, boolean defaultUnit) {
	}

	/** 3.12 대표 마감(일정 종류·시각·잠정 여부). */
	public record RepresentativeDeadline(ScheduleType type, Instant at, boolean provisional) {
	}

	/**
	 * 7.2 일정 한 건(ERD 123). 원문({@code raw})을 함께 주고, 해석 실패({@code interpretationStatus FAILED})면 시각은 null이다.
	 *
	 * @param itemId      {@code schedule/BID_BEGIN}(입찰서 제출 시작)·{@code schedule/BID_CLOSE}(입찰 마감)·{@code schedule/OPENING}(개찰)·
	 *                    {@code schedule/BID_QUALIFICATION_REGISTRATION}(입찰참가자격 등록 마감)
	 * @param sourceField 원천 필드명(bidBeginDt·bidClseDt·opengDt·bidQlfctRgstDt)
	 * @param role        대표 마감 후보 분류. 입찰 마감만 DEADLINE_CANDIDATE, 시작·개찰은 NON_CANDIDATE(참고 일정 — 필수 여부
	 *                    미확정 후보와 다르며 대표 마감 계산·UNKNOWN 판정에 쓰지 않는다)
	 * @param required    필수 마감 여부. 대표 마감 v1에서 입찰 마감만 true, 참고 일정은 판정하지 않아 null
	 */
	public record Schedule(String itemId, ScheduleType type, ScheduleRole role, String sourceField, Instant startsAt,
						   Instant endsAt, Boolean required, String raw, String interpretationStatus) {
	}

	/**
	 * 7.2 제한 조건 그룹 하나(2026-11-05). 그룹 안은 {@code operatorWithinGroup}(OR)으로, 그룹끼리는 AND로 결합한다(API 명세
	 * "그룹 내 OR, 그룹 간 AND"). 나라장터 조건 조회 API 원문 기준이며 자격 충족 여부를 판정하지 않는다.
	 *
	 * @param type           LICENSE(면허·업종 제한)·REGION(참가 가능 지역)
	 * @param groupId        LICENSE는 {@code license/{lmtGrpNo}}, REGION은 {@code region}
	 * @param reviewRequired 그룹 번호가 없거나 원문을 나누지 못한 항목이 있어 결합을 확정할 수 없으면 true
	 * @param apiOperation   원천 조회 오퍼레이션
	 */
	public record Restriction(String type, String groupId, String operatorWithinGroup, boolean reviewRequired,
							  String apiOperation, List<RestrictionItem> items) {

		public Restriction {
			items = List.copyOf(items);
		}
	}

	/**
	 * 그룹 안 항목 하나. LICENSE는 허용 업종 하나다: 면허 제한 항목({@code lmtSno})의 제한 업종({@code lcnsLmtNm})과 그 항목의
	 * 허용 업종 목록({@code permsnIndstrytyList}) 각각이 한 항목이며, 모두 그룹 안 OR로 결합한다.
	 *
	 * @param limitNo     LICENSE: 원천 제한 순번({@code lmtSno}, 같은 순번의 항목은 한 제한 항목에서 나옴). REGION: null
	 * @param name        업종명·지역명(원문을 나누지 못하면 null)
	 * @param code        업종 코드(지역은 원천에 코드가 없어 null)
	 * @param raw         원천 문자열 그대로
	 * @param parseStatus SUCCEEDED·FAILED
	 */
	public record RestrictionItem(String limitNo, String name, String code, String raw, String parseStatus) {
	}

	/** 3.1 금액(정수 + 통화). currency는 025 저장값 그대로이며 원천이 통화를 주지 않았으면 null(KRW로 채우지 않음). */
	public record Amount(long value, String currency) {
	}

	/** 3.12 협의안 구조 {summaryId, noticeVersionId, text}. 채택 요약이 없으면 응답은 null. */
	public record OneLineSummary(UUID summaryId, UUID noticeVersionId, String text) {
	}
}
