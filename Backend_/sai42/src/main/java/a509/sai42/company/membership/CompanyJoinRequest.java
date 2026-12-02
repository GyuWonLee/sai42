package a509.sai42.company.membership;

import java.time.Instant;
import java.util.UUID;

import a509.sai42.common.entity.BaseEntity;
import a509.sai42.common.entity.IdGenerator;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

/**
 * 기업 가입 요청(ERD 057). 같은 기업·사용자의 대기 요청은 1건(부분 UNIQUE).
 * 승인·반려·취소 전이는 JoinRequestService가 지킨다(service-rules 057).
 */
@Entity
@Table(name = "company_join_requests")
public class CompanyJoinRequest extends BaseEntity<UUID> {

	@Id
	private UUID id;

	@Column(name = "requester_user_id", nullable = false, updatable = false)
	private UUID requesterUserId;

	@Column(name = "company_id", nullable = false, updatable = false)
	private UUID companyId;

	@Column(name = "reviewer_user_id")
	private UUID reviewerUserId;

	@Enumerated(EnumType.STRING)
	@Column(name = "request_status", nullable = false, columnDefinition = "d_company_join_requests_request_status")
	private JoinRequestStatus requestStatus;

	@Column(name = "requested_at", nullable = false)
	private Instant requestedAt;

	@Column(name = "reviewed_at")
	private Instant reviewedAt;

	@Column(name = "rejection_reason")
	private String rejectionReason;

	@Column(name = "request_note")
	private String requestNote;

	@Enumerated(EnumType.STRING)
	@Column(nullable = false, updatable = false)
	private JoinRequestSource source;

	@Column(name = "closed_at")
	private Instant closedAt;

	@Column(name = "close_reason")
	private String closeReason;

	@Version
	@Column(nullable = false)
	private long version;

	protected CompanyJoinRequest() {
	}

	private CompanyJoinRequest(UUID requesterUserId, UUID companyId, JoinRequestSource source, Instant requestedAt) {
		this.id = IdGenerator.newId();
		this.requesterUserId = requesterUserId;
		this.companyId = companyId;
		this.requestStatus = JoinRequestStatus.PENDING;
		this.source = source;
		this.requestedAt = requestedAt;
	}

	public static CompanyJoinRequest pending(UUID requesterUserId, UUID companyId, JoinRequestSource source,
		Instant requestedAt) {
		return pending(requesterUserId, companyId, source, requestedAt, null);
	}

	/**
	 * @param requestNote 요청자가 관리자에게 남기는 메모(재요청, API 명세 6.4). 없으면 null
	 */
	public static CompanyJoinRequest pending(UUID requesterUserId, UUID companyId, JoinRequestSource source,
		Instant requestedAt, String requestNote) {
		CompanyJoinRequest request = new CompanyJoinRequest(requesterUserId, companyId, source, requestedAt);
		request.requestNote = requestNote;
		return request;
	}

	/**
	 * 기업 관리자의 승인(ERD 057: PENDING에서만, 심사자·시각 필수).
	 */
	public void approve(UUID reviewerUserId, Instant now) {
		review(JoinRequestStatus.APPROVED, reviewerUserId, now, null);
	}

	/**
	 * 기업 관리자의 반려. 사유는 필수다.
	 */
	public void reject(UUID reviewerUserId, Instant now, String reason) {
		if (reason == null || reason.isBlank()) {
			throw new IllegalArgumentException("반려 사유가 필요합니다.");
		}
		review(JoinRequestStatus.REJECTED, reviewerUserId, now, reason);
	}

	/**
	 * 대기 요청을 심사 없이 종료한다(ERD 057 CANCELLED: closed_at·close_reason 필수, 심사자 없음).
	 * 본인 취소(REQUESTER_CANCELLED)와 시스템 자동 종료(탈퇴·이의제기 인정)가 같이 쓴다.
	 */
	public void cancel(Instant now, String closeReason) {
		if (!isPending()) {
			throw new IllegalStateException("대기 중인 가입 요청만 취소할 수 있습니다.");
		}
		if (closeReason == null || closeReason.isBlank()) {
			throw new IllegalArgumentException("취소 사유가 필요합니다.");
		}
		this.requestStatus = JoinRequestStatus.CANCELLED;
		this.closedAt = now;
		this.closeReason = closeReason;
	}

	public boolean isPending() {
		return requestStatus == JoinRequestStatus.PENDING;
	}

	private void review(JoinRequestStatus decided, UUID reviewer, Instant now, String reason) {
		if (!isPending()) {
			throw new IllegalStateException("대기 중인 가입 요청만 처리할 수 있습니다.");
		}
		this.requestStatus = decided;
		this.reviewerUserId = reviewer;
		this.reviewedAt = now;
		this.rejectionReason = reason;
	}

	@Override
	public UUID getId() {
		return id;
	}

	public UUID getRequesterUserId() {
		return requesterUserId;
	}

	public UUID getCompanyId() {
		return companyId;
	}

	public JoinRequestStatus getRequestStatus() {
		return requestStatus;
	}

	public JoinRequestSource getSource() {
		return source;
	}

	public Instant getRequestedAt() {
		return requestedAt;
	}

	public UUID getReviewerUserId() {
		return reviewerUserId;
	}

	public Instant getReviewedAt() {
		return reviewedAt;
	}

	public String getRejectionReason() {
		return rejectionReason;
	}

	public String getRequestNote() {
		return requestNote;
	}

	public Instant getClosedAt() {
		return closedAt;
	}

	public String getCloseReason() {
		return closeReason;
	}

	public long getVersion() {
		return version;
	}
}
