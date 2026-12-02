package a509.sai42.notice.read;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.api.CompanyRole;
import a509.sai42.company.api.CurrentMembership;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.notice.read.NoticeReadRepository.Seen;

/**
 * 공고 읽음 기록·조회(읽음 부분, ERD 149 user_notice_states). 팀 메모는 이번 범위에서 뺐다.
 *
 * <ul>
 *   <li><b>언제 기록하나</b>: 화면이 실제로 공고 상세를 연 뒤 명시적으로 부른다. 목록 조회·prefetch·메일 발송으로 기록하지 않는다
 *       (ERD 149). 기록할 버전({@code noticeVersionId})은 이 공고의 FINALIZED 버전이어야 한다(7.2 {@code currentVersionId}를 그대로
 *       넘긴다). 다른 공고의 버전·DRAFT·없는 버전은 409 STATE_CONFLICT.</li>
 *   <li><b>단조 증가</b>: last_seen_revision_no·last_opened_at은 GREATEST로만 갱신한다. 예전 버전을 다시 열어도 줄지 않는다.</li>
 *   <li><b>안 읽음</b>: 열람 기록이 없거나 최신 공개 버전 번호 &gt; last_seen_revision_no. 정정으로 새 버전이 공개되면 다시 안 읽음이다.</li>
 *   <li><b>문맥·권한</b>: 사용자·현재 기업 문맥별. 현재 연결 기업의 일반 회원·관리자와 관리자 후보(공개 상세 열람만 기록, ERD 149)가
 *       기록할 수 있다. 관리자 후보에게 메모·저장·숨김 권한은 주지 않는다. 기업 문맥이 없거나 가입 승인 대기 등은 403
 *       COMPANY_ACCESS_DENIED. 숨김 상태는 바꾸지 않는다.</li>
 * </ul>
 */
@Service
public class NoticeReadService {

	private final MembershipQueryService memberships;
	private final NoticeReadRepository repository;
	private final Clock clock;

	public NoticeReadService(MembershipQueryService memberships, NoticeReadRepository repository, Clock clock) {
		this.memberships = memberships;
		this.repository = repository;
		this.clock = clock;
	}

	@Transactional
	public ReadState recordView(UUID userId, UUID noticeId, UUID noticeVersionId) {
		Objects.requireNonNull(noticeId, "noticeId");
		UUID companyId = readerCompany(userId);
		long latest = repository.findLatestFinalizedRevisionNo(noticeId)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
		if (noticeVersionId == null) {
			throw new BusinessException(CommonErrorCode.VALIDATION_ERROR, "noticeVersionId가 필요합니다.");
		}
		long revisionNo = repository.findFinalizedRevisionNo(noticeId, noticeVersionId)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.STATE_CONFLICT,
				"이 공고의 공개된 버전이 아닙니다."));
		Instant now = clock.instant();
		Seen seen = repository.recordSeen(userId, companyId, noticeId, revisionNo, now);
		return state(noticeId, companyId, latest, Optional.of(seen));
	}

	@Transactional(readOnly = true)
	public ReadState readState(UUID userId, UUID noticeId) {
		Objects.requireNonNull(noticeId, "noticeId");
		UUID companyId = readerCompany(userId);
		long latest = repository.findLatestFinalizedRevisionNo(noticeId)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
		return state(noticeId, companyId, latest, repository.findSeen(userId, companyId, noticeId));
	}

	private static ReadState state(UUID noticeId, UUID companyId, long latest, Optional<Seen> seen) {
		Long lastSeen = seen.map(Seen::lastSeenRevisionNo).orElse(null);
		boolean unread = latest > 0 && (lastSeen == null || latest > lastSeen);
		return new ReadState(noticeId, companyId, latest == 0 ? null : latest, lastSeen,
			seen.map(Seen::lastOpenedAt).orElse(null), unread);
	}

	private UUID readerCompany(UUID userId) {
		memberships.requireAuthenticated(userId);
		CurrentMembership membership = memberships.findCurrentMembership(userId)
			.filter(m -> m.isConnectedMember() || m.companyRole() == CompanyRole.ADMIN_CANDIDATE)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.COMPANY_ACCESS_DENIED));
		return membership.companyId();
	}

	/**
	 * @param companyId          읽음 문맥(현재 기업)
	 * @param latestRevisionNo   최신 공개 버전 번호. 공개 버전이 없으면 null
	 * @param lastSeenRevisionNo 마지막으로 연 버전 번호. 연 적이 없으면 null
	 * @param unread             최신 공개 버전을 아직 열지 않았으면 true(정정 버전이 공개되면 다시 true)
	 */
	public record ReadState(UUID noticeId, UUID companyId, Long latestRevisionNo, Long lastSeenRevisionNo,
							Instant lastOpenedAt, boolean unread) {
	}
}
