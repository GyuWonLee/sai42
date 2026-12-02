package a509.sai42.company.membership;

import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.response.CursorCodec;
import a509.sai42.common.response.CursorPage;
import a509.sai42.company.Company;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.affiliation.AutoAffiliationVerifier;
import a509.sai42.company.affiliation.CompanyAffiliationRequestRepository;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.company.membership.MembershipCommandService.JoinPending;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 기업 관리자의 가입 요청 처리(API 명세 6.5, ACC-006). 기업 관리자만 호출할 수 있다.
 */
@Service
public class JoinRequestService {

	private static final UUID BEFORE_FIRST = new UUID(0L, 0L);
	// 057 close_reason·140 end_reason(자유 text)
	static final String REQUESTER_CANCELLED = "REQUESTER_CANCELLED";
	static final String JOIN_REQUEST_CANCELLED = "JOIN_REQUEST_CANCELLED";
	static final String REJOIN_REQUESTED = "REJOIN_REQUESTED";

	private final MembershipQueryService membership;
	private final CompanyJoinRequestRepository joinRequests;
	private final CompanyMemberRepository members;
	private final UserRepository users;
	private final CompanyRepository companies;
	private final TransactionTemplate transactionTemplate;
	private final Clock clock;
	private final MembershipCommandService membershipCommands;
	private final AutoAffiliationVerifier verifier;
	private final CompanyAffiliationRequestRepository affiliationRequests;

	public JoinRequestService(MembershipQueryService membership, CompanyJoinRequestRepository joinRequests,
		CompanyMemberRepository members, UserRepository users, CompanyRepository companies,
		TransactionTemplate transactionTemplate, Clock clock, MembershipCommandService membershipCommands,
		AutoAffiliationVerifier verifier, CompanyAffiliationRequestRepository affiliationRequests) {
		this.membershipCommands = membershipCommands;
		this.verifier = verifier;
		this.affiliationRequests = affiliationRequests;
		this.membership = membership;
		this.joinRequests = joinRequests;
		this.members = members;
		this.users = users;
		this.companies = companies;
		this.transactionTemplate = transactionTemplate;
		this.clock = clock;
	}

	/**
	 * 가입 요청 승인·반려(service-rules 057·140). 잠그기 전에 관리자 여부로 빠르게 거절하고, 처리 트랜잭션에서
	 * 기업 행을 FOR UPDATE로 잠근 뒤 관리자 권한·요청 version·상태·요청자 연결을 다시 확인한다.
	 * <ul>
	 *   <li>다른 기업 요청·없는 요청: 404 RESOURCE_NOT_FOUND</li>
	 *   <li>version 불일치: 412 VERSION_CONFLICT(먼저 처리됨, 새로 조회)</li>
	 *   <li>이미 처리됨, 요청자가 더는 이 기업의 승인 대기가 아니거나 계정이 활성이 아님: 409 STATE_CONFLICT</li>
	 * </ul>
	 * 승인은 MEMBER·CONNECTED, 반려는 NONE·REJECTED(연결 유지)다.
	 */
	public JoinRequestView decide(UUID adminUserId, UUID companyId, UUID requestId, Decision decision, String reason,
		long version) {
		membership.requireCompanyAdmin(adminUserId, companyId);
		return transactionTemplate.execute(status -> {
			companies.findByIdForUpdate(companyId)
				.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
			// 잠근 뒤 다시 본다(그 사이 관리자 이전·회수가 있었을 수 있다). 이 트랜잭션에서 처음 읽으므로 최신 값이다.
			membership.requireCompanyAdmin(adminUserId, companyId);

			CompanyJoinRequest request = joinRequests.findById(requestId)
				.filter(found -> found.getCompanyId().equals(companyId))
				.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
			if (request.getVersion() != version) {
				throw new BusinessException(CommonErrorCode.VERSION_CONFLICT);
			}
			if (!request.isPending()) {
				throw new BusinessException(CommonErrorCode.STATE_CONFLICT);
			}
			UUID requesterId = request.getRequesterUserId();
			CompanyMember requester = members.findByUserIdAndEndedAtIsNull(requesterId)
				.filter(member -> member.isJoinApprovalPendingFor(companyId))
				.filter(member -> users.findById(requesterId).filter(User::isActive).isPresent())
				.orElseThrow(() -> new BusinessException(CommonErrorCode.STATE_CONFLICT));

			Instant now = clock.instant();
			if (decision == Decision.APPROVE) {
				request.approve(adminUserId, now);
				requester.approveJoin(now);
			} else {
				request.reject(adminUserId, now, reason);
				requester.rejectJoin();
			}
			joinRequests.flush();
			return JoinRequestView.of(request, users.findById(requesterId).orElse(null), requester.isDomainVerified());
		});
	}

