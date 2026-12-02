package a509.sai42.notice.query;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.response.CursorPage;
import a509.sai42.common.response.ErrorBody.FieldErrorDetail;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.notice.query.NoticeQueryRepository.Criteria;
import a509.sai42.notice.query.NoticeQueryRepository.Position;
import a509.sai42.notice.query.NoticeQueryRepository.Row;
import a509.sai42.notice.query.NoticeViews.Amount;
import a509.sai42.notice.query.NoticeViews.ApplicationUnit;
import a509.sai42.notice.query.NoticeViews.Detail;
import a509.sai42.notice.query.NoticeViews.ListItem;
import a509.sai42.notice.query.NoticeViews.RepresentativeDeadline;
import a509.sai42.notice.query.NoticeViews.Schedule;
import a509.sai42.notice.deadline.ScheduleRole;
import a509.sai42.notice.deadline.ScheduleType;
import a509.sai42.notice.version.NoticeCanonicalPayload;
import a509.sai42.notice.status.NoticeStatus;
import a509.sai42.notice.status.NoticeStatusCalculator;
import a509.sai42.notice.status.NoticeStatusResult;
import a509.sai42.notice.status.OpportunityRecordStatus;

/**
 * 전체 공고 목록·공고 기본 상세(API 7.1·7.2). 일반 AI 대화의 공고 검색 도구(6.15)도 같은 메서드를 쓴다.
 *
 * <p><b>권한</b>: ACTIVE 계정이면 모두(가입 승인 대기·관리자 후보·기업 연결 없음 포함) — {@link MembershipQueryService#requireAuthenticated}
 * 의 사용 예 "전체 공고 목록·공고 기본 상세(공개 공고)".</p>
 *
 * <p><b>공개 대상·응답</b>: 공고별 최신 FINALIZED 003이 있는 ANNOUNCEMENT 공고. {@code noticeId}는 ANNOUNCEMENT 002 id다.
 * 취소 공고도 목록·상세에 나오고 status는 CANCELLED다. 없는 공고(신청 단위 id 포함)는 404 RESOURCE_NOT_FOUND, 공고는 있으나
 * FINALIZED 버전이 없으면(DRAFT만) 409 STATE_CONFLICT — DRAFT로 대체하지 않는다(BE3 11-05 동의, 7.2에 명시).</p>
 *
 * <p><b>신청 단위</b>: 분석·저장·준비는 APPLICATION_UNIT 기준(ERD 101·107·115·135·137)이라, 상세는 이 공고에 연결된 신청 단위
 * ({@code applicationUnits})를 그대로 돌려준다. 없거나 여러 개여도 임의로 만들거나 첫 번째를 고르지 않는다. 분석·준비 요청에는
 * 사용자가 고른 신청 단위 id를 쓴다. BE2는 FINALIZED 공고마다 신청 단위를 1건 이상 만들므로({@code ApplicationUnitWriter})
 * 정상 데이터에서는 빈 배열이 아니다. 단위 제목은 공고 제목과 같아 분류 번호·DEFAULT 여부로 구분한다.</p>
 *
 * <p><b>status</b>: 7.1 우선순위 표(CANCELLED → UNKNOWN/DEADLINE_UNDETERMINED → OPEN/CLOSED). 대표 마감은 BE2 잠정 정책
 * {@code notice-deadline/v1}(입찰 마감 bidClseDt 하나를 필수 마감으로 봄, 응답 type BID_CLOSE·provisional = false)로 123에서 만든다. 입찰 마감이
 * 없거나 원문을 해석하지 못했으면 미확정(UNKNOWN)이며, canonical v1로 만든 이전 버전도 123 행이 없어 UNKNOWN이다.
 * UNKNOWN을 숨기거나 치환하지 않는다. 3.12 정책이 합의되면 deadlines CTE와 123 필수 판정만 바꾼다.</p>
 *
 * <p><b>schedules·originalUrl</b>(2026-11-05): schedules = 123 일정(입찰서 제출 시작·입찰 마감·개찰, 원문과 해석 상태 포함),
 * originalUrl = canonical v2 {@code link/NOTICE_DETAIL}(원천 bidNtceDtlUrl, http(s)만).</p>
 *
 * <p><b>기관·추정금액</b>(2026-11-04 연결, 선택 기준은 확인 요청): 기관 = 024 NOTICE_AGENCY의 이 공고 원문 이름(수요기관으로 대체하지
 * 않음), 추정금액 = 025 ESTIMATED_PRICE(배정예산·VAT로 대체하지 않음). 저장 행이 없으면 null.</p>
 *
 * <p><b>아직 연결되지 않은 항목</b>(명세의 null/빈 값 계약, 임의 기본값 없음): 정정 여부 — 정정 판정 계약 전;
 * oneLineSummary는 {@link NoticeOneLineSummaryReader}(162, 현재 채택 OVERVIEW의 AI_DRAFT 한 줄 요약); basicSummary는 {@link NoticeBasicSummaryReader}(채택된 핵심 과업·원문 계약/입찰 방식, purpose는 null); jointContract — 041 원문의 공동수급 원천 값(2026-11-06, {@link NoticeJointContractReader});
 * (restrictions는 2026-11-05부터 {@link #restrictions} — 020·028~030 연결됨)
 * industry·scope 필터는 2026-11-06부터 124 분류(NTC-002 v1)로 거른다. 분류되지 않은 공고는 지정 시 결과에서 빠진다.</p>
 */
