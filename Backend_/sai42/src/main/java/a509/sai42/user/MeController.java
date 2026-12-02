package a509.sai42.user;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.annotation.JsonUnwrapped;

import a509.sai42.auth.MembershipView;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.company.Company;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.affiliation.AffiliationEnums.RequestType;
import a509.sai42.company.affiliation.AffiliationEnums.Status;
import a509.sai42.company.affiliation.CompanyAffiliationRequest;
import a509.sai42.company.affiliation.CompanyAffiliationRequestRepository;
import a509.sai42.company.api.ConnectionStatus;
import a509.sai42.company.membership.CompanyJoinRequest;
import a509.sai42.company.membership.CompanyJoinRequestRepository;
import a509.sai42.company.membership.CompanyMember;
import a509.sai42.company.membership.CompanyMemberRepository;
import a509.sai42.company.membership.JoinRequestStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 내 계정·기업 연결 상태 조회(API 명세 5장 `GET /users/me`)와 이름 변경(`PATCH /users/me`). 권한은 JWT가 아니라 매 요청 RDB로 판단하므로(3.1)
 * 계정이 탈퇴·정지 상태면 access 토큰이 남아 있어도 401 AUTHENTICATION_REQUIRED다.
 */
@RestController
class MeController {

	static final String PATH = "/api/v1/users/me";

	private final UserRepository users;
	private final CompanyMemberRepository members;
	private final CompanyJoinRequestRepository joinRequests;
	private final CompanyRepository companies;
	private final CompanyAffiliationRequestRepository verifications;
	private final AccountSettingsService accountSettings;

	MeController(UserRepository users, CompanyMemberRepository members, CompanyJoinRequestRepository joinRequests,
		CompanyRepository companies, CompanyAffiliationRequestRepository verifications,
		AccountSettingsService accountSettings) {
		this.users = users;
		this.members = members;
		this.joinRequests = joinRequests;
		this.companies = companies;
		this.verifications = verifications;
		this.accountSettings = accountSettings;
	}

	@GetMapping(PATH)
	@Transactional(readOnly = true)
	public ApiResponse<MeResponse> me(@CurrentUser UUID userId) {
		return ApiResponse.ok(view(userId));
	}

	/**
	 * 본인 이름 변경(계정 설정). 응답은 바뀐 내 정보(GET과 같은 본문)다. 이름은 가입과 같은 규칙(앞뒤 공백 제거, 50자 이하)이다.
	 */
	@PatchMapping(PATH)
	@Transactional
	public ApiResponse<MeResponse> update(@CurrentUser UUID userId, @Valid @RequestBody UpdateMeRequest request) {
		accountSettings.rename(userId, request.name().strip());
		return ApiResponse.ok(view(userId));
	}

	private MeResponse view(UUID userId) {
		User user = users.findById(userId)
			.filter(User::isActive)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.AUTHENTICATION_REQUIRED));
		Optional<CompanyMember> member = members.findByUserIdAndEndedAtIsNull(userId);
		MembershipView membership = member.map(active -> MembershipView.of(user.getServiceRole(), active))
			.orElse(MembershipView.unlinked(user.getServiceRole()));
		return new MeResponse(user.getId(), user.getEmailNormalized(), user.getDisplayName(),
			member.map(CompanyMember::getCompanyId).orElse(null), membership, user.getLastLoginAt(),
			member.flatMap(active -> currentJoinRequest(userId, active)).orElse(null),
			member.isPresent() ? null : lastMembership(userId).orElse(null),
			verifications.findOpenByRequester(userId).stream().map(OpenVerification::of).toList());
	}

	/**
	 * @param name 새 이름. 앞뒤 공백은 지운다
	 */
	record UpdateMeRequest(@NotBlank @Size(max = 50) String name) {
	}

	/**
	 * 활성 연결이 없을 때 가장 최근에 끝난 연결(어느 기업에서 왜 끊겼는지 FE 안내용). 다시 가입 요청은 6.4로 보낸다.
	 */
	private Optional<LastMembership> lastMembership(UUID userId) {
		return members.findFirstByUserIdAndEndedAtIsNotNullOrderByEndedAtDesc(userId).map(ended -> {
			UUID companyId = ended.getCompanyId();
			return new LastMembership(companyId,
				companies.findById(companyId).map(Company::getCompanyNameCache).orElse(null), ended.getEndReason(),
				ended.getEndedAt(), members.existsCurrentAdmin(companyId));
		});
	}

	/**
	 * 가입 승인 대기·반려 상태일 때 현재 기업에 대한 가장 최근 가입 요청(취소 버튼과 반려 사유 안내용, API 명세 6.4·6.5).
	 */
	private Optional<JoinRequestSummary> currentJoinRequest(UUID userId, CompanyMember member) {
		if (member.getConnectionStatus() != ConnectionStatus.JOIN_APPROVAL_PENDING
			&& member.getConnectionStatus() != ConnectionStatus.REJECTED) {
			return Optional.empty();
		}
		return joinRequests.findFirstByCompanyIdAndRequesterUserIdOrderByIdDesc(member.getCompanyId(), userId)
			.map(JoinRequestSummary::of);
	}

	/**
	 * 6.2 membership 필드(serviceRole·companyRole·connectionStatus·displayStatus·domainVerified)를 펼쳐 담는다.
	 *
	 * @param companyId   활성 기업 연결이 없으면 null(connectionStatus UNLINKED)
	 * @param joinRequest 가입 승인 대기·반려일 때 현재 기업의 최근 가입 요청. 그 밖에는 null
	 * @param lastMembership 활성 연결이 없을 때 가장 최근에 끝난 연결. 연결 중이거나 이력이 없으면 null
	 * @param openVerifications 내가 낸 진행 중 소속 확인·관리자 이의제기(최근순). 없으면 빈 목록. 닫힌 이유는 6.6 단건 조회로 본다
	 */
	record MeResponse(UUID userId, String email, String name, UUID companyId,
					  @JsonUnwrapped MembershipView membership, Instant lastLoginAt, JoinRequestSummary joinRequest,
					  LastMembership lastMembership, List<OpenVerification> openVerifications) {
	}

	/**
	 * @param verificationId 6.6 상태 조회·서류 제출·철회에 쓴다
	 */
	record OpenVerification(UUID verificationId, RequestType requestType, UUID companyId, Status status) {

		static OpenVerification of(CompanyAffiliationRequest request) {
			return new OpenVerification(request.getId(), request.getRequestType(), request.getCompanyId(),
				request.getStatus());
		}
	}

	/**
	 * @param endReason    140 end_reason(REMOVED_BY_ADMIN = 관리자가 내보냄, JOIN_REQUEST_CANCELLED = 가입 요청 취소 등)
	 * @param canRerequest 그 기업에 지금 관리자가 있어 가입 재요청(6.4)을 보낼 수 있으면 true
	 */
	record LastMembership(UUID companyId, String companyName, String endReason, Instant endedAt,
						  boolean canRerequest) {
	}

	/**
	 * @param requestId       취소(DELETE)·상태 확인에 쓴다
	 * @param rejectionReason 반려 사유. 반려가 아니면 null
	 */
	record JoinRequestSummary(UUID requestId, JoinRequestStatus status, Instant requestedAt, Instant reviewedAt,
							  String rejectionReason) {

		static JoinRequestSummary of(CompanyJoinRequest request) {
			return new JoinRequestSummary(request.getId(), request.getRequestStatus(), request.getRequestedAt(),
				request.getReviewedAt(), request.getRejectionReason());
		}
	}
}