	/**
	 * 요청자 본인의 대기 요청 취소(API 명세 6.4). 승인·반려와 같은 기업 행 잠금으로 직렬화한다.
	 * 남의 요청·다른 기업 요청은 404(존재 비노출), PENDING이 아니면 409 JOIN_REQUEST_NOT_CANCELLABLE.
	 * 요청은 CANCELLED(REQUESTER_CANCELLED), 이 기업의 승인 대기 연결은 종료되어 UNLINKED가 된다.
	 */
	public JoinRequestView cancel(UUID userId, UUID companyId, UUID requestId) {
		membership.requireAuthenticated(userId);
		return transactionTemplate.execute(status -> {
			companies.findByIdForUpdate(companyId)
				.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
			CompanyJoinRequest request = joinRequests.findById(requestId)
				.filter(found -> found.getCompanyId().equals(companyId))
				.filter(found -> found.getRequesterUserId().equals(userId))
				.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
			if (!request.isPending()) {
				throw new BusinessException(MembershipErrorCode.JOIN_REQUEST_NOT_CANCELLABLE);
			}
			Instant now = clock.instant();
			request.cancel(now, REQUESTER_CANCELLED);
			CompanyMember member = members.findByUserIdAndEndedAtIsNull(userId)
				.filter(active -> active.isJoinApprovalPendingFor(companyId))
				.orElse(null);
			if (member != null) {
				member.end(now, JOIN_REQUEST_CANCELLED);
			}
			joinRequests.flush();
			return JoinRequestView.of(request, users.findById(userId).orElse(null),
				member != null && member.isDomainVerified());
		});
	}

	/**
	 * 반려·취소 후 같은 기업에 다시 가입 요청(API 명세 6.4). 기업 행을 잠근 뒤 판단한다.
	 * <ul>
	 *   <li>이 기업에 대기 중이면 새로 만들지 않고 기존 요청을 돌려준다(created=false)</li>
	 *   <li>이 기업에서 반려된 연결은 종료(REJOIN_REQUESTED)한 뒤 새 연결을 만든다(ERD 140 새 신청은 새 행)</li>
	 *   <li>그 밖의 활성 연결이 있으면 409 STATE_CONFLICT, 현재 관리자가 없으면 409 JOIN_APPROVAL_UNAVAILABLE(소속 확인 안내)</li>
	 *   <li>이 기업에 가입 요청 이력도 연결 이력(종료된 연결)도 없으면 403 COMPANY_ACCESS_DENIED(같은 기업에 다시 요청할 때만
	 *       쓴다). 연결 이력만 있는 경우: 관리자가 내보낸 회원, 자동 확인으로 관리자가 됐다가 이전 뒤 내보내진 사람</li>
	 * </ul>
	 */
	public Rerequest rerequest(UUID userId, UUID companyId, String message) {
		membership.requireAuthenticated(userId);
		return transactionTemplate.execute(status -> {
			companies.findByIdForUpdate(companyId)
				.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
			User user = users.findById(userId).orElseThrow();
			CompanyMember active = members.findByUserIdAndEndedAtIsNull(userId).orElse(null);
			if (active != null && active.isJoinApprovalPendingFor(companyId)) {
				CompanyJoinRequest existing = joinRequests
					.findByCompanyIdAndRequesterUserIdAndRequestStatus(companyId, userId, JoinRequestStatus.PENDING)
					.orElseThrow(() -> new BusinessException(CommonErrorCode.STATE_CONFLICT));
				return new Rerequest(JoinRequestView.of(existing, user, active.isDomainVerified()), false);
			}
			if (active != null && !active.isRejectedFor(companyId)) {
				throw new BusinessException(CommonErrorCode.STATE_CONFLICT);
			}
			if (!joinRequests.existsByCompanyIdAndRequesterUserId(companyId, userId)
				&& !members.existsByCompanyIdAndUserIdAndEndedAtIsNotNull(companyId, userId)) {
				throw new BusinessException(CommonErrorCode.COMPANY_ACCESS_DENIED);
			}
			if (!members.existsCurrentAdmin(companyId)) {
				throw new BusinessException(MembershipErrorCode.JOIN_APPROVAL_UNAVAILABLE);
			}

			Instant now = clock.instant();
			if (active != null) {
				active.end(now, REJOIN_REQUESTED);
				// 새 연결 INSERT가 종료 UPDATE보다 먼저 나가면 uqx_members_one_active에 걸리므로 먼저 반영한다
				members.flush();
			}
			boolean domainVerified = verifier.sameRegistrableDomain(user.getEmailNormalized(),
				affiliationRequests.findConfirmedDomain(companyId).orElse(null));
			JoinPending pending = membershipCommands.requestToJoin(userId, companyId, domainVerified, message, now);
			joinRequests.flush();
			return new Rerequest(JoinRequestView.of(pending.joinRequest(), user, domainVerified), true);
		});
	}

