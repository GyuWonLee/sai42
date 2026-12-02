package a509.sai42.company.affiliation;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import a509.sai42.common.entity.BaseEntity;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.company.affiliation.AffiliationEnums.DisposalStatus;
import a509.sai42.company.affiliation.AffiliationEnums.HomepageSource;
import a509.sai42.company.affiliation.AffiliationEnums.Method;
import a509.sai42.company.affiliation.AffiliationEnums.RequestType;
import a509.sai42.company.affiliation.AffiliationEnums.Status;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

/**
 * 소속 확인·관리자 이의제기 요청(ERD 126). 가입 중 자동 확인 결과도 여기에 남긴다.
 * 허용 전이는 AffiliationService가 지킨다(service-rules 126).
 */
@Entity
@Table(name = "company_affiliation_requests")
public class CompanyAffiliationRequest extends BaseEntity<UUID> {

	private static final String EMPTY_DOCUMENTS = "[]";
	// close_reason: 운영자 반려
	static final String OPERATOR_REJECTED = "OPERATOR_REJECTED";

	@Id
	private UUID id;

	@Column(name = "company_id", nullable = false, updatable = false)
	private UUID companyId;

	@Column(name = "requester_user_id", nullable = false, updatable = false)
	private UUID requesterUserId;

	@Enumerated(EnumType.STRING)
	@Column(name = "request_type", nullable = false, updatable = false)
	private RequestType requestType;

	@Enumerated(EnumType.STRING)
	@Column(nullable = false)
	private Method method;

	@Enumerated(EnumType.STRING)
	@Column(nullable = false)
	private Status status;

	@Column(name = "nts_business_status")
	private String ntsBusinessStatus;

	@Column(name = "homepage_domain")
	private String homepageDomain;

	@Enumerated(EnumType.STRING)
	@Column(name = "homepage_source")
	private HomepageSource homepageSource;

	@Column(name = "domain_matched")
	private Boolean domainMatched;

	@Column(name = "auto_result_reason")
	private String autoResultReason;

	// 자동 확인 출처·비교 정책·조회 시각(JSON 객체 원문)
	@JdbcTypeCode(SqlTypes.JSON)
	@Column(name = "verification_basis_json", nullable = false)
	private String verificationBasisJson;

	@Column(name = "verification_policy_version", nullable = false)
	private String verificationPolicyVersion;

	@Column(name = "submitted_at")
	private Instant submittedAt;

	@Column(name = "reviewed_at")
	private Instant reviewedAt;

	@Column(name = "closed_at")
	private Instant closedAt;

	@Column(name = "close_reason")
	private String closeReason;

	@Column(name = "assigned_operator_id")
	private UUID assignedOperatorId;

	@Column(name = "reviewer_user_id")
	private UUID reviewerUserId;

	@Column(name = "rejection_reason")
	private String rejectionReason;

	@Column(name = "previous_admin_user_id")
	private UUID previousAdminUserId;

	// 제출 서류 목록(JSON 배열 원문)
	@JdbcTypeCode(SqlTypes.JSON)
	@Column(name = "submitted_documents_json", nullable = false)
	private String submittedDocumentsJson;

	@Enumerated(EnumType.STRING)
	@Column(name = "disposal_status", nullable = false)
	private DisposalStatus disposalStatus;

	@Column(name = "disposal_attempt_count", nullable = false)
	private int disposalAttemptCount;

	@Column(name = "disposal_next_retry_at")
	private Instant disposalNextRetryAt;

	@Column(name = "disposal_lease_token")
	private UUID disposalLeaseToken;

	@Column(name = "disposal_lease_expires_at")
	private Instant disposalLeaseExpiresAt;

	@Version
	@Column(nullable = false)
	private long version;

	protected CompanyAffiliationRequest() {
	}

	private CompanyAffiliationRequest(UUID companyId, UUID requesterUserId, Method method, Status status,
		String verificationBasisJson, String policyVersion) {
		this(companyId, requesterUserId, RequestType.AFFILIATION, method, status, verificationBasisJson,
			policyVersion);
	}

