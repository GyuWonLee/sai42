package a509.sai42.company.membership;

import java.time.Instant;
import java.util.UUID;

import a509.sai42.common.entity.BaseEntity;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.company.api.CompanyRole;
import a509.sai42.company.api.ConnectionStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

/**
 * 사용자와 기업의 연결(ERD 140). 사용자당 활성 연결(ended_at NULL) 1건, 기업당 현재 관리자 1명(부분 UNIQUE).
 * 역할·연결 상태 전이 규칙은 MembershipCommandService가 지킨다(service-rules 140).
 */
@Entity
@Table(name = "company_members")
public class CompanyMember extends BaseEntity<UUID> {

	@Id
	private UUID id;

	@Column(name = "user_id", nullable = false, updatable = false)
	private UUID userId;

	@Column(name = "company_id", nullable = false, updatable = false)
	private UUID companyId;

	@Enumerated(EnumType.STRING)
	@Column(name = "company_role", nullable = false)
	private CompanyRole companyRole;

	@Enumerated(EnumType.STRING)
	@Column(name = "connection_status", nullable = false)
	private ConnectionStatus connectionStatus;

	@Column(name = "domain_verified", nullable = false)
	private boolean domainVerified;

	@Column(name = "joined_at")
	private Instant joinedAt;

	@Column(name = "ended_at")
	private Instant endedAt;

	@Column(name = "end_reason")
	private String endReason;

	@Version
	@Column(nullable = false)
	private long version;

	protected CompanyMember() {
	}

	private CompanyMember(UUID userId, UUID companyId, CompanyRole companyRole, ConnectionStatus connectionStatus,
		boolean domainVerified, Instant joinedAt) {
		this.id = IdGenerator.newId();
		this.userId = userId;
		this.companyId = companyId;
		this.companyRole = companyRole;
		this.connectionStatus = connectionStatus;
		this.domainVerified = domainVerified;
		this.joinedAt = joinedAt;
	}

	/**
	 * 관리자 없는 기업에서 자동 소속 확인을 통과한 최초 관리자. 호출 전 기업 행을 잠그고 현재 관리자 없음을 다시 확인한다.
	 */
	public static CompanyMember firstAdmin(UUID userId, UUID companyId, Instant joinedAt) {
		return new CompanyMember(userId, companyId, CompanyRole.ADMIN, ConnectionStatus.CONNECTED, true, joinedAt);
	}

	/**
	 * 관리자 없는 기업에서 자동 소속 확인을 통과하지 못한 관리자 후보(공개 데이터 조회 전용).
	 */
	public static CompanyMember adminCandidate(UUID userId, UUID companyId) {
		return new CompanyMember(userId, companyId, CompanyRole.ADMIN_CANDIDATE,
			ConnectionStatus.AFFILIATION_REQUIRED, false, null);
	}

	/**
	 * 관리자가 있는 기업에 가입한 사용자(관리자 승인 대기). 도메인 확인 결과는 승인 화면 참고용으로 남긴다.
	 */
	public static CompanyMember joinApprovalPending(UUID userId, UUID companyId, boolean domainVerified) {
		return new CompanyMember(userId, companyId, CompanyRole.NONE, ConnectionStatus.JOIN_APPROVAL_PENDING,
			domainVerified, null);
	}

	/**
	 * 관리자가 내보낸 회원을 7일 안에 되돌린다. 종료 행은 바꾸지 않으므로 새 연결 행이며, 도메인 확인 결과는 원래 연결 값을 잇는다.
	 */
	public static CompanyMember restoredMember(UUID userId, UUID companyId, boolean domainVerified, Instant joinedAt) {
		return new CompanyMember(userId, companyId, CompanyRole.MEMBER, ConnectionStatus.CONNECTED, domainVerified,
			joinedAt);
	}

	/**
	 * 이 기업의 활성 관리자 후보인지.
	 */
	public boolean isAdminCandidateOf(UUID company) {
		return isActive() && companyId.equals(company) && companyRole == CompanyRole.ADMIN_CANDIDATE;
	}

