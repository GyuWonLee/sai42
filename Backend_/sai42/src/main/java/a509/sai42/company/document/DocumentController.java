package a509.sai42.company.document;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import org.springframework.core.io.InputStreamResource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.util.unit.DataSize;
import org.springframework.web.multipart.MultipartFile;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.idempotency.IdempotencyExecutor;
import a509.sai42.common.idempotency.IdempotencyScope;
import a509.sai42.common.idempotency.RequestHasher;
import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.response.ApiWarning;
import a509.sai42.common.response.CursorPage;
import a509.sai42.common.response.ErrorBody.FieldErrorDetail;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.company.document.DocumentDeletionService.DeletionImpact;
import a509.sai42.company.document.DocumentDeletionService.DeletionResult;
import a509.sai42.company.document.DocumentQueryService.DocumentContent;
import a509.sai42.company.document.DocumentQueryService.DocumentDetail;
import a509.sai42.company.document.DocumentQueryService.DocumentView;
import a509.sai42.company.document.DocumentUploadService.Upload;
import a509.sai42.company.document.DocumentUploadService.UploadedDocument;
import a509.sai42.company.document.confirmation.DocumentConfirmationService;
import a509.sai42.company.document.confirmation.DocumentConfirmationService.ConfirmCommand;
import a509.sai42.company.document.confirmation.DocumentConfirmationService.ConfirmationResult;
import a509.sai42.company.document.confirmation.DocumentConfirmationService.Decision;
import a509.sai42.company.document.processing.DocumentReprocessService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import tools.jackson.databind.JsonNode;

/**
 * 자료 보관함 업로드·목록·상세·원본 보기(API 명세 6.12·6.12A).
 */
@RestController
class DocumentController {

	static final String PATH = "/api/v1/companies/{companyId}/documents";
	// 재분석 요청이 나갔고 결과 반영을 기다리는 중(API 명세 3.5)
	static final ApiWarning REANALYSIS_PENDING = new ApiWarning("REANALYSIS_PENDING",
		"확인한 정보로 분석을 다시 하고 있습니다. 잠시 후 결과가 바뀔 수 있습니다.");

	private final DocumentQueryService documents;
	private final DocumentConfirmationService confirmations;
	private final DocumentDeletionService deletions;
	private final DocumentUploadService uploads;
	private final IdempotencyExecutor idempotency;
	// 업로드 최대 크기. 서블릿 multipart 설정이 먼저 막고, 설정을 거치지 않는 요청도 같은 값으로 막는다
	private final DataSize maxFileSize;
	private final DocumentReprocessService reprocessing;

	DocumentController(DocumentQueryService documents, DocumentUploadService uploads,
		IdempotencyExecutor idempotency, @Value("${spring.servlet.multipart.max-file-size}") DataSize maxFileSize,
		DocumentReprocessService reprocessing, DocumentConfirmationService confirmations,
		DocumentDeletionService deletions) {
		this.documents = documents;
		this.confirmations = confirmations;
		this.deletions = deletions;
		this.uploads = uploads;
		this.idempotency = idempotency;
		this.maxFileSize = maxFileSize;
		this.reprocessing = reprocessing;
	}

