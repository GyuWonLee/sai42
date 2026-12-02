package a509.sai42.company.membership;

import java.time.Instant;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.abandonment.CompanyAbandonmentCleanup;
import a509.sai42.company.abandonment.CompanyAbandonmentRepository;
import a509.sai42.company.affiliation.AffiliationDocumentDisposalJob;
import a509.sai42.company.affiliation.AffiliationEnums.DisposalStatus;
import a509.sai42.company.affiliation.CompanyAffiliationRequest;
import a509.sai42.company.affiliation.CompanyAffiliationRequestRepository;
import a509.sai42.company.api.CompanyRole;
import a509.sai42.company.api.ConnectionStatus;
import a509.sai42.company.profile.ProfileFinalizer;
import a509.sai42.company.profile.sync.ProfileSyncService;

/**
 * 기업 연결 생성·전환(API 명세 4.1, service-rules 140·057·126). 모두 호출자 트랜잭션 안에서 실행하며,
 * 관리자 존재 여부에 따라 갈리는 작업은 호출 전에 기업 행을 잠그고(CompanyRepository.findByIdForUpdate) 다시 확인한다.
 */
@Service
public class MembershipCommandService {

	static final String SUPERSEDED_BY_FIRST_ADMIN = "FIRST_ADMIN_CONFIRMED";
	// 회원 탈퇴로 끝낸 연결·요청의 사유(140 end_reason, 057 close_reason, 소속 확인 close_reason)
	static final String USER_WITHDRAWN = "USER_WITHDRAWN";
	// 관리자 이의제기 인정으로 끝낸 옛 관리자 연결·신청자 가입 요청의 사유
	public static final String ADMIN_CLAIM_ACCEPTED = "ADMIN_CLAIM_ACCEPTED";
	// 다툼 대상 관리자가 위임·탈퇴로 관리자가 아니게 되어 닫은 이의제기의 사유
	static final String ADMIN_CHANGED = "ADMIN_CHANGED";

	private final CompanyMemberRepository members;
	private final CompanyJoinRequestRepository joinRequests;
	private final CompanyAffiliationRequestRepository affiliationRequests;
	private final CompanyAbandonmentRepository abandonments;
	private final CompanyAbandonmentCleanup abandonmentCleanup;
	private final ProfileFinalizer profileFinalizer;
	private final CompanyMemberEventRepository events;
	private final AffiliationDocumentDisposalJob disposal;
	private final ProfileSyncService profileSyncs;

	public MembershipCommandService(CompanyMemberRepository members, CompanyJoinRequestRepository joinRequests,
		CompanyAffiliationRequestRepository affiliationRequests, CompanyAbandonmentRepository abandonments,
		CompanyAbandonmentCleanup abandonmentCleanup, ProfileFinalizer profileFinalizer,
		CompanyMemberEventRepository events, AffiliationDocumentDisposalJob disposal,
		ProfileSyncService profileSyncs) {
		this.disposal = disposal;
		this.profileSyncs = profileSyncs;
		this.events = events;
		this.profileFinalizer = profileFinalizer;
		this.members = members;
		this.joinRequests = joinRequests;
		this.affiliationRequests = affiliationRequests;
		this.abandonments = abandonments;
		this.abandonmentCleanup = abandonmentCleanup;
	}