	/**
	 * 관리자 후보의 소속 확인을 철회했거나 새로 신청해 다시 서류 제출이 필요하다(API 4.1, 6.6).
	 */
	public void markAffiliationRequired() {
		requireAdminCandidate();
		this.connectionStatus = ConnectionStatus.AFFILIATION_REQUIRED;
	}

	/**
	 * 운영자가 소속 확인을 반려했다(API 4.1 규칙 2). 관리자 후보 자격은 유지하고 다시 신청할 수 있다.
	 */
	public void markAffiliationRejected() {
		requireAdminCandidate();
		this.connectionStatus = ConnectionStatus.REJECTED;
	}

	/**
	 * 관리자 후보가 소속 확인 서류를 내 운영자 확인이 진행 중이다(API 4.1, 6.6).
	 */
	public void markAffiliationInProgress() {
		requireAdminCandidate();
		this.connectionStatus = ConnectionStatus.AFFILIATION_IN_PROGRESS;
	}

	/**
	 * 운영자 승인으로 이 관리자 후보가 최초 관리자가 된다(API 4.1 규칙 1). 연결 행은 그대로 두고 역할만 올린다
	 * (사용자당 활성 연결 1개). 호출자는 기업 행을 잠그고 현재 관리자가 없음을 확인해야 한다.
	 */
	public void promoteCandidateToAdmin(Instant joinedAt) {
		requireAdminCandidate();
		this.companyRole = CompanyRole.ADMIN;
		this.connectionStatus = ConnectionStatus.CONNECTED;
		this.joinedAt = joinedAt;
	}

	/**
	 * 운영자 승인으로 관리자가 됐을 때 회사 메일이면 그 도메인을 기업의 확인 도메인으로 남기므로 도메인 확인으로 본다(API 6.17).
	 */
	public void markDomainVerified(boolean verified) {
		this.domainVerified = verified;
	}

	private void requireAdminCandidate() {
		if (!isActive() || companyRole != CompanyRole.ADMIN_CANDIDATE) {
			throw new IllegalStateException("활성 관리자 후보만 소속 확인 상태를 바꿀 수 있습니다.");
		}
	}

	/**
	 * 최초 관리자가 확정되어 다른 관리자 후보를 가입 승인 대기로 바꾼다(057 ADMIN_CANDIDATE_CONVERTED와 같은 트랜잭션).
	 */
	public void convertCandidateToJoinApprovalPending() {
		if (companyRole != CompanyRole.ADMIN_CANDIDATE || endedAt != null) {
			throw new IllegalStateException("활성 관리자 후보만 가입 승인 대기로 바꿀 수 있습니다.");
		}
		this.companyRole = CompanyRole.NONE;
		this.connectionStatus = ConnectionStatus.JOIN_APPROVAL_PENDING;
	}

	/**
	 * 기업 관리자가 가입 요청을 승인했다(API 4.1 규칙 6). 일반 회원으로 연결한다.
	 */
	public void approveJoin(Instant now) {
		requireJoinApprovalPending();
		this.companyRole = CompanyRole.MEMBER;
		this.connectionStatus = ConnectionStatus.CONNECTED;
		this.joinedAt = now;
	}

	/**
	 * 기업 관리자가 가입 요청을 반려했다(API 4.1 규칙 6). 연결은 종료하지 않고 반려 상태로 두며,
	 * 재요청 때 이 행을 종료하고 새 행을 만든다(ERD 140).
	 */
	public void rejectJoin() {
		requireJoinApprovalPending();
		this.connectionStatus = ConnectionStatus.REJECTED;
	}

	/**
	 * 연결을 종료한다(ERD 140: ended_at·end_reason, 종료 행은 바꾸지 않고 새 신청은 새 행). 종료 후 사용자는 UNLINKED다.
	 */
	public void end(Instant now, String reason) {
		if (!isActive()) {
			throw new IllegalStateException("이미 종료된 연결입니다.");
		}
		if (reason == null || reason.isBlank()) {
			throw new IllegalArgumentException("연결 종료 사유가 필요합니다.");
		}
		this.endedAt = now;
		this.endReason = reason;
	}

	/**
	 * 관리자 이전(API 6.8): 기존 관리자는 일반 회원으로 남는다. 새 관리자를 올리기 전에 flush해야 한다(기업당 관리자 1명 부분 UNIQUE).
	 */
	public void demoteToMember() {
		requireConnected(CompanyRole.ADMIN);
		this.companyRole = CompanyRole.MEMBER;
	}

