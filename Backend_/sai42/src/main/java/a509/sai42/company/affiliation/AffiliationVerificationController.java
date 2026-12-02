package a509.sai42.company.affiliation;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import a509.sai42.common.idempotency.IdempotencyExecutor;
import a509.sai42.common.idempotency.IdempotencyScope;
import a509.sai42.common.idempotency.RequestHasher;
import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.company.affiliation.AffiliationDocumentUpload.Submission;
import a509.sai42.company.affiliation.AffiliationEnums.SubmittedDocumentType;
import a509.sai42.company.affiliation.AffiliationVerificationService.Reapplication;
import jakarta.servlet.http.HttpServletRequest;

/**
 * 관리자 후보의 운영자 소속 확인 신청(API 명세 6.6): 재신청·서류 제출·상태 조회·철회.
 */
@RestController
class AffiliationVerificationController {

	static final String PATH = "/api/v1/affiliation-verifications/{verificationId}";
	static final String REAPPLY_PATH = "/api/v1/companies/{companyId}/affiliation-verifications";

	private final AffiliationVerificationService verifications;
	private final AffiliationDocumentUpload uploads;
	private final IdempotencyExecutor idempotency;

	AffiliationVerificationController(AffiliationVerificationService verifications, AffiliationDocumentUpload uploads,
		IdempotencyExecutor idempotency) {
		this.verifications = verifications;
		this.uploads = uploads;
		this.idempotency = idempotency;
	}

	/**
	 * 재신청(본문 없음). 새로 만들면 201, 진행 중 요청이 있으면 그 요청 200.
	 */
	@PostMapping(REAPPLY_PATH)
	ResponseEntity<ApiResponse<AffiliationVerificationView>> reapply(@CurrentUser UUID userId,
		@PathVariable UUID companyId) {
		Reapplication result = verifications.reapply(userId, companyId);
		return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
			.body(ApiResponse.ok(result.verification()));
	}

	/**
	 * 서류 제출(사업자등록증 + 재직 증빙을 함께). Idempotency-Key 필수. 형식은 확장자가 아니라 내용으로 판별한다.
	 * 같은 키 재전송은 현재 요청 상태를 돌려준다.
	 */
	@PostMapping(path = PATH + "/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
	ResponseEntity<ApiResponse<AffiliationVerificationView>> submitDocuments(@CurrentUser UUID userId,
		@PathVariable UUID verificationId,
		@RequestHeader(value = IdempotencyScope.HEADER, required = false) String key,
		@RequestPart("businessLicense") MultipartFile businessLicense,
		@RequestPart("employmentEvidence") MultipartFile employmentEvidence, HttpServletRequest httpRequest)
		throws IOException {
		// 파일을 읽고 판별하거나 멱등 키를 선점하기 전에 본인 요청인지부터 본다(상태는 새 제출일 때 업로드 직전에 본다)
		verifications.requireRequester(userId, verificationId);
		IdempotencyScope scope = IdempotencyScope.of(userId, "POST", httpRequest.getRequestURI(), key);
		List<Submission> submissions = List.of(
			Submission.from(businessLicense, SubmittedDocumentType.BUSINESS_LICENSE, "businessLicense"),
			Submission.from(employmentEvidence, SubmittedDocumentType.EMPLOYMENT_EVIDENCE, "employmentEvidence"));
		String requestHash = RequestHasher.builder()
			.addFileHash("businessLicense", submissions.get(0).sha256())
			.addFileHash("employmentEvidence", submissions.get(1).sha256()).build();
		AffiliationVerificationView submitted = idempotency.execute(scope, requestHash,
			claim -> uploads.submit(claim, userId, verificationId, submissions),
			replay -> verifications.get(userId, replay.resourceId()));
		return ResponseEntity.status(HttpStatus.ACCEPTED).body(ApiResponse.ok(submitted));
	}

	@GetMapping(PATH)
	ApiResponse<AffiliationVerificationView> get(@CurrentUser UUID userId, @PathVariable UUID verificationId) {
		return ApiResponse.ok(verifications.get(userId, verificationId));
	}

	/**
	 * 철회. 응답은 닫힌 요청(WITHDRAWN).
	 */
	@DeleteMapping(PATH)
	ApiResponse<AffiliationVerificationView> withdraw(@CurrentUser UUID userId, @PathVariable UUID verificationId) {
		return ApiResponse.ok(verifications.withdraw(userId, verificationId));
	}
}
