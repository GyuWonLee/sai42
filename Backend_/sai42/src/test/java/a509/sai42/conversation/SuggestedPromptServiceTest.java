package a509.sai42.conversation;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;
import a509.sai42.analysis.api.AnalysisNoticeSource.Target;
import a509.sai42.analysis.api.RequiredInformationResult;
import a509.sai42.analysis.api.RequiredInformationResult.*;
import a509.sai42.analysis.service.RequiredInformationQueryService;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.GlobalExceptionHandler;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.notice.preparation.PreparationService;
import a509.sai42.notice.preparation.PreparationViews;

class SuggestedPromptServiceTest {
	UUID user = UUID.randomUUID(), company = UUID.randomUUID(), notice = UUID.randomUUID(), other = UUID.randomUUID();
	RequiredInformationQueryService required = mock(RequiredInformationQueryService.class);
	PreparationService preparations = mock(PreparationService.class);
	SuggestedPromptService service = new SuggestedPromptService(required, preparations);
	MockMvc mvc;

	@BeforeEach
	void setup() {
		mvc = MockMvcBuilders.standaloneSetup(new SuggestedPromptController(service))
			.setControllerAdvice(new GlobalExceptionHandler()).setCustomArgumentResolvers(new HandlerMethodArgumentResolver() {
				public boolean supportsParameter(MethodParameter p) {return p.hasParameterAnnotation(CurrentUser.class);}
				public Object resolveArgument(MethodParameter p, ModelAndViewContainer m, NativeWebRequest r, WebDataBinderFactory f) {return user;}
			}).build();
	}

	NoticeRef ref(UUID id) {return new NoticeRef(id, null, "공고", Instant.parse("2026-11-20T09:00:00Z"), true, null);}

	Item item(String key, String category, List<Target> targets, int count, int resolves, UUID... notices) {
		return new Item(key, category, "field", null, targets, null, count, resolves, Arrays.stream(notices).map(this::ref).toList());
	}

	RequiredInformationResult info() {
		return new RequiredInformationResult(1L, List.of(
			item("COMPANY_SIZE:SMALL", "COMPANY_SIZE", List.of(new Target("SMALL", "소기업")), 5, 3, other),
			item("CERTIFICATION:DIRECT", "CERTIFICATION", List.of(new Target("DIRECT", "직접생산확인서")), 2, 0, notice),
			item("REGION", "REGION", List.of(), 4, 1, other),
			item("ANNUAL_REVENUE", "ANNUAL_REVENUE", List.of(), 0, 0)),
			List.of(new Unclassified("원문", 1, List.of(ref(notice)))));
	}

	PreparationViews.Summary summary(UUID notice, String title, int required, int done) {
		var s = mock(PreparationViews.Summary.class);
		when(s.preparationId()).thenReturn(UUID.randomUUID());
		when(s.noticeId()).thenReturn(notice);
		when(s.title()).thenReturn(title);
		when(s.requiredCount()).thenReturn(required);
		when(s.completedRequiredCount()).thenReturn(done);
		return s;
	}

	/** 입력에 있는 건수·조건명만 쓰고, 채우면 끝나는 공고 수가 많은 순으로 최대 3개. 0건 항목은 제외. */
	@Test
	void companyUsesOnlyInputCountsAndNames() {
		when(required.requiredInformation(user, company)).thenReturn(info());
		var prompts = service.prompts(user, company, "company", null);
		assertThat(prompts).hasSize(3);
		assertThat(prompts.getFirst().prompt()).isEqualTo("회사 규모만 입력하면 확인할 수 있는 공고가 3건 있어요. 지금 같이 채워 볼까요?");
		assertThat(prompts.get(1).prompt()).startsWith("본사 소재지만 입력하면").contains("1건");
		assertThat(prompts.get(2).prompt()).isEqualTo("직접생산확인서 정보가 없어 아직 확인하지 못한 공고가 2건 있어요. 지금 같이 채워 볼까요?");
		assertThat(prompts).allSatisfy(p -> {
			assertThat(p.basis()).isEqualTo("REQUIRED_INFORMATION");
			assertThat(p.request()).isNotBlank();
			assertThat(p.prompt()).doesNotContain("매출액");
		});
		assertThat(prompts).extracting(SuggestedPromptService.Prompt::key).doesNotHaveDuplicates();
		verify(required).requiredInformation(user, company);
		verifyNoInteractions(preparations);
	}

	/** 공고 화면: 그 공고가 걸린 항목·원문 확인 조건만. 다른 공고의 항목은 넣지 않는다. */
	@Test
	void noticeOnlyItemsForThatNotice() {
		when(required.requiredInformation(user, company)).thenReturn(info());
		var prompts = service.prompts(user, company, "notice", notice);
		assertThat(prompts).extracting(SuggestedPromptService.Prompt::prompt).containsExactly(
			"이 공고에는 직접생산확인서 조건이 있어요. 보유하고 계신가요?",
			"이 공고에는 원문을 직접 확인해야 하는 조건이 있어요. 같이 살펴볼까요?");
		assertThat(prompts.get(1).basis()).isEqualTo("NOTICE_SOURCE_CHECK");
		assertThat(prompts).allSatisfy(p -> assertThat(p.key()).contains(notice.toString()));
	}

	@Test
	void noticeMatchesParentNoticeId() {
		var parentRef = new NoticeRef(other, notice, "공고", null, true, null);
		when(required.requiredInformation(user, company)).thenReturn(new RequiredInformationResult(1L,
			List.of(new Item("COMPANY_SIZE:SMALL", "COMPANY_SIZE", "f", null, List.of(), null, 1, 1, List.of(parentRef))), List.of()));
		assertThat(service.prompts(user, company, "notice", notice)).singleElement()
			.extracting(SuggestedPromptService.Prompt::prompt).asString().startsWith("이 공고는 회사 규모 정보가 없어");
	}

