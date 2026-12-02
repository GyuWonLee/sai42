package a509.sai42.company.affiliation.operator;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import org.springframework.core.io.InputStreamResource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.response.CursorPage;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.company.affiliation.AffiliationDisposal;
import a509.sai42.company.affiliation.AffiliationEnums.DisposalStatus;
import a509.sai42.company.affiliation.AffiliationEnums.RequestType;
import a509.sai42.company.affiliation.AffiliationEnums.Status;
import a509.sai42.company.affiliation.AffiliationEnums.SubmittedDocumentType;
import a509.sai42.company.affiliation.operator.OperatorAffiliationDecisionService.Decision;
import a509.sai42.company.affiliation.operator.OperatorAffiliationQueryService.Detail;
import a509.sai42.company.affiliation.operator.OperatorAffiliationQueryService.DocumentContent;
import a509.sai42.company.affiliation.operator.OperatorAffiliationQueryService.ListItem;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

/**
 * 운영자 소속 확인 목록·상세·제출 서류 원본 보기·승인/반려/재제출 요청(API 명세 6.17, OPS-001·002). 서비스 운영자만.
 */
@RestController
class OperatorAffiliationController {

	static final String PATH = "/api/v1/operator/affiliation-verifications";

	private final OperatorAffiliationQueryService queries;
	private final OperatorAffiliationDecisionService decisions;
	private final OperatorDisposalRetryService disposalRetries;

	OperatorAffiliationController(OperatorAffiliationQueryService queries, OperatorAffiliationDecisionService decisions,
		OperatorDisposalRetryService disposalRetries) {
		this.queries = queries;
		this.decisions = decisions;
		this.disposalRetries = disposalRetries;
	}

	/**
	 * 먼저 온 요청부터. 기본은 운영자 검토 대기, 소속 확인·관리자 이의제기 모두. 기업을 주면 그 기업의 신청 이력을 최근순으로 준다
	 * (상태를 비우면 모든 상태). 목록은 감사 로그를 남기지 않는다.
	 *
	 * @param status         요청 상태. 상태·파기 상태를 모두 비우면 OPERATOR_REVIEW_PENDING
	 * @param requestType    AFFILIATION·ADMIN_CLAIM 중 하나만 볼 때
	 * @param disposalStatus 제출 서류 파기 상태(예: FAILED로 파기 실패 건만)
	 * @param companyId      한 기업의 신청 이력만 볼 때
	 * @param size           기본 20, 최대 100
	 */
	@GetMapping(PATH)
	ApiResponse<CursorPage<ListItem>> list(@CurrentUser UUID userId,
		@RequestParam(required = false) Status status,
		@RequestParam(required = false) RequestType requestType,
		@RequestParam(required = false) DisposalStatus disposalStatus,
		@RequestParam(required = false) UUID companyId,
		@RequestParam(required = false) @Size(max = 200) String cursor,
		@RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
		return ApiResponse.ok(queries.list(userId, status, requestType, disposalStatus, companyId, cursor, size));
	}

	/**
	 * 상세. 진행 중 요청은 처음 연 운영자가 맡는다(다른 운영자가 맡았으면 409).
	 */
	@GetMapping(PATH + "/{verificationId}")
	ApiResponse<Detail> detail(@CurrentUser UUID userId, @PathVariable UUID verificationId) {
		return ApiResponse.ok(queries.detail(userId, verificationId));
	}

	/**
	 * 끝난 요청의 제출 서류 파기를 바로 다시 시도한다(파기 대기·실패만). 응답은 시도 뒤 파기 상태다.
	 */
	@PostMapping(PATH + "/{verificationId}/disposal-retries")
	ApiResponse<AffiliationDisposal> retryDisposal(@CurrentUser UUID userId, @PathVariable UUID verificationId) {
		return ApiResponse.ok(disposalRetries.retry(userId, verificationId));
	}

	/**
	 * 승인·반려·재제출 요청. version은 상세에서 받은 값이며, 그사이 바뀌었으면 412다(멱등 키 대신 낙관적 잠금).
	 */
	@PatchMapping(PATH + "/{verificationId}")
	ApiResponse<Detail> decide(@CurrentUser UUID userId, @PathVariable UUID verificationId,
		@Valid @RequestBody DecisionRequest request) {
		return ApiResponse.ok(decisions.decide(userId, verificationId, request.decision(),
			request.reason() == null ? null : request.reason().strip(),
			request.requiredDocumentTypes() == null ? List.of() : request.requiredDocumentTypes(), request.version()));
	}

	/**
	 * @param reason                반려·재제출 요청이면 필수(500자 이하)
	 * @param requiredDocumentTypes 재제출 요청이면 1개 이상(BUSINESS_LICENSE·EMPLOYMENT_EVIDENCE)
	 */
	record DecisionRequest(@NotNull Decision decision, @Size(max = 500) String reason,
						   List<SubmittedDocumentType> requiredDocumentTypes, @NotNull @PositiveOrZero Long version) {

		@AssertTrue(message = "반려·재제출 요청은 사유를 입력해 주세요.")
		boolean isReason() {
			return decision == null || decision == Decision.APPROVE || reason != null && !reason.isBlank();
		}

		@AssertTrue(message = "재제출 요청은 다시 낼 서류 종류를 하나 이상 골라 주세요.")
		boolean isRequiredDocumentTypes() {
			return decision != Decision.REQUEST_RESUBMISSION
				|| requiredDocumentTypes != null && !requiredDocumentTypes.isEmpty();
		}
	}

	/**
	 * 제출 서류 원본 보기. 화면 표시용(inline)이고 저장용 첨부 응답은 주지 않는다. 브라우저·프록시에 남기지 않는다(no-store).
	 */
	@GetMapping(PATH + "/{verificationId}/documents/{documentId}/content")
	ResponseEntity<InputStreamResource> content(@CurrentUser UUID userId, @PathVariable UUID verificationId,
		@PathVariable UUID documentId) {
		DocumentContent content = queries.openDocument(userId, verificationId, documentId);
		return ResponseEntity.ok()
			.contentType(MediaType.parseMediaType(content.mediaType()))
			.header(HttpHeaders.CONTENT_DISPOSITION,
				ContentDisposition.inline().filename(content.fileName(), StandardCharsets.UTF_8).build().toString())
			.cacheControl(CacheControl.noStore())
			.header("X-Content-Type-Options", "nosniff")
			.body(new InputStreamResource(content.stream()));
	}
}
