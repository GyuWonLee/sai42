package a509.sai42.notice.saved;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.response.ApiWarning;
import a509.sai42.common.response.CursorPage;
import a509.sai42.common.response.ErrorBody.FieldErrorDetail;
import a509.sai42.company.api.CurrentMembership;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.notice.query.NoticeTimingReader;
import a509.sai42.notice.query.NoticeTimingReader.NoticeTiming;
import a509.sai42.notice.saved.SavedNoticeRepository.ListRow;
import a509.sai42.notice.saved.SavedNoticeRepository.NoticeAvailability;
import a509.sai42.notice.saved.SavedNoticeRepository.PreparationRow;
import a509.sai42.notice.saved.SavedNoticeRepository.SavedRow;
import a509.sai42.notice.saved.SavedNoticeViews.NoticeSummary;
import a509.sai42.notice.saved.SavedNoticeViews.Preparation;
import a509.sai42.notice.saved.SavedNoticeViews.Released;
import a509.sai42.notice.saved.SavedNoticeViews.Saved;
import a509.sai42.notice.saved.SavedNoticeViews.SavedItem;
import a509.sai42.notice.saved.SavedNoticeViews.UserState;

/**
 * 개인 저장·해제·저장 목록(API 7.3, SAV-001~003)과 공고 사용자 상태(DTL-008).
 *
 * <ul>
 *   <li><b>대상</b>: {@code noticeId}는 7.1·7.2와 같은 ANNOUNCEMENT 002 id다. 없거나 ANNOUNCEMENT가 아니면 404, 공개(FINALIZED) 버전이
 *       없으면 새 저장은 409 STATE_CONFLICT(7.2와 같은 구분). 취소 공고 저장은 막지 않는다(7.2: 취소만으로 저장 제한 추가 없음).</li>
 *   <li><b>새 저장</b>: 현재 연결 기업의 일반 회원·관리자만({@link MembershipQueryService#requireConnectedMember}). 관리자 후보 403
 *       AFFILIATION_VERIFICATION_REQUIRED, 가입 승인 대기·연결 없음 403 COMPANY_ACCESS_DENIED. 저장 문맥은 현재 연결 기업이다(ERD 120
 *       company_id). 이미 활성 저장이 있으면 새 행 없이 기존 상태를 돌려준다(부분 UNIQUE + ON CONFLICT로 동시 요청도 한 행).</li>
 *   <li><b>해제·목록</b>: 본인 저장만(ACTIVE 계정, 기업 연결 종료 후 포함). 해제는 준비를 중단하지 않고 항상 200이며, 현재 연결 기업의
 *       준비가 진행 중이면 PREPARATION_REMAINS_ACTIVE 경고를 담는다. 과거 소속 문맥의 준비 여부는 알리지 않는다(과거 기업 데이터 비노출).
 *       같은 공고를 여러 기업 문맥에서 저장했는데 companyId가 없으면 400 INVALID_REQUEST.</li>
 *   <li><b>목록</b>: 저장 ID·시각·공개 공고 정보만. 과거 소속 문맥의 저장은 companyId도 돌려주지 않는다.</li>
 * </ul>
 */
@Service
public class SavedNoticeService {

	public static final int DEFAULT_SIZE = 20;
	public static final int MAX_SIZE = 100;
	static final String PREPARATION_REMAINS_ACTIVE = "PREPARATION_REMAINS_ACTIVE";

	private final MembershipQueryService memberships;
	private final SavedNoticeRepository repository;
	private final Clock clock;
	private final NoticeTimingReader timings;

	public SavedNoticeService(MembershipQueryService memberships, SavedNoticeRepository repository, Clock clock,
		NoticeTimingReader timings) {
		this.memberships = memberships;
		this.repository = repository;
		this.clock = clock;
		this.timings = timings;
	}

