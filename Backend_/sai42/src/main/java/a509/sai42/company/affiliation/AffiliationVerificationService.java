package a509.sai42.company.affiliation;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.idempotency.ClaimResult.Claim;
import a509.sai42.common.idempotency.IdempotencyService;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.affiliation.AffiliationEnums.DisposalStatus;
import a509.sai42.company.affiliation.AffiliationEnums.RequestType;
import a509.sai42.company.affiliation.AffiliationEnums.SubmittedDocumentType;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.company.document.DocumentFormat;
import a509.sai42.company.document.DocumentRepository;
import a509.sai42.company.membership.CompanyMember;
import a509.sai42.company.membership.CompanyMemberRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 관리자 후보의 운영자 소속 확인 신청(API 명세 6.6, ACC-008·009): 상태 조회·철회·재신청·서류 제출 완료.
 * 관리자 이의제기(6.18, {@link AdminClaimService})도 같은 요청이라 조회·철회·서류 제출·만료를 함께 쓴다(신청자 연결은 바꾸지 않음).
 * 서류의 저장소 업로드는 {@link AffiliationDocumentUpload}가 트랜잭션 밖에서 한다.
 * <ul>
 *   <li>요청은 신청자 본인만 다룬다. 남의 요청·없는 요청은 404 RESOURCE_NOT_FOUND</li>
 *   <li>바꾸는 처리는 기업 행을 잠근 뒤 한다(최초 관리자 확정·가입과 겹치지 않게)</li>
 *   <li>140 연결 상태도 함께 맞춘다(API 4.1): 철회·재신청 뒤 관리자 후보는 AFFILIATION_REQUIRED</li>
 * </ul>
 */
@Service
public class AffiliationVerificationService {

	// 126 close_reason(자유 text)
	private static final String REQUESTER_WITHDRAWN = "REQUESTER_WITHDRAWN";
	private static final String SUBMISSION_DEADLINE_PASSED = "SUBMISSION_DEADLINE_PASSED";
	// 서류 제출 멱등 완료의 자원 종류(자원 ID = 요청 ID)
	static final String RESOURCE_TYPE = "AFFILIATION_VERIFICATION";

	private final MembershipQueryService memberships;
	private final CompanyAffiliationRequestRepository requests;
	private final CompanyMemberRepository members;
	private final CompanyRepository companies;
	private final DocumentRepository files;
	private final IdempotencyService idempotency;
	private final AffiliationProperties properties;
	private final TransactionTemplate transactions;
	private final JsonMapper jsonMapper;
	private final Clock clock;
	private final AffiliationDocumentDisposalJob disposal;
	private final AffiliationDeadlines deadlines;

	AffiliationVerificationService(MembershipQueryService memberships, CompanyAffiliationRequestRepository requests,
		CompanyMemberRepository members, CompanyRepository companies, DocumentRepository files,
		IdempotencyService idempotency, AffiliationProperties properties, TransactionTemplate transactions,
		JsonMapper jsonMapper, Clock clock, AffiliationDocumentDisposalJob disposal, AffiliationDeadlines deadlines) {
		this.deadlines = deadlines;
		this.memberships = memberships;
		this.requests = requests;
		this.members = members;
		this.companies = companies;
		this.files = files;
		this.idempotency = idempotency;
		this.properties = properties;
		this.transactions = transactions;
		this.jsonMapper = jsonMapper;
		this.clock = clock;
		this.disposal = disposal;
	}

	/**
	 * 상태 조회. 신청자 본인만.
	 *
	 * @throws BusinessException 404(남의 요청·없는 요청)
	 */
	public AffiliationVerificationView get(UUID userId, UUID verificationId) {
		memberships.requireAuthenticated(userId);
		return AffiliationVerificationView.of(requireOwn(userId, verificationId), deadlines, jsonMapper);
	}

