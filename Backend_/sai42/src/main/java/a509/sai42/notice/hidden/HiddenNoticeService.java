package a509.sai42.notice.hidden;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.response.CursorPage;
import a509.sai42.common.response.ErrorBody.FieldErrorDetail;
import a509.sai42.company.api.CurrentMembership;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.notice.hidden.HiddenNoticeRepository.ListRow;
import a509.sai42.notice.hidden.HiddenNoticeViews.Hidden;
import a509.sai42.notice.hidden.HiddenNoticeViews.HiddenItem;
import a509.sai42.notice.hidden.HiddenNoticeViews.NoticeSummary;
import a509.sai42.notice.hidden.HiddenNoticeViews.Unhidden;

/**
 * 개인 숨김·해제·숨긴 공고 목록(ERD 149 user_notice_states).
 *
 * <ul>
 *   <li><b>범위</b>(2026-11-05 확정): 개인 숨김·해제만. 숨김 사유는 받지 않는다. 기업 전체 숨김은 지원하지 않는다(ERD 149).</li>
 *   <li><b>권한</b>: 숨김·해제·목록 모두 현재 연결 기업의 일반 회원·관리자만({@link MembershipQueryService#requireConnectedMember}).
 *       문맥은 현재 연결 기업이며 다른 기업 문맥의 숨김은 보이지도 바뀌지도 않는다.</li>
 *   <li><b>대상</b>: {@code noticeId}는 7.1·7.2와 같은 ANNOUNCEMENT 002 id다. 없으면 404, 공개(FINALIZED) 버전이 없으면 새 숨김은
 *       409 STATE_CONFLICT. 해제는 공개 여부와 관계없이 된다.</li>
 *   <li><b>효과</b>: 홈 추천에서만 기본 제외하는 표시다(BE3가 anti-join). 일반 공고 목록·검색(7.1)은 숨긴 공고를 빼지 않는다.
 *       추천 결과·그룹은 바꾸지 않는다.</li>
 *   <li>숨김·해제는 멱등이다. 이미 숨긴 공고를 다시 숨기면 처음 숨긴 시각을 그대로 돌려주고(created=false), 숨기지 않은 공고를
 *       해제해도 200(released=false)이다. 해제는 행을 지우지 않는다(열람 상태 보존).</li>
 * </ul>
 */
@Service
public class HiddenNoticeService {

	public static final int DEFAULT_SIZE = 20;
	public static final int MAX_SIZE = 100;

	private final MembershipQueryService memberships;
	private final HiddenNoticeRepository repository;
	private final Clock clock;

	// 상태·대표 마감·기관(저장 공고 요약과 같은 규칙). 없으면(옛 생성자) 그 칸은 null
	private a509.sai42.notice.query.NoticeTimingReader timings;

	@org.springframework.beans.factory.annotation.Autowired
	public HiddenNoticeService(MembershipQueryService memberships, HiddenNoticeRepository repository, Clock clock,
		a509.sai42.notice.query.NoticeTimingReader timings) {
		this(memberships, repository, clock);
		this.timings = timings;
	}

	public HiddenNoticeService(MembershipQueryService memberships, HiddenNoticeRepository repository, Clock clock) {
		this.memberships = memberships;
		this.repository = repository;
		this.clock = clock;
	}

	@Transactional
	public Hidden hide(UUID userId, UUID noticeId) {
		Objects.requireNonNull(noticeId, "noticeId");
		UUID companyId = connectedCompany(userId);
		boolean finalized = repository.findAnnouncementFinalized(noticeId)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
		Optional<Instant> existing = repository.findHiddenAt(userId, companyId, noticeId);
		if (existing.isPresent()) {
			return new Hidden(noticeId, companyId, true, existing.get(), false);
		}
		if (!finalized) {
			throw new BusinessException(CommonErrorCode.STATE_CONFLICT, "아직 공개된 공고 버전이 없습니다.");
		}
		Optional<Instant> hidden = repository.hideIfVisible(userId, companyId, noticeId, clock.instant());
		if (hidden.isPresent()) {
			return new Hidden(noticeId, companyId, true, hidden.get(), true);
		}
		// 동시 숨김이 먼저 커밋했다 — 그 시각을 돌려준다
		Instant concurrent = repository.findHiddenAt(userId, companyId, noticeId)
			.orElseThrow(() -> new IllegalStateException("숨김 상태를 찾지 못했습니다: " + noticeId));
		return new Hidden(noticeId, companyId, true, concurrent, false);
	}