	private CompanyAffiliationRequest(UUID companyId, UUID requesterUserId, RequestType requestType, Method method,
		Status status, String verificationBasisJson, String policyVersion) {
		this.id = IdGenerator.newId();
		this.companyId = companyId;
		this.requesterUserId = requesterUserId;
		this.requestType = requestType;
		this.method = method;
		this.status = status;
		this.verificationBasisJson = verificationBasisJson;
		this.verificationPolicyVersion = policyVersion;
		this.submittedDocumentsJson = EMPTY_DOCUMENTS;
		this.disposalStatus = DisposalStatus.NOT_REQUIRED;
	}

	private CompanyAffiliationRequest(UUID companyId, UUID requesterUserId, AutoVerification auto, Status status) {
		this(companyId, requesterUserId, Method.AUTO, status, auto.verificationBasisJson(), auto.policyVersion());
		this.ntsBusinessStatus = auto.ntsBusinessStatus();
		this.homepageDomain = auto.homepageDomain();
		this.homepageSource = auto.homepageSource();
		this.domainMatched = auto.domainMatched();
		this.autoResultReason = auto.resultReason();
	}

	/**
	 * 가입 중 자동 확인을 통과해 바로 승인된 요청(최초 관리자 확정과 같은 트랜잭션).
	 */
	public static CompanyAffiliationRequest autoApproved(UUID companyId, UUID requesterUserId, AutoVerification auto,
		Instant decidedAt) {
		CompanyAffiliationRequest request = new CompanyAffiliationRequest(companyId, requesterUserId, auto,
			Status.APPROVED);
		request.submittedAt = decidedAt;
		request.reviewedAt = decidedAt;
		request.closedAt = decidedAt;
		return request;
	}

	/**
	 * 자동 확인에 실패해 서류 제출이 필요한 요청(관리자 후보).
	 */
	public static CompanyAffiliationRequest documentsRequired(UUID companyId, UUID requesterUserId,
		AutoVerification auto) {
		return new CompanyAffiliationRequest(companyId, requesterUserId, auto, Status.DOCUMENTS_REQUIRED);
	}

	/**
	 * 반려·철회·만료 뒤 관리자 후보가 다시 신청한 요청(API 6.6 재신청). 자동 확인을 다시 하지 않으므로 운영자 확인(MANUAL)이다.
	 *
	 * @param verificationBasisJson 재신청 근거(이전 요청 ID 등, JSON 객체)
	 */
	public static CompanyAffiliationRequest manualReapply(UUID companyId, UUID requesterUserId,
		String verificationBasisJson, String policyVersion) {
		return new CompanyAffiliationRequest(companyId, requesterUserId, Method.MANUAL, Status.DOCUMENTS_REQUIRED,
			verificationBasisJson, policyVersion);
	}

	/**
	 * 관리자가 있는 기업에 낸 관리자 이의제기(API 6.18). 자동 확인 없이 서류를 받아 운영자가 확인한다(MANUAL).
	 *
	 * @param previousAdminUserId   신청 때의 현재 관리자(다툼 대상). 인정할 때 아직 같은 관리자인지 다시 본다
	 * @param verificationBasisJson 신청 근거(claim.reason 등, JSON 객체)
	 */
	public static CompanyAffiliationRequest adminClaim(UUID companyId, UUID requesterUserId, UUID previousAdminUserId,
		String verificationBasisJson, String policyVersion) {
		CompanyAffiliationRequest request = new CompanyAffiliationRequest(companyId, requesterUserId,
			RequestType.ADMIN_CLAIM, Method.MANUAL, Status.DOCUMENTS_REQUIRED, verificationBasisJson, policyVersion);
		request.previousAdminUserId = Objects.requireNonNull(previousAdminUserId, "previousAdminUserId");
		return request;
	}

	/**
	 * 서류 제출 대기·재제출 요청 상태에서만 서류를 받는다(API 6.6).
	 */
	boolean acceptsDocuments() {
		return status == Status.DOCUMENTS_REQUIRED || status == Status.RESUBMISSION_REQUIRED;
	}