	/**
	 * @param created 새 요청을 만들었으면 true(201), 기존 대기 요청이면 false(200)
	 */
	public record Rerequest(JoinRequestView request, boolean created) {
	}

	public enum Decision {
		APPROVE,
		REJECT
	}

	/**
	 * 상태별 가입 요청을 먼저 온 순서로 돌려준다. 잠금 없는 조회다.
	 *
	 * @param cursor 이전 페이지의 nextCursor. 첫 페이지면 null
	 * @param size   1~100
	 */
	@Transactional(readOnly = true)
	public CursorPage<JoinRequestView> list(UUID userId, UUID companyId, JoinRequestStatus status, String cursor,
		int size) {
		membership.requireCompanyAdmin(userId, companyId);
		// 정리가 끝난 기업은 정리 전 요청(떠난 회원 시절의 요청자 이름·이메일)을 지금 관리자에게 보이지 않는다
		Instant requestedFrom = companies.findById(companyId).map(Company::getPublicDataResetAt).orElse(Instant.EPOCH);
		List<CompanyJoinRequest> fetched = joinRequests
			.findByCompanyIdAndRequestStatusAndIdGreaterThanAndRequestedAtGreaterThanEqualOrderByIdAsc(
				companyId, status, decodeCursor(cursor), requestedFrom, Limit.of(size + 1));
		boolean hasNext = fetched.size() > size;
		List<CompanyJoinRequest> page = hasNext ? fetched.subList(0, size) : fetched;
		List<JoinRequestView> items = toViews(companyId, page);
		String nextCursor = hasNext ? encodeCursor(page.getLast().getId()) : null;
		return new CursorPage<>(items, nextCursor, hasNext);
	}

	private List<JoinRequestView> toViews(UUID companyId, List<CompanyJoinRequest> page) {
		List<UUID> requesterIds = page.stream().map(CompanyJoinRequest::getRequesterUserId).distinct().toList();
		Map<UUID, User> requesters = users.findAllById(requesterIds).stream()
			.collect(Collectors.toMap(User::getId, Function.identity()));
		// 사용자마다 이 기업과의 가장 최근 연결(ID 역순)의 도메인 확인 값을 쓴다
		Map<UUID, Boolean> domainVerified = members.findByCompanyIdAndUserIdIn(companyId, requesterIds).stream()
			.sorted(Comparator.comparing(CompanyMember::getId).reversed())
			.collect(Collectors.toMap(CompanyMember::getUserId, CompanyMember::isDomainVerified, (latest, older) -> latest));
		return page.stream()
			.map(request -> JoinRequestView.of(request, requesters.get(request.getRequesterUserId()),
				domainVerified.getOrDefault(request.getRequesterUserId(), false)))
			.toList();
	}

	static String encodeCursor(UUID lastId) {
		return CursorCodec.encode(lastId);
	}

	private static UUID decodeCursor(String cursor) {
		UUID lastId = CursorCodec.decode(cursor, 1, parts -> UUID.fromString(parts[0]));
		return lastId == null ? BEFORE_FIRST : lastId;
	}

	/**
	 * 가입 요청 한 건(목록·처리 응답 공통).
	 *
	 * @param domainVerified 이메일 도메인이 기업의 확인된 홈페이지 도메인과 같은지(승인 판단 참고용)
	 * @param version        승인·반려 요청의 version에 그대로 넣는다
	 */
	public record JoinRequestView(UUID requestId, JoinRequestStatus status, JoinRequestSource source,
								  Instant requestedAt, String requestNote, Requester requester,
								  boolean domainVerified, Instant reviewedAt, String rejectionReason,
								  Instant closedAt, String closeReason, long version) {

		static JoinRequestView of(CompanyJoinRequest request, User requester, boolean domainVerified) {
			return new JoinRequestView(request.getId(), request.getRequestStatus(), request.getSource(),
				request.getRequestedAt(), request.getRequestNote(), Requester.of(request.getRequesterUserId(), requester),
				domainVerified, request.getReviewedAt(), request.getRejectionReason(), request.getClosedAt(),
				request.getCloseReason(), request.getVersion());
		}
	}

	/**
	 * 요청자 식별 정보(ACC-006). 같은 기업 관리자에게만 보인다.
	 */
	public record Requester(UUID userId, String name, String email) {

		static Requester of(UUID userId, User user) {
			return user == null ? new Requester(userId, null, null)
				: new Requester(userId, user.getDisplayName(), user.getEmailNormalized());
		}
	}
}