	@Transactional
	public Unhidden unhide(UUID userId, UUID noticeId) {
		Objects.requireNonNull(noticeId, "noticeId");
		UUID companyId = connectedCompany(userId);
		repository.findAnnouncementFinalized(noticeId)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
		boolean released = repository.unhide(userId, companyId, noticeId) == 1;
		return new Unhidden(noticeId, companyId, false, released);
	}

	@Transactional(readOnly = true)
	public CursorPage<HiddenItem> list(UUID userId, String cursor, int size) {
		if (size < 1 || size > MAX_SIZE) {
			throw validation("size", "size는 1~" + MAX_SIZE + "입니다.");
		}
		UUID companyId = connectedCompany(userId);
		Position after = decode(cursor);
		List<ListRow> fetched = repository.findList(userId, companyId, after == null ? null : after.hiddenAt(),
			after == null ? null : after.noticeId(), size + 1);
		boolean hasNext = fetched.size() > size;
		List<ListRow> page = hasNext ? fetched.subList(0, size) : fetched;
		java.util.Map<UUID, a509.sai42.notice.query.NoticeTimingReader.NoticeTiming> timingOf = timings == null ? java.util.Map.of()
			: timings.read(page.stream().filter(r -> r.currentVersionId() != null).map(ListRow::noticeId).toList());
		List<HiddenItem> items = page.stream().map(row -> {
			boolean accessible = row.currentVersionId() != null;
			var timing = timingOf.get(row.noticeId());
			NoticeSummary notice = accessible ? new NoticeSummary(row.noticeNo(), row.currentVersionId(), row.title(),
				"CANCELLED".equals(row.recordStatus()), timing == null ? null : timing.status(),
				timing == null ? null : timing.statusReason(), timing == null ? null : timing.representativeDeadline(),
				timing == null ? null : timing.organization()) : null;
			return new HiddenItem(row.noticeId(), row.hiddenAt(), accessible, notice);
		}).toList();
		return new CursorPage<>(items, hasNext ? encode(page.getLast()) : null, hasNext);
	}

	private UUID connectedCompany(UUID userId) {
		memberships.requireAuthenticated(userId);
		CurrentMembership membership = memberships.findCurrentMembership(userId)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.COMPANY_ACCESS_DENIED));
		memberships.requireConnectedMember(userId, membership.companyId());
		return membership.companyId();
	}

	// cursor = base64url("hiddenAt|noticeId")
	private static String encode(ListRow last) {
		return Base64.getUrlEncoder().withoutPadding()
			.encodeToString((last.hiddenAt() + "|" + last.noticeId()).getBytes(StandardCharsets.UTF_8));
	}

	private static Position decode(String cursor) {
		if (cursor == null || cursor.isBlank()) {
			return null;
		}
		try {
			String[] parts = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split("\\|", -1);
			if (parts.length != 2) {
				throw new IllegalArgumentException(cursor);
			}
			return new Position(Instant.parse(parts[0]), UUID.fromString(parts[1]));
		} catch (IllegalArgumentException | DateTimeParseException e) {
			throw validation("cursor", "올바르지 않은 cursor입니다.");
		}
	}

	private static BusinessException validation(String field, String message) {
		return new BusinessException(CommonErrorCode.VALIDATION_ERROR, CommonErrorCode.VALIDATION_ERROR.message(),
			List.of(new FieldErrorDetail(field, message)));
	}

	private record Position(Instant hiddenAt, UUID noticeId) {
	}
}