	/**
	 * 서류를 받아 운영자 검토 대기로 바꾼다. 제출 시각은 처음 제출 때만 적고 재제출 때 덮어쓰지 않는다(ERD 126).
	 * 서류를 냈으면 운영자 확인(MANUAL)이다.
	 *
	 * @param submittedDocumentsJson 이번 회차까지 붙인 제출 서류 목록(JSON 배열)
	 */
	public void submitDocuments(String submittedDocumentsJson, Instant submittedAt) {
		if (!acceptsDocuments()) {
			throw new IllegalStateException("서류를 받을 수 없는 상태입니다: " + status);
		}
		this.submittedDocumentsJson = submittedDocumentsJson;
		this.method = Method.MANUAL;
		this.status = Status.OPERATOR_REVIEW_PENDING;
		if (this.submittedAt == null) {
			this.submittedAt = submittedAt;
		}
	}

	/**
	 * 다른 사용자가 최초 관리자로 확정되어 진행 중 요청을 닫는다. 제출 서류가 있으면 파기 대상으로 표시한다.
	 */
	public void supersede(Instant closedAt, String reason) {
		closeOpen(Status.SUPERSEDED, closedAt, reason);
	}

	/**
	 * 요청자가 철회(API 6.6)하거나 탈퇴(API 6.19)해 진행 중 요청을 닫는다. 제출 서류가 있으면 파기 대상으로 표시한다.
	 */
	public void withdraw(Instant closedAt, String reason) {
		closeOpen(Status.WITHDRAWN, closedAt, reason);
	}

	/**
	 * 운영자가 서류를 확인해 승인했다(API 6.17, 최초 관리자 확정과 같은 트랜잭션). 운영자 검토 대기에서만 승인한다.
	 * 제출 서류는 파기 대상으로 표시한다.
	 *
	 * @param verificationBasisJson 승인 근거(operatorApproval: 확인 도메인·처리자·시각)를 더한 근거 JSON
	 */
	public void approve(UUID reviewerUserId, Instant decidedAt, String verificationBasisJson) {
		if (status != Status.OPERATOR_REVIEW_PENDING) {
			throw new IllegalStateException("운영자 검토 대기인 요청만 승인할 수 있습니다: " + status);
		}
		this.status = Status.APPROVED;
		this.verificationBasisJson = verificationBasisJson;
		this.reviewerUserId = reviewerUserId;
		this.reviewedAt = decidedAt;
		this.closedAt = decidedAt;
		if (!EMPTY_DOCUMENTS.equals(submittedDocumentsJson)) {
			this.disposalStatus = DisposalStatus.PENDING;
		}
	}

	/**
	 * 운영자가 반려했다(API 6.17). 운영자 검토 대기에서만. 신청자는 새 요청으로 다시 신청할 수 있다. 제출 서류는 파기 대상이다.
	 */
	public void reject(UUID reviewerUserId, Instant decidedAt, String reason) {
		requireReviewPending();
		this.status = Status.REJECTED;
		this.rejectionReason = reason;
		this.closeReason = OPERATOR_REJECTED;
		this.reviewerUserId = reviewerUserId;
		this.reviewedAt = decidedAt;
		this.closedAt = decidedAt;
		if (!EMPTY_DOCUMENTS.equals(submittedDocumentsJson)) {
			this.disposalStatus = DisposalStatus.PENDING;
		}
	}

	/**
	 * 운영자가 보완 서류를 다시 내라고 했다(API 6.17). reviewed_at이 재제출 기한(14일)의 기준이다. 이전 회차 서류는 비교용으로 둔다.
	 *
	 * @param verificationBasisJson resubmission.requiredDocumentTypes를 더한 근거 JSON
	 */
	public void requestResubmission(UUID reviewerUserId, Instant requestedAt, String reason,
		String verificationBasisJson) {
		requireReviewPending();
		this.status = Status.RESUBMISSION_REQUIRED;
		this.rejectionReason = reason;
		this.verificationBasisJson = verificationBasisJson;
		this.reviewerUserId = reviewerUserId;
		this.reviewedAt = requestedAt;
	}

	/**
	 * 처음 연 운영자가 맡는다(맡은 운영자가 없을 때만 부른다).
	 */
	public void assignTo(UUID operatorUserId) {
		if (assignedOperatorId != null) {
			throw new IllegalStateException("이미 맡은 운영자가 있습니다.");
		}
		this.assignedOperatorId = operatorUserId;
	}

