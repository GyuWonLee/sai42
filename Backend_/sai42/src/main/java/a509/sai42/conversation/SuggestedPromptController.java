package a509.sai42.conversation;

import java.util.*;
import org.springframework.web.bind.annotation.*;
import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.security.CurrentUser;

/** 대화방 없이 화면 맥락으로 먼저 보여 줄 제안 질문. 규칙 기반, 모델 호출 없음({@link SuggestedPromptService}). */
@RestController
@RequestMapping("/api/v1/conversations")
public class SuggestedPromptController {
	private final SuggestedPromptService service;

	public SuggestedPromptController(SuggestedPromptService service) {
		this.service = service;
	}

	@GetMapping("/suggested-prompts")
	public ApiResponse<List<SuggestedPromptService.Prompt>> get(@CurrentUser UUID user, @RequestParam UUID companyId,
			@RequestParam String page, @RequestParam(required = false) UUID noticeId) {
		return ApiResponse.ok(service.prompts(user, companyId, page, noticeId));
	}
}
