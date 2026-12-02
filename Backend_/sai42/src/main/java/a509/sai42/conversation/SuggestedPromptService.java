package a509.sai42.conversation;

import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import a509.sai42.analysis.api.AnalysisNoticeSource;
import a509.sai42.analysis.api.RequiredInformationResult;
import a509.sai42.analysis.service.RequiredInformationQueryService;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.conversation.SuggestedPromptWriter.Candidate;
import a509.sai42.notice.preparation.PreparationService;
import a509.sai42.notice.preparation.PreparationViews;

/**
 * 대화방 없이 화면 맥락으로 "먼저 말 거는" 제안 질문을 만든다(FE 요청 11-16).
 * <ul>
 *   <li>입력은 기존 정형 API의 결과만 쓴다: 회사 단위 필요 정보(§14), 참여 준비 목록. 두 서비스가 각자 회사 연결을 확인한다.</li>
 *   <li>여기서 만든 규칙 기반 후보(항목 이름·건수)를 {@link SuggestedPromptWriter}가 LLM으로 상황에 맞게 고르고 다시 쓴다.
 *       LLM이 꺼져 있거나 아직 생성 전·실패·검증 탈락이면 규칙 문장을 그대로 쓴다.</li>
 *   <li>자격 충족을 단정하지 않는다. "확인할 수 있다/확인하지 못했다"만 말한다.</li>
 *   <li>로그는 화면·제안 수만 남긴다. 문장·입력값은 남기지 않는다.</li>
 * </ul>
 */
@Service
public class SuggestedPromptService {
	static final int LIMIT = 3;
	static final int TITLE_MAX = 30;
	/** LLM이 고를 수 있게 넘기는 후보 수 상한. */
	static final int CANDIDATE_LIMIT = 6;
	static final Set<String> PAGES = Set.of("home", "notice", "prepare", "company");
	private static final Logger log = LoggerFactory.getLogger(SuggestedPromptService.class);

	/** @param basis REQUIRED_INFORMATION · NOTICE_SOURCE_CHECK · PREPARATION */
	public record Prompt(String key, String prompt, String request, String basis) {
	}

	private final RequiredInformationQueryService requiredInformation;
	private final PreparationService preparations;
	private final SuggestedPromptWriter writer;

	@Autowired
	public SuggestedPromptService(RequiredInformationQueryService requiredInformation, PreparationService preparations,
			SuggestedPromptWriter writer) {
		this.requiredInformation = requiredInformation;
		this.preparations = preparations;
		this.writer = writer;
	}

	/** 규칙 기반만(LLM 없음). */
	SuggestedPromptService(RequiredInformationQueryService requiredInformation, PreparationService preparations) {
		this(requiredInformation, preparations, null);
	}

	public List<Prompt> prompts(UUID user, UUID company, String page, UUID notice) {
		List<Candidate> candidates = candidates(user, company, page, notice);
		List<Prompt> result;
		if (writer != null && writer.enabled()) {
			result = writer.write(company, page, notice, candidates);
		} else {
			result = candidates.stream().map(Candidate::rule).toList();
		}
		List<Prompt> limited = result.size() > LIMIT ? List.copyOf(result.subList(0, LIMIT)) : List.copyOf(result);
		log.info("suggested-prompts page={} count={}", page, limited.size());
		return limited;
	}

	List<Candidate> candidates(UUID user, UUID company, String page, UUID notice) {
		if (company == null) throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
		if (page == null || !PAGES.contains(page)) throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
		if ("notice".equals(page) && notice == null) throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
		List<Candidate> result = switch (page) {
			case "notice" -> noticePrompts(requiredInformation.requiredInformation(user, company), notice);
			case "prepare" -> preparationPrompts(preparations.list(user, company, "IN_PROGRESS"), notice);
			case "company" -> companyPrompts(requiredInformation.requiredInformation(user, company), "company");
			default -> home(user, company);
		};
		return result.size() > CANDIDATE_LIMIT ? List.copyOf(result.subList(0, CANDIDATE_LIMIT)) : List.copyOf(result);
	}

	private List<Candidate> home(UUID user, UUID company) {
		List<Candidate> info = companyPrompts(requiredInformation.requiredInformation(user, company), "home");
		List<Candidate> prepared = preparationPrompts(preparations.list(user, company, "IN_PROGRESS"), null);
		// 홈은 필요 정보 상위 2개 + 진행 중 준비 1개가 앞에 오도록 섞어 한 종류로 채우지 않는다. 나머지는 LLM 선택용 후보.
		List<Candidate> out = new ArrayList<>(info.subList(0, Math.min(2, info.size())));
		if (!prepared.isEmpty()) out.add(prepared.getFirst());
		out.addAll(info.subList(Math.min(2, info.size()), info.size()));
		if (prepared.size() > 1) out.addAll(prepared.subList(1, prepared.size()));
		return out;
	}

	static List<Candidate> companyPrompts(RequiredInformationResult info, String page) {
		if (info == null) return List.of();
		return info.items().stream()
			.filter(i -> i.noticeCount() > 0)
			.sorted(Comparator.comparingInt(RequiredInformationResult.Item::resolvesNoticeCount).reversed()
				.thenComparing(Comparator.comparingInt(RequiredInformationResult.Item::noticeCount).reversed()))
			.map(i -> companyPrompt(i, page))
			.toList();
	}

