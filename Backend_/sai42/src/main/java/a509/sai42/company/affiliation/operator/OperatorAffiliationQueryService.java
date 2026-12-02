package a509.sai42.company.affiliation.operator;

import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.audit.OperatorAuditLogRepository;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.response.CursorCodec;
import a509.sai42.common.response.CursorPage;
import a509.sai42.company.affiliation.AffiliationDeadlines;
import a509.sai42.company.affiliation.AffiliationDisposal;
import a509.sai42.company.affiliation.AffiliationEnums.DisposalStatus;
import a509.sai42.company.affiliation.AffiliationEnums.RequestType;
import a509.sai42.company.affiliation.AffiliationEnums.Status;
import a509.sai42.company.affiliation.AffiliationErrorCode;
import a509.sai42.company.affiliation.CompanyAffiliationRequest;
import a509.sai42.company.affiliation.CompanyAffiliationRequestRepository;
import a509.sai42.company.affiliation.operator.OperatorAffiliationRepository.Row;
import a509.sai42.company.api.CompanyRole;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StorageArea;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 운영자 소속 확인·관리자 이의제기 조회(API 명세 6.17, OPS-001·003): 목록·상세·제출 서류 원본 보기. 서비스 운영자만.
 * <ul>
 *   <li>진행 중 요청은 처음 연(상세·원본 보기) 운영자가 맡는다. 다른 운영자가 맡은 요청은 409</li>
 *   <li>신청자 이메일은 앞부분을 가린다. 제출 서류의 저장 위치는 주지 않는다</li>
 *   <li>상세·원본 보기는 운영 감사 이력(141)에 남긴다. 목록은 남기지 않는다</li>
 * </ul>
 */
@Service
public class OperatorAffiliationQueryService {

	static final String TARGET_TYPE = "AFFILIATION_REQUEST";
	static final String VIEWED = "AFFILIATION_VIEWED";
	static final String DOCUMENT_VIEWED = "AFFILIATION_DOCUMENT_VIEWED";
	private static final StorageArea AREA = StorageArea.AFFILIATION_DOCUMENTS;

	private final MembershipQueryService memberships;
	private final OperatorAccessAudit access;
	private final OperatorAffiliationRepository operatorRequests;
	private final CompanyAffiliationRequestRepository requests;
	private final OperatorAuditLogRepository auditLogs;
	private final AffiliationDeadlines deadlines;
	private final FileStorage fileStorage;
	private final TransactionTemplate transactions;
	private final JsonMapper jsonMapper;

	OperatorAffiliationQueryService(MembershipQueryService memberships, OperatorAccessAudit access,
		OperatorAffiliationRepository operatorRequests, CompanyAffiliationRequestRepository requests,
		OperatorAuditLogRepository auditLogs, AffiliationDeadlines deadlines, FileStorage fileStorage,
		TransactionTemplate transactions, JsonMapper jsonMapper) {
		this.memberships = memberships;
		this.access = access;
		this.operatorRequests = operatorRequests;
		this.requests = requests;
		this.auditLogs = auditLogs;
		this.deadlines = deadlines;
		this.fileStorage = fileStorage;
		this.transactions = transactions;
		this.jsonMapper = jsonMapper;
	}

	/**
	 * @param status         요청 상태. 상태·파기 상태가 모두 없으면 OPERATOR_REVIEW_PENDING
	 * @param requestType    소속 확인·관리자 이의제기 중 하나만 볼 때. 없으면 null(둘 다)
	 * @param disposalStatus 제출 서류 파기 상태(예: FAILED로 파기 실패 건만). 없으면 null(전체)
	 * @param companyId      한 기업의 신청 이력. 주면 상태를 비워도 전체 상태를 최근순으로 준다. 없으면 null
	 */
	public CursorPage<ListItem> list(UUID operatorId, Status status, RequestType requestType,
		DisposalStatus disposalStatus, UUID companyId, String cursor, int size) {
		memberships.requireOperator(operatorId);
		UUID afterId = cursor == null ? null : CursorCodec.decode(cursor, 1, parts -> UUID.fromString(parts[0]));
		Status effective = status == null && disposalStatus == null && companyId == null
			? Status.OPERATOR_REVIEW_PENDING : status;
		List<Row> rows = operatorRequests.list(effective == null ? null : effective.name(),
			requestType == null ? null : requestType.name(), disposalStatus == null ? null : disposalStatus.name(),
			companyId, afterId, size + 1);
		boolean hasNext = rows.size() > size;
		List<ListItem> items = rows.stream().limit(size).map(row -> listItem(row, operatorId)).toList();
		return new CursorPage<>(items, hasNext ? CursorCodec.encode(items.getLast().verificationId()) : null, hasNext);
	}

