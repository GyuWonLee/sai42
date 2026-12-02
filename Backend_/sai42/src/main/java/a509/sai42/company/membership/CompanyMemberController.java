package a509.sai42.company.membership;

import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.idempotency.IdempotencyExecutor;
import a509.sai42.common.idempotency.IdempotencyScope;
import a509.sai42.common.idempotency.RequestHasher;
import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.response.CursorPage;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.company.membership.CompanyMemberService.DirectoryEntry;
import a509.sai42.company.membership.CompanyMemberService.MemberView;
import a509.sai42.company.membership.CompanyMemberService.Removal;
import a509.sai42.company.membership.CompanyMemberService.RemovedView;
import a509.sai42.company.membership.CompanyMemberService.Restoration;
import a509.sai42.company.membership.CompanyMemberService.TransferCommand;
import a509.sai42.company.membership.CompanyMemberService.TransferView;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * 기업 회원 관리. 회원 선택 목록(6.8B)은 기업의 연결 회원 누구나, 나머지(목록·내보내기·되돌리기·관리자 이전)는 기업 관리자 전용이다.
 */
@RestController
class CompanyMemberController {

	static final String PATH = "/api/v1/companies/{companyId}/members";
	static final String TRANSFER_PATH = "/api/v1/companies/{companyId}/admin-transfers";
	static final String DIRECTORY_PATH = "/api/v1/companies/{companyId}/member-directory";

	private final CompanyMemberService memberService;
	private final IdempotencyExecutor idempotency;

	CompanyMemberController(CompanyMemberService memberService, IdempotencyExecutor idempotency) {
		this.memberService = memberService;
		this.idempotency = idempotency;
	}

	/**
	 * @param size 기본 20, 최대 100
	 */
	@GetMapping(PATH)
	ApiResponse<CursorPage<MemberView>> list(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@RequestParam(required = false) @Size(max = 200) String cursor,
		@RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
		return ApiResponse.ok(memberService.list(userId, companyId, cursor, size));
	}

	/**
	 * 같은 기업 회원 선택 목록(API 6.8B). 기업의 연결 회원 누구나 쓴다.
	 */
	@GetMapping(DIRECTORY_PATH)
	ApiResponse<List<DirectoryEntry>> directory(@CurrentUser UUID userId, @PathVariable UUID companyId) {
		return ApiResponse.ok(memberService.directory(userId, companyId));
	}

	/**
	 * 최근 7일 안에 내보낸 회원(되돌리기 대상). 기본 목록과 항목 형식이 달라 status=REMOVED일 때만 이 목록을 돌려준다.
	 */
	@GetMapping(value = PATH, params = "status=REMOVED")
	ApiResponse<CursorPage<RemovedView>> listRemoved(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@RequestParam(required = false) @Size(max = 200) String cursor,
		@RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
		return ApiResponse.ok(memberService.listRemoved(userId, companyId, cursor, size));
	}

	/**
	 * 회원 내보내기. 사유 없이 FE 확인창만 띄운다.
	 *
	 * @param version 대상 회원의 version(회원 목록 응답 값)
	 */
	@DeleteMapping(PATH + "/{memberId}")
	ApiResponse<Removal> remove(@CurrentUser UUID userId, @PathVariable UUID companyId, @PathVariable UUID memberId,
		@RequestParam long version) {
		return ApiResponse.ok(memberService.remove(userId, companyId, memberId, version));
	}

	/**
	 * 내보낸 회원 되돌리기(7일 안). 같은 회원을 다시 보내면 이미 되돌린 결과를 돌려준다.
	 */
	@PostMapping(PATH + "/{memberId}/restore")
	ApiResponse<Restoration> restore(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@PathVariable UUID memberId) {
		return ApiResponse.ok(memberService.restore(userId, companyId, memberId));
	}

	/**
	 * 관리자 이전(API 6.8). Idempotency-Key는 선택이다(보내면 같은 키 재요청에 이전 결과를 돌려준다).
	 */
	@PostMapping(TRANSFER_PATH)
	ResponseEntity<ApiResponse<TransferView>> transfer(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@RequestHeader(value = IdempotencyScope.HEADER, required = false) String key,
		@Valid @RequestBody TransferRequest request, HttpServletRequest httpRequest) {
		TransferCommand command = request.toCommand();
		TransferView view = key == null ? memberService.transfer(null, userId, companyId, command)
			: idempotency.execute(IdempotencyScope.of(userId, "POST", httpRequest.getRequestURI(), key),
				RequestHasher.builder().add("body", request).build(),
				claim -> memberService.transfer(claim, userId, companyId, command),
				replay -> memberService.replayTransfer(userId, companyId, replay.resourceId()));
		return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.ok(view));
	}

	/**
	 * @param version 대상 회원의 version(회원 목록 응답 값)
	 */
	record TransferRequest(@NotNull UUID targetMemberId, @Size(max = 500) String reason, @NotNull Long version) {

		TransferCommand toCommand() {
			return new TransferCommand(targetMemberId, reason, version);
		}
	}
}
