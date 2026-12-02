package a509.sai42.company.profile.sync;

import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.company.profile.sync.ProfileSyncService.ProfileSyncView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * 기업 프로필 자동 구축·갱신 요청과 상태(API 명세 6.10).
 */
@RestController
class ProfileSyncController {

	static final String PATH = "/api/v1/companies/{companyId}/profile-syncs";

	private final ProfileSyncService profileSyncService;

	ProfileSyncController(ProfileSyncService profileSyncService) {
		this.profileSyncService = profileSyncService;
	}

	/**
	 * 기업 관리자만. 진행 중인 수집이 있으면 새로 만들지 않고 그 수집을 돌려준다(둘 다 202).
	 */
	@PostMapping(PATH)
	ResponseEntity<ApiResponse<ProfileSyncView>> request(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@Valid @RequestBody SyncRequest request) {
		return ResponseEntity.status(HttpStatus.ACCEPTED)
			.body(ApiResponse.ok(profileSyncService.request(userId, companyId, request.mode(), request.sources())));
	}

	/**
	 * 기업 연결 사용자·관리자 후보. 가입 승인 대기는 403.
	 */
	@GetMapping(PATH + "/{syncId}")
	ApiResponse<ProfileSyncView> get(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@PathVariable UUID syncId) {
		return ApiResponse.ok(profileSyncService.get(userId, companyId, syncId));
	}

	/**
	 * @param sources 출처 코드(NTS, FSC, G2B, NPS, NTIS, KIPRIS, DART). 생략하면 전체
	 */
	record SyncRequest(@NotNull ProfileSyncMode mode, @Size(max = 20) List<@NotBlank @Size(max = 20) String> sources) {
	}
}