	private static Candidate companyPrompt(RequiredInformationResult.Item item, String page) {
		String label = label(item);
		boolean resolves = item.resolvesNoticeCount() > 0;
		int count = resolves ? item.resolvesNoticeCount() : item.noticeCount();
		String prompt = resolves
			? label + "만 입력하면 확인할 수 있는 공고가 " + count + "건 있어요. 지금 같이 채워 볼까요?"
			: label + " 정보가 없어 아직 확인하지 못한 공고가 " + count + "건 있어요. 지금 같이 채워 볼까요?";
		String request = label + " 정보를 채우려면 무엇을 준비해야 하고, 어떤 공고를 확인할 수 있나요?";
		return candidate(new Prompt(page + ":REQUIRED_INFORMATION:" + item.key() + ":" + (resolves ? "R" : "N") + count, prompt, request,
			"REQUIRED_INFORMATION"), label, count);
	}

	static List<Candidate> noticePrompts(RequiredInformationResult info, UUID notice) {
		if (info == null) return List.of();
		List<Candidate> out = new ArrayList<>();
		for (var item : info.items()) {
			if (!mentions(item.notices(), notice)) continue;
			String label = label(item);
			if ("CERTIFICATION".equals(item.category()) && !item.targets().isEmpty()) {
				out.add(candidate(new Prompt("notice:" + notice + ":REQUIRED_INFORMATION:" + item.key(),
					"이 공고에는 " + label + " 조건이 있어요. 보유하고 계신가요?",
					"이 공고의 " + label + " 조건은 무엇이고, 어떤 자료로 확인하나요?", "REQUIRED_INFORMATION"), label));
			} else {
				out.add(candidate(new Prompt("notice:" + notice + ":REQUIRED_INFORMATION:" + item.key(),
					"이 공고는 " + label + " 정보가 없어 아직 확인하지 못한 필수 조건이 있어요. 지금 같이 채워 볼까요?",
					"이 공고에서 " + label + " 정보가 필요한 조건은 무엇인가요?", "REQUIRED_INFORMATION"), label));
			}
		}
		if (info.unclassified().stream().anyMatch(u -> mentions(u.notices(), notice))) {
			out.add(candidate(new Prompt("notice:" + notice + ":NOTICE_SOURCE_CHECK",
				"이 공고에는 원문을 직접 확인해야 하는 조건이 있어요. 같이 살펴볼까요?",
				"이 공고에서 원문 확인이 필요한 조건을 알려주세요.", "NOTICE_SOURCE_CHECK"), "원문"));
		}
		return out;
	}

	static List<Candidate> preparationPrompts(List<PreparationViews.Summary> list, UUID notice) {
		if (list == null) return List.of();
		return list.stream()
			.filter(s -> notice == null || notice.equals(s.noticeId()))
			.filter(s -> s.requiredCount() - s.completedRequiredCount() > 0)
			.map(s -> {
				int remaining = s.requiredCount() - s.completedRequiredCount();
				String title = title(s.title());
				return candidate(new Prompt("prepare:PREPARATION:" + s.preparationId() + ":" + remaining,
					"'" + title + "' 준비에서 필수 서류가 " + remaining + "개 남았어요. 남은 서류를 같이 확인해 볼까요?",
					"'" + title + "' 참여 준비에서 아직 남은 필수 서류와 준비 방법을 알려주세요.", "PREPARATION"), title, remaining);
			})
			.toList();
	}

	/** 허용 숫자 = 후보 건수 + 라벨(공고 제목 등)에 이미 들어 있는 숫자. */
	private static Candidate candidate(Prompt rule, String label, int... counts) {
		Set<String> numbers = new HashSet<>();
		for (int c : counts) numbers.add(Integer.toString(c));
		var m = SuggestedPromptWriter.NUMBER.matcher(label);
		while (m.find()) numbers.add(m.group());
		return new Candidate(rule, label, numbers);
	}

	private static boolean mentions(List<RequiredInformationResult.NoticeRef> refs, UUID notice) {
		return refs.stream().anyMatch(r -> notice.equals(r.noticeId()) || notice.equals(r.parentNoticeId()));
	}

	/** 화면 문구. 인증은 대상 이름(예: 직접생산확인서)을 그대로 쓰고, 여러 개(OR)면 "·"로 잇는다. */
	static String label(RequiredInformationResult.Item item) {
		List<String> names = item.targets().stream().map(AnalysisNoticeSource.Target::name)
			.filter(n -> n != null && !n.isBlank()).distinct().toList();
		return switch (item.category()) {
			case "CERTIFICATION" -> names.isEmpty() ? "인증" : String.join("·", names);
			case "COMPANY_SIZE" -> "회사 규모";
			case "ANNUAL_REVENUE" -> "매출액";
			case "PERFORMANCE" -> "수행 실적";
			case "INDUSTRY_LICENSE" -> "업종·면허";
			case "REGION" -> "본사 소재지";
			default -> "회사";
		};
	}

	private static String title(String title) {
		if (title == null || title.isBlank()) return "공고";
		String t = title.strip();
		return t.length() <= TITLE_MAX ? t : t.substring(0, TITLE_MAX) + "…";
	}
}