	/**
	 * 업로드(6.12). Idempotency-Key 필수. 형식은 확장자·Content-Type이 아니라 내용으로 판별한다.
	 *
	 * @param displayName 화면에 보일 이름(선택). 없으면 원본 파일 이름
	 */
	@PostMapping(path = PATH, consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
	ResponseEntity<ApiResponse<UploadedDocument>> upload(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@RequestHeader(value = IdempotencyScope.HEADER, required = false) String key,
		@RequestPart("file") MultipartFile file, @RequestParam DocumentType documentType,
		@RequestParam(required = false) @Size(max = DocumentNames.MAX_LENGTH) String displayName,
		HttpServletRequest httpRequest) throws IOException {
		// 파일을 읽고 판별하거나 멱등 키를 선점하기 전에 권한부터 본다
		uploads.requireUploader(userId, companyId);
		IdempotencyScope scope = IdempotencyScope.of(userId, "POST", httpRequest.getRequestURI(), key);
		if (file.isEmpty()) {
			throw new BusinessException(CommonErrorCode.VALIDATION_ERROR, CommonErrorCode.VALIDATION_ERROR.message(),
				List.of(new FieldErrorDetail("file", "빈 파일입니다.")));
		}
		if (file.getSize() > maxFileSize.toBytes()) {
			throw new BusinessException(CommonErrorCode.FILE_SIZE_EXCEEDED);
		}
		Upload upload = Upload.from(file, documentType, displayName);
		String requestHash = RequestHasher.builder().add("documentType", documentType.name())
			.add("displayName", upload.displayName()).addFileHash("file", upload.sha256()).build();
		UploadedDocument uploaded = idempotency.execute(scope, requestHash,
			claim -> uploads.upload(claim, userId, companyId, upload),
			replay -> uploads.replay(userId, companyId, replay.resourceId()));
		return ResponseEntity.status(HttpStatus.ACCEPTED).body(ApiResponse.ok(uploaded));
	}

	/**
	 * @param documentType 종류 필터(선택)
	 * @param keyword      표시 이름·원본 이름 검색어(선택)
	 * @param size         기본 20, 최대 100
	 */
	@GetMapping(PATH)
	ApiResponse<CursorPage<DocumentView>> list(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@RequestParam(required = false) DocumentType documentType,
		@RequestParam(required = false) @Size(max = 100) String keyword,
		@RequestParam(required = false) @Size(max = 200) String cursor,
		@RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
		return ApiResponse.ok(documents.list(userId, companyId, documentType, keyword, cursor, size));
	}

	@GetMapping(PATH + "/{documentId}")
	ApiResponse<DocumentDetail> get(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@PathVariable UUID documentId) {
		return ApiResponse.ok(documents.detail(userId, companyId, documentId));
	}

	/**
	 * 다시 처리(처리 실패·자동 추출 미지원 문서). 응답은 갱신된 문서(processing.status PROCESSING).
	 */
	@PostMapping(PATH + "/{documentId}/reprocess")
	ResponseEntity<ApiResponse<DocumentDetail>> reprocess(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@PathVariable UUID documentId) {
		reprocessing.reprocess(userId, companyId, documentId);
		return ResponseEntity.status(HttpStatus.ACCEPTED).body(ApiResponse.ok(documents.detail(userId, companyId,
			documentId)));
	}

	/**
	 * 문서 삭제(6.12B). 기업 연결 회원이면 누구나(지운 회원을 남긴다). 분석 무효화가 안 되면 503(운영은 분석 무효화 연결 전까지 503).
	 * 재분석을 요청했으면 경고 REANALYSIS_PENDING을 붙인다.
	 */
	@DeleteMapping(PATH + "/{documentId}")
	ApiResponse<DeletionResult> delete(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@PathVariable UUID documentId) {
		DeletionResult result = deletions.delete(userId, companyId, documentId);
		return ApiResponse.ok(result, result.dispatchRequestId() == null ? List.of() : List.of(REANALYSIS_PENDING));
	}

	/**
	 * 삭제 영향 조회(6.12B). 기업 연결 회원이면 누구나. 함께 빠질 프로필 항목·남는 항목 수·처리 취소 여부를 준다.
	 */
	@GetMapping(PATH + "/{documentId}/deletion-impact")
	ApiResponse<DeletionImpact> deletionImpact(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@PathVariable UUID documentId) {
		return ApiResponse.ok(deletions.impact(userId, companyId, documentId));
	}

	/**
	 * 값 후보 확인(6.13). 연결 회원이면 누구나. Idempotency-Key 필수이고 같은 키 재전송은 현재 확인 상태를 돌려준다.
	 * 프로필에 반영해 재분석을 요청했으면 경고 REANALYSIS_PENDING을 붙인다.
	 */
	@PutMapping(PATH + "/{documentId}/extractions/{extractionId}/confirmation")
	ApiResponse<ConfirmationResult> confirm(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@PathVariable UUID documentId, @PathVariable UUID extractionId,
		@RequestHeader(value = IdempotencyScope.HEADER, required = false) String key,
		@Valid @RequestBody ConfirmRequest request, HttpServletRequest httpRequest) {
		ConfirmCommand command = request.toCommand();
		ConfirmationResult result = idempotency.execute(
			IdempotencyScope.of(userId, "PUT", httpRequest.getRequestURI(), key),
			RequestHasher.builder().add("body", request).build(),
			claim -> confirmations.confirm(claim, userId, companyId, documentId, extractionId, command),
			replay -> confirmations.replay(userId, companyId, documentId, extractionId, replay.resourceId()));
		return ApiResponse.ok(result, result.dispatchRequestId() == null ? List.of() : List.of(REANALYSIS_PENDING));
	}

	/**
	 * @param confirmationMode PARTIAL·FINAL
	 */
	record ConfirmRequest(@NotNull @Pattern(regexp = "PARTIAL|FINAL") String confirmationMode,
						  @NotEmpty @Size(max = 100) List<@NotNull @Valid DecisionRequest> decisions) {

		ConfirmCommand toCommand() {
			return new ConfirmCommand(confirmationMode, decisions.stream().map(decision -> new Decision(
				decision.candidateId(), decision.decision(), decision.correctedValue(), decision.certType())).toList());
		}
	}

	record DecisionRequest(@NotBlank @Size(max = 200) String candidateId,
						   @NotNull @Pattern(regexp = "ACCEPT|CORRECT|REJECT") String decision, JsonNode correctedValue,
						   @Size(max = 50) String certType) {
	}

	/**
	 * 원본 보기(6.12A). 화면 표시용(inline)이고 저장용 첨부 응답은 주지 않는다. 브라우저·프록시에 남기지 않는다(no-store).
	 * FE는 Authorization 헤더로 받아 화면에 띄운다(fetch → blob).
	 */
	@GetMapping(PATH + "/{documentId}/content")
	ResponseEntity<InputStreamResource> content(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@PathVariable UUID documentId) {
		DocumentContent content = documents.openContent(userId, companyId, documentId);
		return ResponseEntity.ok()
			.contentType(MediaType.parseMediaType(content.mediaType()))
			.header(HttpHeaders.CONTENT_DISPOSITION,
				ContentDisposition.inline().filename(content.fileName(), StandardCharsets.UTF_8).build().toString())
			.cacheControl(CacheControl.noStore())
			.header("X-Content-Type-Options", "nosniff")
			.header("X-Document-Preview", content.converted() ? "converted" : "original")
			.body(new InputStreamResource(content.stream()));
	}
}