	private void requireReviewPending() {
		if (status != Status.OPERATOR_REVIEW_PENDING) {
			throw new IllegalStateException("운영자 검토 대기인 요청만 처리할 수 있습니다: " + status);
		}
	}

	/**
	 * 서류 제출 기한이 지나 이 요청만 닫는다(관리자 후보 자격은 그대로, 재신청 가능). 제출 서류가 있으면 파기 대상으로 표시한다.
	 */
	public void expire(Instant closedAt, String reason) {
		closeOpen(Status.EXPIRED, closedAt, reason);
	}

	// 진행 중 요청을 심사 없이 닫는다. 제출 서류가 있으면 파기 대상으로 표시한다
	private void closeOpen(Status closedStatus, Instant closedAt, String reason) {
		if (!status.isOpen()) {
			throw new IllegalStateException("진행 중인 소속 확인 요청만 " + closedStatus + "로 닫을 수 있습니다.");
		}
		this.status = closedStatus;
		this.closedAt = closedAt;
		this.closeReason = reason;
		if (!EMPTY_DOCUMENTS.equals(submittedDocumentsJson)) {
			this.disposalStatus = DisposalStatus.PENDING;
		}
	}

	@Override
	public UUID getId() {
		return id;
	}

	public UUID getCompanyId() {
		return companyId;
	}

	public UUID getRequesterUserId() {
		return requesterUserId;
	}

	public RequestType getRequestType() {
		return requestType;
	}

	/**
	 * 관리자 이의제기의 다툼 대상 관리자(신청 때 기록). 소속 확인 요청이면 null.
	 */
	public UUID getPreviousAdminUserId() {
		return previousAdminUserId;
	}

	public Method getMethod() {
		return method;
	}

	public Status getStatus() {
		return status;
	}

	public String getNtsBusinessStatus() {
		return ntsBusinessStatus;
	}

	public String getHomepageDomain() {
		return homepageDomain;
	}

	public HomepageSource getHomepageSource() {
		return homepageSource;
	}

	public Boolean getDomainMatched() {
		return domainMatched;
	}

	public String getAutoResultReason() {
		return autoResultReason;
	}

	public String getVerificationBasisJson() {
		return verificationBasisJson;
	}

	public Instant getSubmittedAt() {
		return submittedAt;
	}

	public Instant getReviewedAt() {
		return reviewedAt;
	}

	public Instant getClosedAt() {
		return closedAt;
	}

	public String getCloseReason() {
		return closeReason;
	}

	public UUID getAssignedOperatorId() {
		return assignedOperatorId;
	}

	public UUID getReviewerUserId() {
		return reviewerUserId;
	}

	public String getRejectionReason() {
		return rejectionReason;
	}

	public String getSubmittedDocumentsJson() {
		return submittedDocumentsJson;
	}

	public DisposalStatus getDisposalStatus() {
		return disposalStatus;
	}

	public int getDisposalAttemptCount() {
		return disposalAttemptCount;
	}

	public Instant getDisposalNextRetryAt() {
		return disposalNextRetryAt;
	}

	public long getVersion() {
		return version;
	}

	/**
	 * 가입 중 자동 확인 결과.
	 *
	 * @param ntsBusinessStatus     국세청 사업자 상태 코드(b_stt_cd)
	 * @param homepageDomain        비교에 쓴 홈페이지 등록 도메인. 찾지 못했으면 null
	 * @param homepageSource        홈페이지를 찾은 출처. 찾지 못했으면 null
	 * @param domainMatched         이메일 도메인과 일치 여부. 비교하지 못했으면 null
	 * @param resultReason          MATCHED·FREE_EMAIL·HOMEPAGE_NOT_FOUND·API_ERROR·DOMAIN_MISMATCH
	 * @param verificationBasisJson 출처·정책·조회 시각(JSON 객체)
	 * @param policyVersion         도메인 비교 정책 버전
	 */
	public record AutoVerification(String ntsBusinessStatus, String homepageDomain, HomepageSource homepageSource,
								   Boolean domainMatched, String resultReason, String verificationBasisJson,
								   String policyVersion) {
	}
}