	/**
	 * 관리자 이전(API 6.8): 같은 기업의 연결된 일반 회원을 관리자로 올린다.
	 */
	public void promoteToAdmin() {
		requireConnected(CompanyRole.MEMBER);
		this.companyRole = CompanyRole.ADMIN;
	}

	/**
	 * 관리자 이의제기 인정(API 6.18): 신청자 연결을 관리자로 바꾼다(사용자당 활성 연결 1개라 새 행을 만들지 않는다).
	 * 연결 회원은 역할만 올리고, 가입 승인 대기·반려는 연결 완료 관리자가 된다. 옛 관리자를 먼저 강등하고 flush해야 한다.
	 */
	public void promoteByAdminClaim(Instant now) {
		if (!canClaimAdminOf(companyId)) {
			throw new IllegalStateException("관리자 이의제기를 낼 수 있는 연결만 관리자로 바꿀 수 있습니다.");
		}
		if (companyRole == CompanyRole.NONE) {
			this.connectionStatus = ConnectionStatus.CONNECTED;
			this.joinedAt = now;
		}
		this.companyRole = CompanyRole.ADMIN;
	}

	/**
	 * 관리자 이의제기 인정으로 기업 연결이 없던 신청자가 관리자가 된다(새 연결 행).
	 */
	public static CompanyMember claimedAdmin(UUID userId, UUID companyId, Instant joinedAt) {
		return new CompanyMember(userId, companyId, CompanyRole.ADMIN, ConnectionStatus.CONNECTED, false, joinedAt);
	}

	/**
	 * 이 기업에 연결된(CONNECTED, 종료 안 됨) 일반 회원인지.
	 */
	public boolean isConnectedMemberOf(UUID company) {
		return isActive() && companyId.equals(company) && companyRole == CompanyRole.MEMBER
			&& connectionStatus == ConnectionStatus.CONNECTED;
	}

	private void requireConnected(CompanyRole role) {
		if (!isActive() || companyRole != role || connectionStatus != ConnectionStatus.CONNECTED) {
			throw new IllegalStateException("연결된 " + role + " 회원만 역할을 바꿀 수 있습니다.");
		}
	}

	public boolean isRejectedFor(UUID company) {
		return isActive() && companyId.equals(company) && companyRole == CompanyRole.NONE
			&& connectionStatus == ConnectionStatus.REJECTED;
	}

	public boolean isJoinApprovalPendingFor(UUID company) {
		return isActive() && companyId.equals(company) && companyRole == CompanyRole.NONE
			&& connectionStatus == ConnectionStatus.JOIN_APPROVAL_PENDING;
	}

	/**
	 * 이 기업에 관리자 이의제기를 낼 수 있는 연결인지(연결 회원·가입 승인 대기·가입 반려, API 6.18 권한표).
	 * 연결이 없는 사용자도 낼 수 있다(호출한 쪽이 판단). 관리자 본인·관리자 후보는 아니다.
	 */
	public boolean canClaimAdminOf(UUID company) {
		return isConnectedMemberOf(company) || isJoinApprovalPendingFor(company) || isRejectedFor(company);
	}

	private void requireJoinApprovalPending() {
		if (!isJoinApprovalPendingFor(companyId)) {
			throw new IllegalStateException("가입 승인 대기 중인 활성 연결만 승인·반려할 수 있습니다.");
		}
	}

	public boolean isActive() {
		return endedAt == null;
	}

	@Override
	public UUID getId() {
		return id;
	}

	public UUID getUserId() {
		return userId;
	}

	public UUID getCompanyId() {
		return companyId;
	}

	public CompanyRole getCompanyRole() {
		return companyRole;
	}

	public ConnectionStatus getConnectionStatus() {
		return connectionStatus;
	}

	public boolean isDomainVerified() {
		return domainVerified;
	}

	public Instant getJoinedAt() {
		return joinedAt;
	}

	public String getEndReason() {
		return endReason;
	}

	public Instant getEndedAt() {
		return endedAt;
	}

	public long getVersion() {
		return version;
	}
}