@Service
public class NoticeQueryService {

	public static final int DEFAULT_SIZE = 20;
	public static final int MAX_SIZE = 100;
	/** 날짜 경계는 Asia/Seoul 기준(API 3.1). */
	public static final ZoneId DATE_ZONE = ZoneId.of("Asia/Seoul");
	private static final NoticeSort DEFAULT_SORT = NoticeSort.PUBLISHED_DESC;

	private final MembershipQueryService memberships;
	private final NoticeQueryRepository repository;
	private final Clock clock;
	private final NoticeJointContractReader jointContracts;
	private final NoticeBidInfoReader bidInfos;
	private final NoticeBasicSummaryReader basicSummaries;
	private final NoticeOneLineSummaryReader oneLineSummaries;

	/** bidInfo 추가 전 생성자 호환(다른 담당 테스트가 직접 만든다). bidInfo는 {@code available: false}로 나간다. */
	public NoticeQueryService(MembershipQueryService memberships, NoticeQueryRepository repository, Clock clock,
		NoticeJointContractReader jointContracts) {
		this(memberships, repository, clock, jointContracts, null);
	}

	/** basicSummary 추가 전 생성자 호환(다른 담당 테스트가 직접 만든다). basicSummary는 null로 나간다. */
	public NoticeQueryService(MembershipQueryService memberships, NoticeQueryRepository repository, Clock clock,
		NoticeJointContractReader jointContracts, NoticeBidInfoReader bidInfos) {
		this(memberships, repository, clock, jointContracts, bidInfos, null);
	}

	/** oneLineSummary 추가 전 생성자 호환(다른 담당 테스트가 직접 만든다). oneLineSummary는 null로 나간다. */
	public NoticeQueryService(MembershipQueryService memberships, NoticeQueryRepository repository, Clock clock,
		NoticeJointContractReader jointContracts, NoticeBidInfoReader bidInfos, NoticeBasicSummaryReader basicSummaries) {
		this(memberships, repository, clock, jointContracts, bidInfos, basicSummaries, null);
	}

	@org.springframework.beans.factory.annotation.Autowired
	public NoticeQueryService(MembershipQueryService memberships, NoticeQueryRepository repository, Clock clock,
		NoticeJointContractReader jointContracts, NoticeBidInfoReader bidInfos, NoticeBasicSummaryReader basicSummaries,
		NoticeOneLineSummaryReader oneLineSummaries) {
		this.basicSummaries = basicSummaries;
		this.oneLineSummaries = oneLineSummaries;
		this.memberships = memberships;
		this.repository = repository;
		this.clock = clock;
		this.jointContracts = jointContracts;
		this.bidInfos = bidInfos;
	}