	/**
	 * 철회. 진행 중(DOCUMENTS_REQUIRED·OPERATOR_REVIEW_PENDING·RESUBMISSION_REQUIRED)일 때만 WITHDRAWN으로 닫는다.
	 * 제출 서류가 있으면 파기 대상으로 표시한다. 관리자 후보 연결은 AFFILIATION_REQUIRED로 돌아간다.
	 *
	 * @throws BusinessException 404(남의 요청), 409 AFFILIATION_VERIFICATION_NOT_WITHDRAWABLE(종료된 요청)
	 */
	public AffiliationVerificationView withdraw(UUID userId, UUID verificationId) {
		memberships.requireAuthenticated(userId);
		// 잠글 기업을 알기 위해 먼저 읽는다(기업 행 → 요청 순으로 잠가 최초 관리자 확정과 순서를 맞춘다)
		UUID companyId = requireOwn(userId, verificationId).getCompanyId();
		return transactions.execute(status -> {
			companies.findByIdForUpdate(companyId).orElseThrow();
			// 잠근 뒤 다시 읽는다(그사이 다른 사용자가 관리자로 확정돼 SUPERSEDED가 됐을 수 있다)
			CompanyAffiliationRequest request = requireOwn(userId, verificationId);
			if (!request.getStatus().isOpen()) {
				throw new BusinessException(AffiliationErrorCode.AFFILIATION_VERIFICATION_NOT_WITHDRAWABLE);
			}
			request.withdraw(now(), REQUESTER_WITHDRAWN);
			findCandidate(userId, companyId).ifPresent(CompanyMember::markAffiliationRequired);
			requests.flush();
			if (request.getDisposalStatus() == DisposalStatus.PENDING) {
				disposeAfterCommit(verificationId);
			}
			return AffiliationVerificationView.of(request, deadlines, jsonMapper);
		});
	}

	/**
	 * 제출 기한이 지났으면 요청을 EXPIRED로 닫는다(만료 작업). 기업 행을 잠근 뒤 아직 진행 중이고 기한이 지났는지 다시 본다
	 * (그사이 서류를 냈거나 철회했으면 그대로 둔다). 관리자 후보 연결은 AFFILIATION_REQUIRED로 돌아가고 서류는 커밋 뒤 파기한다.
	 *
	 * @return 만료했으면 true
	 */
	boolean expireIfDue(UUID verificationId) {
		UUID companyId = requests.findById(verificationId).map(CompanyAffiliationRequest::getCompanyId).orElse(null);
		if (companyId == null) {
			return false;
		}
		return Boolean.TRUE.equals(transactions.execute(status -> {
			companies.findByIdForUpdate(companyId).orElseThrow();
			CompanyAffiliationRequest request = requests.findById(verificationId).orElseThrow();
			Instant now = now();
			if (!request.getStatus().isOpen() || !deadlines.isOverdue(request, now)) {
				return false;
			}
			request.expire(now, SUBMISSION_DEADLINE_PASSED);
			findCandidate(request.getRequesterUserId(), companyId).ifPresent(CompanyMember::markAffiliationRequired);
			requests.flush();
			if (request.getDisposalStatus() == DisposalStatus.PENDING) {
				disposeAfterCommit(verificationId);
			}
			return true;
		}));
	}