	/** 참여 준비: 남은 필수 서류가 있는 준비만, 긴 제목은 자른다. 완료된 준비는 넣지 않는다. */
	@Test
	void preparationRemainingRequiredDocuments() {
		var longTitle = "가".repeat(40);
		var list = List.of(summary(notice, longTitle, 5, 2), summary(other, "끝난 준비", 3, 3));
		when(preparations.list(user, company, "IN_PROGRESS")).thenReturn(list);
		var prompts = service.prompts(user, company, "prepare", null);
		assertThat(prompts).singleElement().satisfies(p -> {
			assertThat(p.prompt()).isEqualTo("'" + "가".repeat(30) + "…' 준비에서 필수 서류가 3개 남았어요. 남은 서류를 같이 확인해 볼까요?");
			assertThat(p.basis()).isEqualTo("PREPARATION");
		});
		assertThat(service.prompts(user, company, "prepare", other)).isEmpty();
	}

	/** 홈: 필요 정보 2개 + 준비 1개. */
	@Test
	void homeMixesSources() {
		when(required.requiredInformation(user, company)).thenReturn(info());
		var list = List.of(summary(notice, "용역", 2, 0));
		when(preparations.list(user, company, "IN_PROGRESS")).thenReturn(list);
		var prompts = service.prompts(user, company, "home", null);
		assertThat(prompts).extracting(SuggestedPromptService.Prompt::basis)
			.containsExactly("REQUIRED_INFORMATION", "REQUIRED_INFORMATION", "PREPARATION");
		assertThat(prompts.getFirst().key()).startsWith("home:");
	}

	@Test
	void emptyInputGivesNoPrompts() {
		when(required.requiredInformation(user, company)).thenReturn(new RequiredInformationResult(null, List.of(), List.of()));
		when(preparations.list(user, company, "IN_PROGRESS")).thenReturn(List.of());
		assertThat(service.prompts(user, company, "home", null)).isEmpty();
	}

	/** 자격 충족을 단정하는 표현이 없다. */
	@Test
	void neverAssertsEligibility() {
		when(required.requiredInformation(user, company)).thenReturn(info());
		var list = List.of(summary(notice, "용역", 2, 0));
		when(preparations.list(user, company, "IN_PROGRESS")).thenReturn(list);
		Pattern forbidden = Pattern.compile("충족|자격이 있|참여할 수 있|적격|합격|선정");
		for (String page : List.of("home", "company", "prepare"))
			assertThat(service.prompts(user, company, page, null)).allSatisfy(p -> {
				assertThat(forbidden.matcher(p.prompt()).find()).isFalse();
				assertThat(p.prompt().length()).isLessThanOrEqualTo(120);
			});
		assertThat(service.prompts(user, company, "notice", notice))
			.allSatisfy(p -> assertThat(forbidden.matcher(p.prompt()).find()).isFalse());
	}

	@Test
	void rejectsBadPageAndMissingNotice() {
		assertThatThrownBy(() -> service.prompts(user, company, "x", null)).isInstanceOf(BusinessException.class);
		assertThatThrownBy(() -> service.prompts(user, company, "notice", null)).isInstanceOf(BusinessException.class);
		verifyNoInteractions(required, preparations);
	}

	/** 권한 거절(회사 미연결)은 입력 서비스의 예외를 그대로 낸다. */
	@Test
	void membershipFailurePropagates() {
		var denied = new BusinessException(a509.sai42.common.exception.CommonErrorCode.COMPANY_ACCESS_DENIED);
		when(required.requiredInformation(user, company)).thenThrow(denied);
		assertThatThrownBy(() -> service.prompts(user, company, "company", null)).isSameAs(denied);
	}

	@Test
	void httpBindingAndShape() throws Exception {
		when(required.requiredInformation(user, company)).thenReturn(info());
		mvc.perform(get("/api/v1/conversations/suggested-prompts").param("companyId", company.toString())
				.param("page", "notice").param("noticeId", notice.toString()))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data[0].key").exists())
			.andExpect(jsonPath("$.data[0].prompt").exists())
			.andExpect(jsonPath("$.data[0].request").exists())
			.andExpect(jsonPath("$.data[0].basis").value("REQUIRED_INFORMATION"));
	}

	/** HTTP 상태: 잘못된 page·공고 화면 noticeId 누락 422(입력 서비스 미호출), 미연결·관리자 후보 403. */
	@Test
	void httpStatusForInvalidPageAndUnconnectedCompany() throws Exception {
		String path = "/api/v1/conversations/suggested-prompts";
		mvc.perform(get(path).param("companyId", company.toString()).param("page", "nope"))
			.andExpect(status().is(422)).andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
		mvc.perform(get(path).param("companyId", company.toString()).param("page", "notice"))
			.andExpect(status().is(422));
		verifyNoInteractions(required, preparations);

		when(required.requiredInformation(user, company))
			.thenThrow(new BusinessException(a509.sai42.common.exception.CommonErrorCode.COMPANY_ACCESS_DENIED));
		mvc.perform(get(path).param("companyId", company.toString()).param("page", "company"))
			.andExpect(status().isForbidden()).andExpect(jsonPath("$.error.code").value("COMPANY_ACCESS_DENIED"));

		when(preparations.list(user, company, "IN_PROGRESS"))
			.thenThrow(new BusinessException(a509.sai42.common.exception.CommonErrorCode.AFFILIATION_VERIFICATION_REQUIRED));
		mvc.perform(get(path).param("companyId", company.toString()).param("page", "prepare"))
			.andExpect(status().isForbidden()).andExpect(jsonPath("$.error.code").value("AFFILIATION_VERIFICATION_REQUIRED"));
	}
}