	@Transactional(readOnly = true)
	public CursorPage<ListItem> list(UUID userId, ListQuery query) {
		Objects.requireNonNull(query, "query");
		memberships.requireAuthenticated(userId);
		query.rejectUnsupportedFilters();
		List<String> industries = query.industries().stream().distinct().toList();
		List<String> unknown = repository.unknownTechFieldCodes(industries);
		if (!unknown.isEmpty()) {
			throw validation("industry", "TECH 관심 분야 코드가 아닙니다: " + String.join(", ", unknown));
		}
		NoticeSort sort = query.sort() == null ? DEFAULT_SORT : query.sort();
		Position after = decodeCursor(query.cursor(), sort);
		Instant now = clock.instant();
		Criteria criteria = new Criteria(blankToNull(query.keyword()), query.statuses(), dayStart(query.deadlineFrom()),
			dayStart(query.deadlineTo() == null ? null : query.deadlineTo().plusDays(1)), sort, after,
			query.regions().stream().distinct().toList(), query.scopes().stream().distinct().toList(), industries);
		List<Row> fetched = repository.findList(criteria, now, query.size() + 1);
		boolean hasNext = fetched.size() > query.size();
		List<Row> page = hasNext ? fetched.subList(0, query.size()) : fetched;
		List<ListItem> items = new ArrayList<>(page.size());
		Map<UUID, NoticeViews.ServiceScope> scopes = repository.findServiceScopes(
			page.stream().map(Row::revisionId).toList());
		Map<UUID, NoticeViews.OneLineSummary> summaries = oneLineSummaries == null ? Map.of()
			: oneLineSummaries.read(page.stream().map(Row::revisionId).toList());
		UserFlags flags = userFlags(userId, page);
		for (Row row : page) {
			ListItem item = item(row, now, scopes.get(row.revisionId()), summaries.get(row.revisionId()));
			items.add(item.withUser(flags.unread(row), flags.saved(row)));
		}
		String nextCursor = hasNext ? encodeCursor(sort, page.getLast()) : null;
		return new CursorPage<>(items, nextCursor, hasNext);
	}