	@Transactional
	public Saved save(UUID userId, UUID noticeId) {
		Objects.requireNonNull(noticeId, "noticeId");
		memberships.requireAuthenticated(userId);
		CurrentMembership membership = memberships.findCurrentMembership(userId)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.COMPANY_ACCESS_DENIED));
		memberships.requireConnectedMember(userId, membership.companyId());
		NoticeAvailability notice = repository.findAnnouncement(noticeId)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
		Optional<SavedRow> existing = repository.findActive(userId, noticeId, membership.companyId(), false).stream()
			.findFirst();
		if (existing.isPresent()) {
			return saved(existing.get(), false);
		}
		if (!notice.finalized()) {
			throw new BusinessException(CommonErrorCode.STATE_CONFLICT, "아직 공개된 공고 버전이 없습니다.");
		}
		Optional<SavedRow> inserted = repository.insertIfAbsent(membership.companyId(), userId, noticeId, clock.instant());
		if (inserted.isPresent()) {
			return saved(inserted.get(), true);
		}
		// 동시 저장이 먼저 커밋했다 — 그 행을 돌려준다
		SavedRow concurrent = repository.findActive(userId, noticeId, membership.companyId(), false).stream().findFirst()
			.orElseThrow(() -> new IllegalStateException("활성 저장을 찾지 못했습니다: " + noticeId));
		return saved(concurrent, false);
	}

	@Transactional
	public Result<Released> release(UUID userId, UUID noticeId, UUID companyId) {
		Objects.requireNonNull(noticeId, "noticeId");
		memberships.requireAuthenticated(userId);
		List<SavedRow> active = repository.findActive(userId, noticeId, companyId, true);
		if (active.isEmpty()) {
			return new Result<>(new Released(noticeId, null, false, false), List.of());
		}
		if (active.size() > 1) {
			throw new BusinessException(CommonErrorCode.INVALID_REQUEST,
				"여러 기업 문맥에서 저장한 공고입니다. companyId로 해제할 저장을 지정해 주세요.");
		}
		SavedRow target = active.getFirst();
		repository.release(target.id(), userId, clock.instant());
		List<ApiWarning> warnings = new ArrayList<>();
		Optional<CurrentMembership> membership = memberships.findCurrentMembership(userId);
		boolean currentCompany = membership.filter(CurrentMembership::isConnectedMember)
			.map(m -> m.companyId().equals(target.companyId())).orElse(false);
		if (currentCompany && repository.findPreparations(target.companyId(), noticeId).stream()
			.anyMatch(PreparationRow::active)) {
			warnings.add(new ApiWarning(PREPARATION_REMAINS_ACTIVE, "개인 저장을 해제했지만 기업 공용 준비는 계속 진행 중입니다."));
		}
		return new Result<>(new Released(noticeId, target.id(), false, true), warnings);
	}

	@Transactional(readOnly = true)
	public CursorPage<SavedItem> list(UUID userId, String cursor, int size) {
		memberships.requireAuthenticated(userId);
		if (size < 1 || size > MAX_SIZE) {
			throw validation("size", "size는 1~" + MAX_SIZE + "입니다.");
		}
		Position after = decode(cursor);
		UUID currentCompanyId = memberships.findCurrentMembership(userId).filter(CurrentMembership::isConnectedMember)
			.map(CurrentMembership::companyId).orElse(null);
		List<ListRow> fetched = repository.findList(userId, after == null ? null : after.savedAt(),
			after == null ? null : after.id(), size + 1);
		boolean hasNext = fetched.size() > size;
		List<ListRow> page = hasNext ? fetched.subList(0, size) : fetched;
		// 상태·대표 마감은 공고 목록과 같은 규칙으로 한 번에 읽는다(SAV-003)
		Map<UUID, NoticeTiming> timingOf = timings.read(page.stream().filter(r -> r.currentVersionId() != null)
			.map(ListRow::noticeId).toList());
		// 숨김은 현재 연결 기업 문맥의 저장에만 본다(과거 소속 기업 데이터 비노출)
		java.util.Set<UUID> hidden = currentCompanyId == null ? java.util.Set.of() : timings.hidden(userId, currentCompanyId,
			page.stream().filter(r -> r.companyId().equals(currentCompanyId)).map(ListRow::noticeId).toList());
		List<SavedItem> items = page.stream().map(row -> {
			boolean current = row.companyId().equals(currentCompanyId);
			boolean accessible = row.currentVersionId() != null;
			NoticeTiming timing = timingOf.get(row.noticeId());
			NoticeSummary notice = accessible ? new NoticeSummary(row.noticeNo(), row.currentVersionId(), row.title(),
				"CANCELLED".equals(row.recordStatus()), timing == null ? null : timing.status(),
				timing == null ? null : timing.statusReason(), timing == null ? null : timing.representativeDeadline(),
				timing != null && timing.corrected(), timing == null ? null : timing.currentOrder(),
				timing == null ? null : timing.currentVersionFinalizedAt(), timing == null ? null : timing.organization()) : null;
			// 준비 여부는 현재 연결 기업 문맥의 저장에만 준다(과거 소속 기업 데이터 비노출)
			List<Preparation> preparations = current ? repository.findPreparations(row.companyId(), row.noticeId())
				.stream().map(p -> new Preparation(p.id(), p.opportunityId(), p.status(), p.active())).toList() : List.of();
			return new SavedItem(row.id(), row.noticeId(), row.savedAt(), current, current ? row.companyId() : null,
				accessible, notice, preparations, current && hidden.contains(row.noticeId()));
		}).toList();
		return new CursorPage<>(items, hasNext ? encode(page.getLast()) : null, hasNext);
	}

	@Transactional(readOnly = true)
	public UserState userState(UUID userId, UUID noticeId) {
		Objects.requireNonNull(noticeId, "noticeId");
		memberships.requireAuthenticated(userId);
		repository.findAnnouncement(noticeId).orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
		Optional<CurrentMembership> membership = memberships.findCurrentMembership(userId)
			.filter(CurrentMembership::isConnectedMember);
		if (membership.isEmpty()) {
			return new UserState(noticeId, false, null, null, false, List.of());
		}
		UUID companyId = membership.get().companyId();
		Optional<SavedRow> saved = repository.findActive(userId, noticeId, companyId, false).stream().findFirst();
		List<Preparation> preparations = repository.findPreparations(companyId, noticeId).stream()
			.map(p -> new Preparation(p.id(), p.opportunityId(), p.status(), p.active())).toList();
		return new UserState(noticeId, saved.isPresent(), saved.map(SavedRow::id).orElse(null),
			saved.map(SavedRow::savedAt).orElse(null), true, preparations);
	}

	private static Saved saved(SavedRow row, boolean created) {
		return new Saved(row.id(), row.noticeId(), row.companyId(), true, row.savedAt(), created);
	}

	// cursor = base64url("savedAt|savedNoticeId")
	private static String encode(ListRow last) {
		return Base64.getUrlEncoder().withoutPadding()
			.encodeToString((last.savedAt() + "|" + last.id()).getBytes(StandardCharsets.UTF_8));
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

	private record Position(Instant savedAt, UUID id) {
	}

	/** 응답 본문과 요청을 실패시키지 않는 경고. */
	public record Result<T>(T data, List<ApiWarning> warnings) {

		public Result {
			warnings = List.copyOf(warnings);
		}
	}
}