	/**
	 * 상세. 진행 중이면 맡은 운영자가 없을 때 이 운영자가 맡는다.
	 *
	 * @throws BusinessException 403(운영자 아님), 404, 409 STATE_CONFLICT(다른 운영자가 맡음)
	 */
	public Detail detail(UUID operatorId, UUID verificationId) {
		access.requireOperator(operatorId, TARGET_TYPE, verificationId);
		return transactions.execute(status -> {
			CompanyAffiliationRequest request = claim(operatorId, verificationId);
			Row row = operatorRequests.find(verificationId).orElseThrow();
			auditLogs.record(operatorId, request.getCompanyId(), TARGET_TYPE, verificationId, VIEWED, null, null,
				null);
			return detail(row, request, operatorId);
		});
	}

	/**
	 * 제출 서류 원본(화면 표시용). 진행 중 요청을 맡은 운영자만, 파기 전 서류만.
	 *
	 * @throws BusinessException 403, 404(없는·파기된 서류), 409 AFFILIATION_VERIFICATION_CLOSED(끝난 요청),
	 *                           409 STATE_CONFLICT(다른 운영자가 맡음)
	 */
	public DocumentContent openDocument(UUID operatorId, UUID verificationId, UUID documentId) {
		access.requireOperator(operatorId, TARGET_TYPE, verificationId);
		Located located = transactions.execute(status -> {
			CompanyAffiliationRequest request = claim(operatorId, verificationId);
			if (!request.getStatus().isOpen()) {
				throw new BusinessException(AffiliationErrorCode.AFFILIATION_VERIFICATION_CLOSED);
			}
			JsonNode item = documentItem(request, documentId);
			String fileId = item.path("storage_ref").asString(null);
			OperatorAffiliationRepository.StoredFile file = fileId == null ? null
				: operatorRequests.storedFile(UUID.fromString(fileId)).orElse(null);
			if (file == null) {
				throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND, "파기되었거나 없는 서류입니다.");
			}
			auditLogs.record(operatorId, request.getCompanyId(), TARGET_TYPE, verificationId, DOCUMENT_VIEWED, null,
				null, "documentId=" + documentId);
			return new Located(file, item.path("document_type").asString() + "-" + item.path("submission_no").asInt());
		});
		String prefix = AREA.prefix() + "/";
		String key = located.file().storageUri().substring(prefix.length());
		String format = located.file().format();
		return new DocumentContent(fileStorage.open(AREA, key), mediaType(format),
			located.baseName() + "." + extension(format));
	}

	// 진행 중이면 배정(맡은 운영자 없을 때)하거나 이 운영자가 맡았는지 확인한다. 끝난 요청은 기록 확인용으로 배정 없이 읽는다
	private CompanyAffiliationRequest claim(UUID operatorId, UUID verificationId) {
		// 배정 UPDATE를 먼저 해야 아래에서 읽는 엔티티가 바뀐 배정·version을 본다
		operatorRequests.assignIfUnassigned(verificationId, operatorId);
		CompanyAffiliationRequest request = requests.findById(verificationId)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
		if (request.getStatus().isOpen() && !operatorId.equals(request.getAssignedOperatorId())) {
			throw access.assignedToOther(operatorId, request.getCompanyId(), verificationId);
		}
		return request;
	}

	private JsonNode documentItem(CompanyAffiliationRequest request, UUID documentId) {
		for (JsonNode item : jsonMapper.readTree(request.getSubmittedDocumentsJson())) {
			if (documentId.toString().equals(item.path("document_id").asString(null))) {
				return item;
			}
		}
		throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);
	}

	private ListItem listItem(Row row, UUID operatorId) {
		Status status = Status.valueOf(row.status());
		List<SubmittedDocument> documents = documents(row.documentsJson());
		int latest = documents.stream().mapToInt(SubmittedDocument::submissionNo).max().orElse(0);
		return new ListItem(row.id(), company(row), requester(row), row.requestType(), row.method(), status,
			row.autoResultReason(), documents.stream().filter(document -> document.submissionNo() == latest)
			.map(SubmittedDocument::documentType).toList(), row.submittedAt(),
			deadlines.dueAt(status, row.createdAt(), row.reviewedAt()), assignment(row.assignedOperatorId(), operatorId),
			DisposalStatus.valueOf(row.disposalStatus()), row.createdAt(), row.reviewedAt(), row.closedAt(),
			row.closeReason(), row.rejectionReason());
	}

	/**
	 * 처리 직후 응답용 상세(감사 로그·배정 없이). 처리 트랜잭션 안에서 부른다.
	 */
	Detail view(CompanyAffiliationRequest request, UUID operatorId) {
		return detail(operatorRequests.find(request.getId()).orElseThrow(), request, operatorId);
	}

	private Detail detail(Row row, CompanyAffiliationRequest request, UUID operatorId) {
		JsonNode basis = jsonMapper.readTree(request.getVerificationBasisJson());
		List<String> requiredDocumentTypes = new ArrayList<>();
		basis.path("resubmission").path("requiredDocumentTypes")
			.forEach(type -> requiredDocumentTypes.add(type.asString()));
		return new Detail(request.getId(), company(row), requester(row), row.requestType(), row.method(),
			request.getStatus(), new AutoCheck(request.getAutoResultReason(), request.getHomepageDomain(),
			request.getHomepageSource() == null ? null : request.getHomepageSource().name(),
			request.getDomainMatched()), request.getRejectionReason(), List.copyOf(requiredDocumentTypes),
			documents(request.getSubmittedDocumentsJson()), deadlines.dueAt(request.getStatus(),
			request.getCreatedAt(), request.getReviewedAt()), request.getCreatedAt(), request.getSubmittedAt(),
			request.getReviewedAt(), request.getClosedAt(), request.getCloseReason(),
			assignment(request.getAssignedOperatorId(), operatorId),
			request.getRequestType() == RequestType.ADMIN_CLAIM ? adminClaim(request, basis) : null,
			AffiliationDisposal.of(request.getDisposalStatus(), request.getDisposalAttemptCount(),
				request.getDisposalNextRetryAt(), jsonMapper.readTree(request.getSubmittedDocumentsJson())),
			request.getVersion());
	}

	private AdminClaim adminClaim(CompanyAffiliationRequest request, JsonNode basis) {
		OperatorAffiliationRepository.ClaimContext context = operatorRequests.claimContext(request.getId());
		return new AdminClaim(basis.path("claim").path("reason").asString(null),
			new Requester(context.previousName(), maskEmail(context.previousEmail())),
			context.currentUserId() == null ? null
				: new Requester(context.currentName(), maskEmail(context.currentEmail())),
			context.sameAdmin(), claimantConnection(context, request.getCompanyId()));
	}

	// 신청자의 지금 연결(운영자가 인정할 수 있는지 보는 데 쓴다)
	private static ClaimantConnection claimantConnection(OperatorAffiliationRepository.ClaimContext context,
		UUID companyId) {
		if (context.memberCompanyId() == null) {
			return ClaimantConnection.UNLINKED;
		}
		if (!context.memberCompanyId().equals(companyId)) {
			return ClaimantConnection.OTHER_COMPANY;
		}
		if (context.memberRole() == CompanyRole.ADMIN) {
			return ClaimantConnection.ADMIN;
		}
		return switch (context.memberConnectionStatus()) {
			case CONNECTED -> ClaimantConnection.MEMBER;
			case JOIN_APPROVAL_PENDING -> ClaimantConnection.JOIN_APPROVAL_PENDING;
			case REJECTED -> ClaimantConnection.JOIN_REJECTED;
			default -> ClaimantConnection.OTHER;
		};
	}

	private List<SubmittedDocument> documents(String documentsJson) {
		List<SubmittedDocument> documents = new ArrayList<>();
		for (JsonNode item : jsonMapper.readTree(documentsJson)) {
			documents.add(new SubmittedDocument(uuid(item.path("document_id").asString(null)),
				item.path("document_type").asString(null), item.path("submission_no").asInt(),
				item.path("format").asString(null), item.path("byte_size").asLong(),
				instant(item.path("submitted_at").asString(null)), !item.has("storage_ref")));
		}
		return List.copyOf(documents);
	}

	private static Company company(Row row) {
		return new Company(row.companyId(), row.companyName(), row.businessRegistrationNo());
	}

	private static Requester requester(Row row) {
		return new Requester(row.requesterName(), maskEmail(row.requesterEmail()));
	}

	private static Assignment assignment(UUID assignedOperatorId, UUID operatorId) {
		if (assignedOperatorId == null) {
			return Assignment.UNASSIGNED;
		}
		return assignedOperatorId.equals(operatorId) ? Assignment.ME : Assignment.OTHER;
	}

	// 검토에 필요한 도메인은 남기고 이메일 앞부분을 가린다(OPS-001). 없으면(탈퇴 회원 등) null
	static String maskEmail(String email) {
		if (email == null) {
			return null;
		}
		int at = email.indexOf('@');
		return at <= 0 ? "***" : email.charAt(0) + "***" + email.substring(at);
	}

	private static String mediaType(String format) {
		return switch (format) {
			case "PDF" -> "application/pdf";
			case "PNG" -> "image/png";
			case "JPEG" -> "image/jpeg";
			default -> throw new IllegalStateException("소속 확인 서류 형식이 아닙니다: " + format);
		};
	}

	private static String extension(String format) {
		return "JPEG".equals(format) ? "jpg" : format.toLowerCase();
	}

	private static UUID uuid(String value) {
		return value == null ? null : UUID.fromString(value);
	}

	private static Instant instant(String value) {
		return value == null ? null : Instant.parse(value);
	}

	private record Located(OperatorAffiliationRepository.StoredFile file, String baseName) {
	}

	public enum Assignment {
		UNASSIGNED, ME, OTHER
	}

	public record Company(UUID companyId, String name, String businessRegistrationNo) {
	}

	/**
	 * @param email 앞부분을 가린 이메일(예: k***@abc.co.kr)
	 */
	public record Requester(String name, String email) {
	}

	/**
	 * @param latestDocumentTypes 가장 최근 회차에 낸 서류 종류
	 * @param disposalStatus      제출 서류 파기 상태(진행 중이면 NOT_REQUIRED)
	 * @param closeReason         닫힌 이유(진행 중·승인이면 null)
	 * @param reason              반려·재제출 요청 사유(상세의 reason과 같음). 없으면 null
	 */
	public record ListItem(UUID verificationId, Company company, Requester requester, String requestType,
						   String method, Status status, String autoResultReason, List<String> latestDocumentTypes,
						   Instant submittedAt, Instant documentsDueAt, Assignment assignment,
						   DisposalStatus disposalStatus, Instant createdAt, Instant reviewedAt, Instant closedAt,
						   String closeReason, String reason) {
	}

	/**
	 * @param homepageDomain 자동 확인 때 비교한 홈페이지 등록 도메인
	 * @param homepageSource 홈페이지 출처(FSC·G2B)
	 */
	public record AutoCheck(String resultReason, String homepageDomain, String homepageSource,
							Boolean domainMatched) {
	}

	/**
	 * @param disposed 파기된 서류(원본을 볼 수 없음)
	 */
	public record SubmittedDocument(UUID documentId, String documentType, int submissionNo, String format,
									long byteSize, Instant submittedAt, boolean disposed) {
	}

	/**
	 * @param reason     운영자가 남긴 반려·재제출 요청 사유
	 * @param adminClaim 관리자 이의제기 검토 정보(ADMIN_CLAIM만). 소속 확인이면 null
	 * @param disposal   제출 서류 파기 상태·시도 횟수·다음 재시도·마지막 실패(OPS-004 파기 결과 확인)
	 * @param version    승인·반려·재제출 요청 때 그대로 보낸다
	 */
	public record Detail(UUID verificationId, Company company, Requester requester, String requestType,
						 String method, Status status, AutoCheck autoCheck, String reason,
						 List<String> requiredDocumentTypes, List<SubmittedDocument> documents,
						 Instant documentsDueAt, Instant createdAt, Instant submittedAt, Instant reviewedAt,
						 Instant closedAt, String closeReason, Assignment assignment, AdminClaim adminClaim,
						 AffiliationDisposal disposal,
						 long version) {
	}

	/**
	 * @param claimReason        신청 사유
	 * @param previousAdmin      다툼 대상 관리자(신청 때 관리자). 탈퇴했으면 이름 "탈퇴한 회원", 이메일 null
	 * @param currentAdmin       지금 관리자. 없으면 null
	 * @param sameAdmin          지금 관리자가 다툼 대상 관리자와 같은지(아니면 그사이 관리자가 바뀜)
	 * @param claimantConnection 신청자의 지금 연결
	 */
	public record AdminClaim(String claimReason, Requester previousAdmin, Requester currentAdmin, boolean sameAdmin,
							 ClaimantConnection claimantConnection) {
	}

	public enum ClaimantConnection {
		// 이 기업 연결 회원
		MEMBER,
		// 이 기업 가입 승인 대기
		JOIN_APPROVAL_PENDING,
		// 이 기업 가입 반려
		JOIN_REJECTED,
		// 기업 연결 없음
		UNLINKED,
		// 이미 이 기업 관리자
		ADMIN,
		// 다른 기업에 연결됨(지금은 인정할 수 없음)
		OTHER_COMPANY,
		// 그 밖의 연결
		OTHER
	}

	/**
	 * @param fileName 종류·회차로 만든 이름(원본 파일 이름은 저장하지 않는다)
	 */
	public record DocumentContent(InputStream stream, String mediaType, String fileName) {
	}
}