	/**
	 * @throws BusinessException 404 없는 공고(또는 신청 단위 등 ANNOUNCEMENT가 아닌 id), 409 FINALIZED 버전 없음
	 */
	@Transactional(readOnly = true)
	public Detail get(UUID userId, UUID noticeId) {
		Objects.requireNonNull(noticeId, "noticeId");
		memberships.requireAuthenticated(userId);
		Instant now = clock.instant();
		Optional<Row> current = repository.findCurrent(noticeId, now);
		if (current.isEmpty()) {
			if (!repository.existsAnnouncement(noticeId)) {
				throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);
			}
			throw new BusinessException(CommonErrorCode.STATE_CONFLICT, "아직 공개된 공고 버전이 없습니다.");
		}
		return detail(current.get(), now);
	}

	private ListItem item(Row row, Instant now, NoticeViews.ServiceScope serviceScope, NoticeViews.OneLineSummary summary) {
		NoticeStatusResult status = status(row, now);
		return new ListItem(row.noticeId(), row.noticeNo(), row.revisionId(), row.sourceNoticeOrder(), row.title(),
			row.organization(), status.status(), status.statusReason(), representativeDeadline(row), amount(row), row.corrected(),
			summary, serviceScope, row.publishedAt(), null, null);
	}

	/**
	 * 목록 페이지의 안 읽음·저장 여부(FE 11-12: 공고마다 따로 부르지 않게). 공고별 조회와 같은 기업 문맥 규칙이다.
	 * <ul>
	 *   <li>안 읽음: 읽음 상태 API와 같은 기업(연결 회원·관리자 후보). 그 기업 문맥에서 마지막으로 연 버전 번호가 현재 공개 버전보다 작거나 없으면 true</li>
	 *   <li>저장: 저장 상태 API와 같은 기업(연결 회원). 이 사용자의 그 기업 문맥 활성 저장이 있으면 true</li>
	 *   <li>해당 기업이 없으면 null(알 수 없음)</li>
	 * </ul>
	 */
	private UserFlags userFlags(UUID userId, List<Row> page) {
		if (page.isEmpty() || userId == null) {
			return UserFlags.NONE;
		}
		Optional<a509.sai42.company.api.CurrentMembership> membership = memberships.findCurrentMembership(userId);
		UUID readCompany = membership.filter(m -> m.isConnectedMember()
				|| m.companyRole() == a509.sai42.company.api.CompanyRole.ADMIN_CANDIDATE)
			.map(a509.sai42.company.api.CurrentMembership::companyId).orElse(null);
		UUID saveCompany = membership.filter(a509.sai42.company.api.CurrentMembership::isConnectedMember)
			.map(a509.sai42.company.api.CurrentMembership::companyId).orElse(null);
		List<UUID> ids = page.stream().map(Row::noticeId).toList();
		return new UserFlags(readCompany == null ? null : repository.findLastSeenRevisions(userId, readCompany, ids),
			saveCompany == null ? null : repository.findSavedNotices(userId, saveCompany, ids));
	}

	private record UserFlags(Map<UUID, Long> lastSeen, java.util.Set<UUID> saved) {
		static final UserFlags NONE = new UserFlags(null, null);

		Boolean unread(Row row) {
			if (lastSeen == null) {
				return null;
			}
			Long seen = lastSeen.get(row.noticeId());
			return seen == null || row.revisionNo() > seen;
		}

		Boolean saved(Row row) {
			return saved == null ? null : saved.contains(row.noticeId());
		}
	}

	private Detail detail(Row row, Instant now) {
		NoticeStatusResult status = status(row, now);
		List<ApplicationUnit> units = repository.findApplicationUnits(row.noticeId()).stream()
			.map(u -> new ApplicationUnit(u.id(), u.revisionId(), u.sourceNoticeOrder(), u.sourceUnitKey(), u.title(),
				"CANCELLED".equals(u.recordStatus()),
				a509.sai42.notice.version.ApplicationUnitWriter.classificationNo(u.sourceUnitKey()),
				a509.sai42.notice.version.ApplicationUnitWriter.DEFAULT_UNIT_KEY.equals(u.sourceUnitKey())))
			.toList();
		List<Object> schedules = repository.findSchedules(row.revisionId()).stream()
			.map(s -> (Object) new Schedule(s.itemId(), ScheduleType.valueOf(s.scheduleType()), role(s.itemId()),
				s.sourceField(), s.startsAt(), s.endsAt(), s.required(), s.raw(), s.interpretationStatus()))
			.toList();
		java.util.Map<String, Object> bidInfo = bidInfos == null ? java.util.Map.of("available", false)
			: bidInfos.read(row.revisionId());
		return new Detail(row.noticeId(), row.noticeNo(), row.revisionId(), row.sourceNoticeOrder(), row.title(),
			row.organization(), status.status(), status.statusReason(),
			oneLineSummaries == null ? null : oneLineSummaries.read(row.revisionId()),
			basicSummaries == null ? null : basicSummaries.read(row.revisionId(), bidInfo), amount(row),
			baseAmounts(row.revisionId()), representativeDeadline(row),
			schedules, restrictions(row.revisionId()), jointContracts.read(row.revisionId()),
			bidInfo, originalUrl(repository.findOriginalUrl(row.revisionId())),
			units, row.updatedAt(), repository.findServiceScope(row.revisionId()).orElse(null));
	}

	/** 7.2 baseAmounts: 017 기초금액(분류 번호 순). 금액이 정수가 아니면 amount null, 원문은 raw. 예비가격 범위는 둘 다 없으면 null. */
	List<NoticeViews.BaseAmount> baseAmounts(UUID revisionId) {
		return repository.findBaseAmounts(revisionId).stream().map(r -> {
			NoticeViews.Amount amount = null;
			if (r.amount() != null) {
				try {
					amount = new NoticeViews.Amount(r.amount().longValueExact(), r.currency());
				} catch (ArithmeticException e) {
					amount = null;
				}
			}
			NoticeViews.ReservePriceRange range = r.rateMin() == null && r.rateMax() == null ? null
				: new NoticeViews.ReservePriceRange(strip(r.rateMin()), strip(r.rateMax()));
			return new NoticeViews.BaseAmount(r.classificationNo(), amount, r.raw(), r.openedAt(), range);
		}).toList();
	}

	private static BigDecimal strip(BigDecimal value) {
		return value == null ? null : value.stripTrailingZeros();
	}

	/** 7.2 restrictions: 면허 제한 그룹(lmtGrpNo별, 그룹 안 OR) + 참가 가능 지역 그룹(지역끼리 OR). 그룹끼리는 AND. */
	List<Object> restrictions(java.util.UUID revisionId) {
		java.util.Map<String, List<NoticeQueryRepository.LicenseRow>> groups = new java.util.LinkedHashMap<>();
		for (NoticeQueryRepository.LicenseRow row : repository.findLicenseLimits(revisionId)) {
			groups.computeIfAbsent(row.groupNo(), k -> new ArrayList<>()).add(row);
		}
		List<Object> result = new ArrayList<>();
		groups.forEach((groupNo, rows) -> {
			List<NoticeViews.RestrictionItem> items = rows.stream().filter(r -> r.raw() != null)
				.map(r -> new NoticeViews.RestrictionItem(r.limitNo(), r.industryName(), r.industryCode(), r.raw(),
					r.parseStatus()))
				.toList();
			boolean review = rows.getFirst().reviewRequired()
				|| items.stream().anyMatch(i -> !"SUCCEEDED".equals(i.parseStatus()));
			result.add(new NoticeViews.Restriction("LICENSE", "license/" + groupNo, rows.getFirst().logicalOperator(),
				review, a509.sai42.notice.basic.NoticeRestrictionWriter.LICENSE_OPERATION, items));
		});
		List<String> regions = repository.findRegionLimits(revisionId);
		if (!regions.isEmpty()) {
			result.add(new NoticeViews.Restriction("REGION", "region", "OR", false,
				a509.sai42.notice.basic.NoticeRestrictionWriter.REGION_OPERATION,
				regions.stream().map(name -> new NoticeViews.RestrictionItem(null, name, null, name, "SUCCEEDED")).toList()));
		}
		return result;
	}

	/** 대표 마감 v1 후보 범위: 입찰 마감만 후보, 시작·개찰은 참고 일정(필수 여부 미확정 후보와 구분). */
	static ScheduleRole role(String itemId) {
		return NoticeCanonicalPayload.SCHEDULE_BID_CLOSE.equals(itemId) ? ScheduleRole.DEADLINE_CANDIDATE
			: ScheduleRole.NON_CANDIDATE;
	}

	/** http(s) 원문 링크만 돌려준다(다른 형식은 링크로 쓰지 않고 null). 값은 원문 그대로다. */
	static String originalUrl(String raw) {
		if (raw == null) {
			return null;
		}
		String text = raw.strip();
		return text.startsWith("https://") || text.startsWith("http://") ? text : null;
	}

	// SQL이 필터용으로 계산한 상태와 Java 계산기의 결과가 같은지 대조한다(규칙이 갈라지면 바로 드러나게)
	static NoticeStatusResult status(Row row, Instant now) {
		NoticeStatusResult result = NoticeStatusCalculator.calculate(OpportunityRecordStatus.valueOf(row.recordStatus()),
			Optional.ofNullable(row.effectiveDeadline()), now);
		if (result.status() != row.apiStatus()) {
			throw new IllegalStateException("목록 SQL 상태와 계산기 상태가 다릅니다: " + row.noticeId());
		}
		return result;
	}

	/**
	 * 대표 마감 v1(notice-deadline/v1): 입찰 마감(type {@link ScheduleType#BID_CLOSE}, FE 11-12 — 전에는 APPLICATION으로 내보내 "신청 마감"으로
	 * 보였다). 원천이 공고한 입찰 마감을 그대로 쓰므로 {@code provisional = false}(11-12 BE2 결정, 전에는 정책 확정 전이라 모두 true로
	 * 내보내 모든 공고에 "잠정"이 붙었다). 미확정이면 null.
	 */
	static RepresentativeDeadline representativeDeadline(Row row) {
		return row.effectiveDeadline() == null ? null
			: new RepresentativeDeadline(ScheduleType.BID_CLOSE, row.effectiveDeadline(), false);
	}

	/**
	 * 추정금액 = 025 ESTIMATED_PRICE. 정수만 응답한다(소수·long 범위 밖은 반올림하지 않고 null, 금액이 없으면 0이 아니라 null).
	 * 통화는 025 저장값이고, 저장값이 비어 있으면 나라장터(G2B) 출처만 응답에서 KRW다(목록 SQL에서 정함). 나라장터는 원화로만
	 * 공고하므로 추정이 아니라 원천 규칙이다(BE3 11-12 합의, FE 요청). 저장 값은 NULL 그대로이고 그 밖의 출처는 null.
	 */
	static Amount amount(Row row) {
		BigDecimal amount = row.amount();
		if (amount == null) {
			return null;
		}
		long value;
		try {
			value = amount.longValueExact();
		} catch (ArithmeticException e) {
			return null;
		}
		return new Amount(value, row.amountCurrency());
	}

	private static Instant dayStart(LocalDate date) {
		return date == null ? null : date.atStartOfDay(DATE_ZONE).toInstant();
	}

	private static String blankToNull(String text) {
		return text == null || text.isBlank() ? null : text.strip();
	}

	// cursor = base64url("정렬|정렬키값|공고id"). 정렬이 요청과 다르면 거절한다
	private static String encodeCursor(NoticeSort sort, Row last) {
		String value = last.sortValue(sort);
		return Base64.getUrlEncoder().withoutPadding().encodeToString(
			(sort.name() + "|" + (value == null ? "" : value) + "|" + last.noticeId()).getBytes(StandardCharsets.UTF_8));
	}

	private static Position decodeCursor(String cursor, NoticeSort sort) {
		if (cursor == null || cursor.isBlank()) {
			return null;
		}
		try {
			String[] parts = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split("\\|", -1);
			if (parts.length != 3 || !sort.name().equals(parts[0])) {
				throw new IllegalArgumentException(cursor);
			}
			String value = parts[1].isEmpty() ? null : parts[1];
			if (value != null) {
				if (sort == NoticeSort.AMOUNT_DESC) {
					new BigDecimal(value);
				} else {
					Instant.parse(value);
				}
			}
			return new Position(value, UUID.fromString(parts[2]));
		} catch (IllegalArgumentException | DateTimeParseException e) {
			throw validation("cursor", "올바르지 않은 cursor입니다.");
		}
	}

	private static BusinessException validation(String field, String message) {
		return new BusinessException(CommonErrorCode.VALIDATION_ERROR, CommonErrorCode.VALIDATION_ERROR.message(),
			List.of(new FieldErrorDetail(field, message)));
	}

	/**
	 * 7.1 조회 조건.
	 *
	 * @param statuses     비어 있으면 전체(UNKNOWN 포함)
	 * @param industries   TECH 관심 분야 코드(059 그룹·세부, 그 밖의 값 422). 124 분류가 하나라도 맞는 공고만(그룹↔세부 매칭은 추천과 같음)
	 * @param regions      참가 가능 지역 시·도 정식 명칭({@link NoticeRegions}, 그 밖의 값 422)
	 * @param scopes       서비스 범위(124 scope_status). 지정하면 분류되지 않은 공고는 빠진다
	 * @param deadlineFrom 대표 마감 시작일(Asia/Seoul, 포함)
	 * @param deadlineTo   대표 마감 종료일(Asia/Seoul, 포함)
	 */
	public record ListQuery(String keyword, Set<NoticeStatus> statuses, List<String> industries, List<String> regions,
							List<NoticeScope> scopes, LocalDate deadlineFrom, LocalDate deadlineTo, NoticeSort sort,
							String cursor, int size) {

		public ListQuery {
			statuses = statuses == null ? Set.of() : Set.copyOf(statuses);
			industries = industries == null ? List.of() : List.copyOf(industries);
			regions = regions == null ? List.of() : List.copyOf(regions);
			scopes = scopes == null ? List.of() : List.copyOf(scopes);
			if (size < 1 || size > MAX_SIZE) {
				throw validation("size", "size는 1~" + MAX_SIZE + "입니다.");
			}
			if (deadlineFrom != null && deadlineTo != null && deadlineFrom.isAfter(deadlineTo)) {
				throw validation("deadlineTo", "deadlineTo는 deadlineFrom보다 이르면 안 됩니다.");
			}
		}

		public static ListQuery of(String keyword, Set<NoticeStatus> statuses, NoticeSort sort, String cursor, int size) {
			return new ListQuery(keyword, statuses, List.of(), List.of(), List.of(), null, null, sort, cursor, size);
		}

		void rejectUnsupportedFilters() {
			List<FieldErrorDetail> errors = new ArrayList<>();
			for (String region : regions) {
				if (!NoticeRegions.isSupported(region)) {
					errors.add(new FieldErrorDetail("region", "시·도 정식 명칭이 아닙니다: " + region));
				}
			}
			if (!errors.isEmpty()) {
				throw new BusinessException(CommonErrorCode.VALIDATION_ERROR, CommonErrorCode.VALIDATION_ERROR.message(),
					errors);
			}
		}

		/** 모든 상태 값(필터 미지정과 같은 결과). */
		public static Set<NoticeStatus> allStatuses() {
			return EnumSet.allOf(NoticeStatus.class);
		}
	}
}