	/**
	 * 최초 관리자 확정(4.1 역할 전환 규칙 3·4). 같은 기업의 다른 관리자 후보는 가입 승인 대기로 바꾸고 가입 요청
	 * (ADMIN_CANDIDATE_CONVERTED)을 만들며, 다른 사용자의 진행 중 소속 확인은 SUPERSEDED로 닫는다(제출 서류는 파기 대상).
	 * 호출자는 기업 행을 잠근 뒤 현재 관리자가 없음을 확인해야 한다. 동시에 확정되면 140 부분 UNIQUE가 하나를 거절한다.
	 * 공개 프로필이 이미 확정된 기업이면 같은 트랜잭션에서 다시 확정해 연결 회원용 판과 재분석 요청을 만든다.
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public CompanyMember confirmFirstAdmin(UUID userId, UUID companyId, Instant now) {
		// 마지막 회원이 떠나 정리 대기 중인 기업: 보관 기간 안이면 정리를 취소하고, 지났으면 연결 전에 옛 자료를 지운다.
		// 회원이 0명인 기업에 다시 연결이 생기는 길은 이것뿐이다(가입 승인·내보낸 회원 되돌리기는 관리자가 있어야 한다)
		boolean cleaned = abandonmentCleanup.beforeFirstAdmin(companyId, now);
		for (CompanyMember candidate : members.findActiveCandidates(companyId)) {
			if (candidate.getUserId().equals(userId)) {
				continue;
			}
			candidate.convertCandidateToJoinApprovalPending();
			joinRequests.save(CompanyJoinRequest.pending(candidate.getUserId(), companyId,
				JoinRequestSource.ADMIN_CANDIDATE_CONVERTED, now));
		}
		for (CompanyAffiliationRequest open : affiliationRequests.lockOpenByCompanyId(companyId)) {
			if (!open.getRequesterUserId().equals(userId)) {
				open.supersede(now, SUPERSEDED_BY_FIRST_ADMIN);
			}
		}
		// 운영자 승인은 이미 그 기업의 관리자 후보 연결이 있어 그 행을 올린다(사용자당 활성 연결 1개). 가입은 새 행이다
		CompanyMember admin = members.findByUserIdAndEndedAtIsNull(userId)
			.filter(member -> member.isAdminCandidateOf(companyId))
			.map(candidate -> {
				candidate.promoteCandidateToAdmin(now);
				return members.saveAndFlush(candidate);
			})
			.orElseGet(() -> members.saveAndFlush(CompanyMember.firstAdmin(userId, companyId, now)));
		if (cleaned) {
			abandonmentCleanup.afterFirstAdmin(companyId, userId);
		} else {
			// 후보만 있던 기업은 연결 회원용 프로필 판이 없어, 다음 정기 갱신까지 새 관리자에게 빈 프로필이 보인다
			profileFinalizer.finalizeForFirstAdmin(companyId, userId);
		}
		// 정리된 기업이면 옛 공공 자료 대신 새로 수집한다
		profileSyncs.startAfterReset(companyId);
		return admin;
	}

	/**
	 * 회원 탈퇴로 기업을 떠난다(API 6.19). 호출자는 기업 행을 잠근 뒤 부른다(관리자 이전·가입 승인과 겹치지 않게).
	 * <ul>
	 *   <li>다른 연결 회원이 있는 기업의 관리자: 409 LAST_ADMIN_WITHDRAWAL_BLOCKED(먼저 관리자 이전). 혼자인 관리자는 떠날 수 있다</li>
	 *   <li>진행 중 소속 확인 요청(관리자 후보·관리자 이의제기)은 WITHDRAWN(제출 서류는 파기 대상), 대기 중 가입 요청은 CANCELLED</li>
	 *   <li>관리자가 떠나면 그 관리자를 상대로 낸 진행 중 이의제기는 SUPERSEDED(ADMIN_CHANGED)</li>
	 *   <li>연결은 USER_WITHDRAWN으로 끝낸다</li>
	 *   <li>마지막 연결 회원이면 기업 자료 정리 대기(ERD 156 PENDING)를 남긴다</li>
	 * </ul>
	 * 잠근 사이 연결이 다른 기업으로 바뀌었으면 409 STATE_CONFLICT(다시 시도).
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public void leaveForWithdrawal(UUID userId, UUID companyId, Instant now) {
		CompanyMember member = members.findByUserIdAndEndedAtIsNull(userId)
			.filter(found -> found.getCompanyId().equals(companyId))
			.orElseThrow(() -> new BusinessException(CommonErrorCode.STATE_CONFLICT));
		boolean othersConnected = members.existsOtherConnectedMember(companyId, userId);
		if (member.getCompanyRole() == CompanyRole.ADMIN && othersConnected) {
			throw new BusinessException(MembershipErrorCode.LAST_ADMIN_WITHDRAWAL_BLOCKED);
		}
		affiliationRequests.lockOpenByCompanyIdAndRequester(companyId, userId)
			.forEach(request -> request.withdraw(now, USER_WITHDRAWN));
		joinRequests.findByCompanyIdAndRequesterUserIdAndRequestStatus(companyId, userId, JoinRequestStatus.PENDING)
			.ifPresent(request -> request.cancel(now, USER_WITHDRAWN));
		if (member.getCompanyRole() == CompanyRole.ADMIN) {
			closeAdminClaimsAgainst(companyId, userId, now);
		}
		// 마지막 연결 회원이 떠나면 보관 기간 뒤 회원 작성 기업 자료를 정리한다(정리 작업이 처리)
		if (member.getConnectionStatus() == ConnectionStatus.CONNECTED && !othersConnected) {
			abandonments.recordPending(companyId, now);
		}
		member.end(now, USER_WITHDRAWN);
	}

	/**
	 * 관리자가 위임(6.8)·탈퇴(6.19)로 관리자가 아니게 되면, 그 관리자를 상대로 낸 진행 중 이의제기는 다툼 대상이 사라져 인정할 수 없다
	 * (인정 때 지금 관리자를 다시 확인해 409). SUPERSEDED(ADMIN_CHANGED)로 닫아 신청자가 새 관리자를 상대로 다시 낼 수 있게 하고,
	 * 제출 서류는 커밋 뒤 파기한다. 호출자는 기업 행을 잠근 뒤 부른다.
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public void closeAdminClaimsAgainst(UUID companyId, UUID previousAdminUserId, Instant now) {
		for (CompanyAffiliationRequest claim : affiliationRequests.lockOpenAdminClaimsAgainst(companyId,
			previousAdminUserId)) {
			claim.supersede(now, ADMIN_CHANGED);
			if (claim.getDisposalStatus() == DisposalStatus.PENDING) {
				disposal.disposeAfterCommit(claim.getId());
			}
		}
	}

	/**
	 * 관리자 이의제기 인정(API 6.18, OPS-003)으로 관리자를 바꾼다. 호출자는 기업 행을 잠그고 지금 관리자가 옛 관리자이고
	 * 신청자가 아직 신청할 수 있는 연결인지 다시 확인해야 한다(분석 무효화도 잠금 전에 끝낸다).
	 * <ul>
	 *   <li>옛 관리자: 일반 회원으로 강등. DISCONNECT면 이어서 연결 종료(ADMIN_CLAIM_ACCEPTED)</li>
	 *   <li>신청자: 연결 회원·가입 승인 대기·반려 연결은 관리자로 바꾸고, 연결이 없으면 관리자 연결을 새로 만든다.
	 *       열린 가입 요청은 CANCELLED(ACC-011)</li>
	 *   <li>회원 이력 ADMIN_CLAIM_TRANSFERRED(처리 운영자)</li>
	 * </ul>
	 *
	 * @param disconnectPrevious 옛 관리자 연결도 종료하면 true
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public ClaimTransfer transferAdminByClaim(UUID companyId, UUID previousAdminUserId, UUID claimantUserId,
		boolean disconnectPrevious, UUID operatorId, Instant now) {
		CompanyMember previous = members.findByUserIdAndEndedAtIsNull(previousAdminUserId)
			.filter(member -> member.getCompanyId().equals(companyId)
				&& member.getCompanyRole() == CompanyRole.ADMIN)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.STATE_CONFLICT, "그사이 관리자가 바뀌었습니다."));
		previous.demoteToMember();
		if (disconnectPrevious) {
			previous.end(now, ADMIN_CLAIM_ACCEPTED);
		}
		// 기업당 관리자 1명(부분 UNIQUE)이라 옛 관리자를 먼저 반영한다
		members.saveAndFlush(previous);
		CompanyMember claimant = members.findByUserIdAndEndedAtIsNull(claimantUserId).orElse(null);
		if (claimant == null) {
			claimant = CompanyMember.claimedAdmin(claimantUserId, companyId, now);
		} else {
			claimant.promoteByAdminClaim(now);
		}
		members.saveAndFlush(claimant);
		joinRequests.findByCompanyIdAndRequesterUserIdAndRequestStatus(companyId, claimantUserId,
			JoinRequestStatus.PENDING).ifPresent(request -> request.cancel(now, ADMIN_CLAIM_ACCEPTED));
		events.insert(new CompanyMemberEventRepository.MemberEvent(IdGenerator.newId(), companyId,
			CompanyMemberEventRepository.EventType.ADMIN_CLAIM_TRANSFERRED, claimant.getId(), claimantUserId,
			previous.getId(), operatorId, null, now));
		return new ClaimTransfer(previous.getId(), claimant.getId());
	}

	/**
	 * @param previousAdminMemberId 옛 관리자 연결(강등·종료된 행)
	 * @param newAdminMemberId      새 관리자 연결
	 */
	public record ClaimTransfer(UUID previousAdminMemberId, UUID newAdminMemberId) {
	}