	/**
	 * 재신청(반려·철회·만료 뒤). 본문 없이 새 DOCUMENTS_REQUIRED 요청(MANUAL)을 만든다.
	 * <ul>
	 *   <li>확인된 관리자가 이미 있으면 409 STATE_CONFLICT</li>
	 *   <li>이 기업의 활성 관리자 후보가 아니면 403 COMPANY_ACCESS_DENIED</li>
	 *   <li>진행 중 요청이 있으면 새로 만들지 않고 그 요청을 돌려준다(created=false)</li>
	 * </ul>
	 *
	 * @throws BusinessException 404(없는 기업)
	 */
	public Reapplication reapply(UUID userId, UUID companyId) {
		memberships.requireAuthenticated(userId);
		return transactions.execute(status -> {
			companies.findByIdForUpdate(companyId)
				.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
			if (members.existsCurrentAdmin(companyId)) {
				throw new BusinessException(CommonErrorCode.STATE_CONFLICT);
			}
			CompanyMember candidate = findCandidate(userId, companyId)
				.orElseThrow(() -> new BusinessException(CommonErrorCode.COMPANY_ACCESS_DENIED));
			Optional<CompanyAffiliationRequest> open = requests.findOpenAffiliation(companyId, userId);
			if (open.isPresent()) {
				return new Reapplication(AffiliationVerificationView.of(open.get(), deadlines, jsonMapper), false);
			}
			CompanyAffiliationRequest created = requests.save(CompanyAffiliationRequest.manualReapply(companyId,
				userId, reapplyBasis(companyId, userId), properties.policyVersion()));
			candidate.markAffiliationRequired();
			return new Reapplication(AffiliationVerificationView.of(created, deadlines, jsonMapper), true);
		});
	}

	/**
	 * 서류 제출 진입 검사(파일을 읽고 멱등 키를 선점하기 전). 상태는 보지 않는다: 같은 키 재전송은 이미 검토 대기여도
	 * 처음 응답을 돌려받아야 한다.
	 *
	 * @throws BusinessException 404(남의 요청·없는 요청)
	 */
	public void requireRequester(UUID userId, UUID verificationId) {
		memberships.requireAuthenticated(userId);
		requireOwn(userId, verificationId);
	}

	/**
	 * 서류를 받을 수 있는지(새 제출, 저장소에 올리기 전). 완료 때 기업 행을 잠근 뒤 다시 검사한다.
	 *
	 * @return 요청의 기업 ID(완료 때 잠글 기업)
	 * @throws BusinessException 404(남의 요청), 409 AFFILIATION_VERIFICATION_CLOSED(종료), 409 STATE_CONFLICT(이미 검토 대기),
	 *                           403 COMPANY_ACCESS_DENIED(이 기업의 관리자 후보가 아님)
	 */
	UUID requireSubmittable(UUID userId, UUID verificationId) {
		CompanyAffiliationRequest request = requireOwn(userId, verificationId);
		checkSubmittable(userId, request);
		return request.getCompanyId();
	}

	/**
	 * 저장소에 올린 서류로 제출을 끝낸다(트랜잭션 안). 기업 행을 잠근 뒤 다시 검사하고, 076 예약을 STORED로 바꾸며
	 * 이번 회차 서류를 붙이고 요청은 OPERATOR_REVIEW_PENDING, 관리자 후보 연결은 AFFILIATION_IN_PROGRESS로 바꾼다.
	 *
	 * @return 제출한 요청. 정리 작업이 예약을 먼저 가져갔으면 null(아무것도 바꾸지 않는다)
	 */
	AffiliationVerificationView completeSubmission(Claim claim, UUID userId, UUID companyId, UUID verificationId,
		List<StoredDocument> documents) {
		return transactions.execute(status -> {
			companies.findByIdForUpdate(companyId).orElseThrow();
			CompanyAffiliationRequest request = requireOwn(userId, verificationId);
			checkSubmittable(userId, request);
			for (StoredDocument document : documents) {
				if (!files.markStored(document.fileId())) {
					status.setRollbackOnly();
					return null;
				}
			}
			Instant now = now();
			request.submitDocuments(appendSubmission(request.getSubmittedDocumentsJson(), documents, now), now);
			// 관리자 후보만 확인 중으로 바꾼다(이의제기 신청자 연결은 그대로)
			findCandidate(userId, companyId).ifPresent(CompanyMember::markAffiliationInProgress);
			idempotency.complete(claim, RESOURCE_TYPE, verificationId, 202);
			requests.flush();
			return AffiliationVerificationView.of(request, deadlines, jsonMapper);
		});
	}