	/**
	 * 관리자 없는 기업에서 자동 확인을 통과하지 못한 사용자(조회 전용 관리자 후보).
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public CompanyMember registerAdminCandidate(UUID userId, UUID companyId) {
		CompanyMember candidate = members.save(CompanyMember.adminCandidate(userId, companyId));
		// 정리된 기업이면 후보가 볼 공개 프로필을 새로 수집한다
		profileSyncs.startAfterReset(companyId);
		return candidate;
	}

	/**
	 * 관리자가 있는 기업에 가입(가입 승인 대기 + 가입 요청 PENDING·DIRECT).
	 *
	 * @param domainVerified 이메일 도메인이 기업의 확인된 홈페이지 도메인과 같은지(승인 화면 참고용)
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public JoinPending requestToJoin(UUID userId, UUID companyId, boolean domainVerified, Instant now) {
		return requestToJoin(userId, companyId, domainVerified, null, now);
	}

	/**
	 * @param requestNote 재요청 메모(API 명세 6.4). 가입 시 최초 요청은 null
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public JoinPending requestToJoin(UUID userId, UUID companyId, boolean domainVerified, String requestNote,
		Instant now) {
		CompanyMember member = members.save(CompanyMember.joinApprovalPending(userId, companyId, domainVerified));
		CompanyJoinRequest request = joinRequests.save(
			CompanyJoinRequest.pending(userId, companyId, JoinRequestSource.DIRECT, now, requestNote));
		return new JoinPending(member, request);
	}

	public record JoinPending(CompanyMember member, CompanyJoinRequest joinRequest) {
	}
}