	// 종료 검사(409) → 검토 대기(409) → 후보 검사(403). 다른 사용자가 관리자가 되면 요청이 먼저 SUPERSEDED가 된다.
	// 관리자 이의제기는 신청자가 후보가 아니고 연결도 바꾸지 않으므로 후보 검사를 하지 않는다(자격은 운영자가 인정할 때 다시 본다)
	private void checkSubmittable(UUID userId, CompanyAffiliationRequest request) {
		if (!request.getStatus().isOpen()) {
			throw new BusinessException(AffiliationErrorCode.AFFILIATION_VERIFICATION_CLOSED);
		}
		if (!request.acceptsDocuments()) {
			throw new BusinessException(CommonErrorCode.STATE_CONFLICT, "이미 제출해 운영자 검토를 기다리고 있습니다.");
		}
		if (request.getRequestType() == RequestType.AFFILIATION && findCandidate(userId, request.getCompanyId())
			.isEmpty()) {
			throw new BusinessException(CommonErrorCode.COMPANY_ACCESS_DENIED);
		}
	}

	// 기존 목록 뒤에 이번 회차(지금까지 가장 큰 회차 + 1) 서류를 붙인다. 항목 필드는 ERD 126 비고를 따른다
	private String appendSubmission(String submittedDocumentsJson, List<StoredDocument> documents, Instant now) {
		ArrayNode items = (ArrayNode)jsonMapper.readTree(submittedDocumentsJson);
		int submissionNo = 1;
		for (JsonNode item : items) {
			submissionNo = Math.max(submissionNo, item.path("submission_no").asInt() + 1);
		}
		for (StoredDocument document : documents) {
			items.addObject()
				.put("document_id", IdGenerator.newId().toString())
				.put("document_type", document.documentType().name())
				.put("sha256", document.sha256())
				.put("storage_ref", document.fileId().toString())
				.put("submission_no", submissionNo)
				.put("format", document.format().name())
				.put("byte_size", document.byteSize())
				.put("submitted_at", now.toString())
				.put("disposal_status", DisposalStatus.NOT_REQUIRED.name())
				.putNull("disposed_at")
				.putNull("error");
		}
		return jsonMapper.writeValueAsString(items);
	}

	/**
	 * 저장소에 올리고 076에 예약한 제출 서류 하나.
	 *
	 * @param fileId 076 파일 ID(제출 항목의 storage_ref)
	 */
	record StoredDocument(UUID fileId, SubmittedDocumentType documentType, String sha256, DocumentFormat format,
						  long byteSize) {
	}

	// 재신청 근거: 바로 앞 요청(반려·철회·만료된 요청)
	private String reapplyBasis(UUID companyId, UUID userId) {
		ObjectNode basis = jsonMapper.createObjectNode().put("source", "REAPPLY");
		requests.findFirstByCompanyIdAndRequesterUserIdOrderByIdDesc(companyId, userId)
			.ifPresent(previous -> basis.put("previousRequestId", previous.getId().toString()));
		return jsonMapper.writeValueAsString(basis);
	}

	private void disposeAfterCommit(UUID requestId) {
		disposal.disposeAfterCommit(requestId);
	}

	private CompanyAffiliationRequest requireOwn(UUID userId, UUID verificationId) {
		return requests.findById(verificationId)
			.filter(request -> request.getRequesterUserId().equals(userId))
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
	}

	private Optional<CompanyMember> findCandidate(UUID userId, UUID companyId) {
		return members.findByUserIdAndEndedAtIsNull(userId).filter(member -> member.isAdminCandidateOf(companyId));
	}

	private Instant now() {
		return clock.instant().truncatedTo(ChronoUnit.MICROS);
	}

	/**
	 * @param created 새 요청을 만들었으면 true(201), 진행 중 요청을 돌려주면 false(200)
	 */
	public record Reapplication(AffiliationVerificationView verification, boolean created) {
	}
}
