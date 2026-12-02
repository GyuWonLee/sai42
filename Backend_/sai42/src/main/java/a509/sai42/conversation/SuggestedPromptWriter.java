package a509.sai42.conversation;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 제안 질문 문장을 LLM이 상황에 맞게 고르고 쓴다(FE 요청 11-16, 사용자 결정 "LLM으로").
 * <ul>
 *   <li>입력은 규칙 기반 후보(사실: 항목 이름·건수)뿐이다. 원문·회사 값·개인정보는 넣지 않는다.</li>
 *   <li>화면을 막지 않는다: 캐시에 있으면 즉시, 없으면 규칙 문장을 돌려주고 생성은 뒤에서 한다. 다음 같은 입력부터 LLM 문장이 나간다.</li>
 *   <li>캐시 키 = 회사·화면·공고·후보 사실 해시. 데이터가 바뀌면 새로 만든다.</li>
 *   <li>예산: 회사·일 단위 호출 수({@code ai_chat_budgets}, 키 {@code suggested-prompt:company:<id>}). 대화 예산과 섞이지 않는다.</li>
 *   <li>검증: JSON·후보 ID·길이, 후보에 없는 숫자, 항목 이름 누락, 자격 단정 표현이면 그 항목은 규칙 문장으로 대체한다.</li>
 *   <li>로그는 결과 종류·건수·토큰 수만. 문장·입력은 남기지 않는다.</li>
 * </ul>
 * 기본 OFF({@code sai42.chat.prompt-llm.enabled}). 주소·키는 분석 LLM 설정({@code sai42.analysis.llm.*})을 같이 쓴다.
 */
@Component
public class SuggestedPromptWriter {
	private static final Logger log = LoggerFactory.getLogger(SuggestedPromptWriter.class);
	static final Pattern NUMBER = Pattern.compile("\\d+");
	static final Pattern FORBIDDEN = Pattern.compile("충족|자격이 있|자격을 갖|참여할 수 있|참여 가능|적격|합격|선정|낙찰|보장|확실");
	static final int PROMPT_MAX = 120, REQUEST_MAX = 150, CACHE_MAX = 5000;
	static final Duration CACHE_TTL = Duration.ofHours(24), FALLBACK_TTL = Duration.ofHours(1);

	/** LLM에 넘기는 후보. {@code label}은 문장에 반드시 남아야 하는 항목 이름, {@code numbers}는 문장에 쓸 수 있는 숫자. */
	public record Candidate(SuggestedPromptService.Prompt rule, String label, Set<String> numbers) {
		public Candidate {
			numbers = Set.copyOf(numbers);
		}
	}

	/** 공급자 호출. 시험에서 바꿔 끼운다. 반환은 {@code choices[0].message.content} 원문과 토큰 수. */
	interface Provider {
		Reply complete(String system, String user) throws Exception;
	}

	record Reply(String content, Integer inputTokens, Integer outputTokens) {
	}

	private record Entry(List<SuggestedPromptService.Prompt> prompts, long expiresAt) {
	}

	private final boolean enabled;
	private final long dailyCalls;
	private final JdbcClient db;
	private final JsonMapper json;
	private final Provider provider;
	private final Clock clock;
	private final Executor executor;
	private final Map<String, Entry> cache = new ConcurrentHashMap<>();
	private final Set<String> inFlight = ConcurrentHashMap.newKeySet();

	@Autowired
	public SuggestedPromptWriter(@Value("${sai42.chat.prompt-llm.enabled:false}") boolean enabled,
			@Value("${sai42.chat.prompt-llm.model:${sai42.gms.chat-model:}}") String model,
			@Value("${sai42.chat.prompt-llm.timeout:20s}") Duration timeout,
			@Value("${sai42.chat.prompt-llm.max-output-tokens:800}") int maxOutputTokens,
			@Value("${sai42.chat.prompt-llm.company-daily-calls:20}") long dailyCalls,
			@Value("${sai42.analysis.llm.base-url:}") String baseUrl,
			@Value("${sai42.analysis.llm.path:/v1/chat/completions}") String path,
			@Value("${sai42.analysis.llm.api-key:}") String apiKey,
			JdbcClient db, JsonMapper json) {
		this(enabled && !baseUrl.isBlank() && !apiKey.isBlank(), dailyCalls, db, json,
			http(baseUrl, path, apiKey, model == null || model.isBlank() ? "gpt-6-luna" : model, timeout, maxOutputTokens, json), Clock.systemUTC(),
			new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(50), r -> {
				Thread t = new Thread(r, "suggested-prompt-llm");
				t.setDaemon(true);
				return t;
			}, new ThreadPoolExecutor.AbortPolicy()));
		if (enabled && !this.enabled) log.warn("suggested-prompt llm enabled but analysis llm base-url/api-key missing; rule only");
	}

	SuggestedPromptWriter(boolean enabled, long dailyCalls, JdbcClient db, JsonMapper json, Provider provider, Clock clock, Executor executor) {
		this.enabled = enabled;
		this.dailyCalls = dailyCalls;
		this.db = db;
		this.json = json;
		this.provider = provider;
		this.clock = clock;
		this.executor = executor;
	}

	public boolean enabled() {
		return enabled;
	}

	/** 캐시에 있으면 LLM 문장, 없으면 규칙 문장(생성은 뒤에서 시작). */
	public List<SuggestedPromptService.Prompt> write(UUID company, String page, UUID notice, List<Candidate> candidates) {
		List<SuggestedPromptService.Prompt> rule = candidates.stream().map(Candidate::rule).toList();
		if (!enabled || candidates.isEmpty()) return rule;
		String key = cacheKey(company, page, notice, candidates);
		Entry hit = cache.get(key);
		long now = clock.millis();
		if (hit != null && hit.expiresAt() > now) {
			log.info("suggested-prompts llm outcome=CACHE count={}", hit.prompts().size());
			return hit.prompts();
		}
		if (inFlight.add(key)) {
			try {
				executor.execute(() -> {
					try {
						generate(key, company, page, candidates);
					} finally {
						inFlight.remove(key);
					}
				});
			} catch (RejectedExecutionException busy) {
				inFlight.remove(key);
			}
		}
		return rule;
	}

	void generate(String key, UUID company, String page, List<Candidate> candidates) {
		if (!reserve(company)) {
			log.info("suggested-prompts llm outcome=BUDGET_EXCEEDED");
			return;
		}
		Reply reply;
		try {
			reply = provider.complete(SYSTEM, userPrompt(page, candidates));
		} catch (Exception failure) {
			log.info("suggested-prompts llm outcome=PROVIDER_FAILED kind={}", failure.getClass().getSimpleName());
			return;
		}
		var result = validate(reply.content(), candidates);
		long valid = result.stream().filter(p -> candidates.stream().noneMatch(c -> c.rule() == p)).count();
		log.info("suggested-prompts llm outcome={} llmItems={} count={} inputTokens={} outputTokens={}",
			valid == 0 ? "FALLBACK_INVALID" : "GENERATED", valid, result.size(), reply.inputTokens(), reply.outputTokens());
		if (cache.size() >= CACHE_MAX) cache.clear();
		// 검증 탈락은 규칙 문장을 1시간만 보관해 예산을 아끼면서 다시 시도할 기회를 둔다.
		long ttl = valid == 0 ? FALLBACK_TTL.toMillis() : CACHE_TTL.toMillis();
		cache.put(key, new Entry(result, clock.millis() + ttl));
	}

	/** 회사·일 단위 호출 1회 예약. 상한이면 false. */
	boolean reserve(UUID company) {
		String budget = "suggested-prompt:company:" + company;
		LocalDate day = LocalDate.now(clock.withZone(ZoneId.of("Asia/Seoul")));
		db.sql("INSERT INTO ai_chat_budgets(budget_key,budget_day) VALUES(:key,:day) ON CONFLICT DO NOTHING").param("key", budget).param("day", day).update();
		return db.sql("UPDATE ai_chat_budgets SET reserved_units=reserved_units+1 WHERE budget_key=:key AND budget_day=:day AND reserved_units<:limit")
			.param("key", budget).param("day", day).param("limit", dailyCalls).update() == 1;
	}

	/**
	 * LLM이 고른 순서대로 검증을 통과한 항목은 LLM 문장, 통과 못 한 항목은 규칙 문장. LLM이 고르지 않은 후보는 뒤에 붙이지 않는다
	 * (상황에 맞는 것만 고르는 것이 목적). 아무것도 통과하지 못하면 규칙 문장 전체.
	 */
	List<SuggestedPromptService.Prompt> validate(String content, List<Candidate> candidates) {
		Map<String, Candidate> byId = new LinkedHashMap<>();
		for (int i = 0; i < candidates.size(); i++) byId.put("c" + (i + 1), candidates.get(i));
		List<SuggestedPromptService.Prompt> out = new ArrayList<>();
		Set<String> used = new HashSet<>();
		boolean anyValid = false;
		try {
			JsonNode items = json.readTree(content).path("prompts");
			if (!items.isArray()) return rules(candidates);
			for (JsonNode item : items) {
				if (out.size() >= SuggestedPromptService.LIMIT) break;
				String id = item.path("id").asString("");
				Candidate c = byId.get(id);
				if (c == null || !used.add(id)) continue;
				String prompt = item.path("prompt").asString("").strip(), request = item.path("request").asString("").strip();
				if (ok(prompt, PROMPT_MAX, c, true) && ok(request, REQUEST_MAX, c, false)) {
					out.add(new SuggestedPromptService.Prompt(c.rule().key(), prompt, request, c.rule().basis()));
					anyValid = true;
				} else out.add(c.rule());
			}
		} catch (RuntimeException unreadable) {
			return rules(candidates);
		}
		return anyValid ? List.copyOf(out) : rules(candidates);
	}

	private static List<SuggestedPromptService.Prompt> rules(List<Candidate> candidates) {
		return candidates.stream().map(Candidate::rule).limit(SuggestedPromptService.LIMIT).toList();
	}

	static boolean ok(String text, int max, Candidate c, boolean needsLabel) {
		if (text.length() < 5 || text.length() > max || text.contains("\n") || FORBIDDEN.matcher(text).find()) return false;
		var m = NUMBER.matcher(text);
		while (m.find()) if (!c.numbers().contains(m.group())) return false;
		return !needsLabel || c.label() == null || text.contains(c.label());
	}

	static final String SYSTEM = """
		너는 공공조달 입찰 준비 서비스의 대화 도우미다. 사용자가 화면에 머물 때 먼저 건넬 짧은 질문 말풍선을 만든다.
		규칙:
		- 주어진 후보(candidates)만 사용한다. 후보에 없는 사실·건수·조건명·서류명을 만들지 않는다.
		- 숫자는 후보 facts에 있는 숫자만 그대로 쓴다. 숫자를 계산하거나 바꾸지 않는다.
		- prompt에는 후보의 label을 글자 그대로 포함한다.
		- 자격 충족·참여 가능·선정을 단정하거나 약속하지 않는다. "확인할 수 있다/아직 확인하지 못했다"처럼 말한다.
		- 화면(page)에 가장 도움이 되는 후보를 골라 중요한 순서로 최대 3개. 상관없는 후보는 빼도 된다.
		- prompt: 말풍선 문장, 한국어 존댓말, 120자 이내, 한 줄. 끝은 제안·질문으로.
		- request: 사용자가 누르면 대화로 보낼 질문, 사용자 입장의 한국어 한 문장, 150자 이내.
		- 출력은 JSON 하나: {"prompts":[{"id":"c1","prompt":"...","request":"..."}]}
		""";

	String userPrompt(String page, List<Candidate> candidates) {
		List<Map<String, Object>> list = new ArrayList<>();
		for (int i = 0; i < candidates.size(); i++) {
			var c = candidates.get(i);
			Map<String, Object> item = new LinkedHashMap<>();
			item.put("id", "c" + (i + 1));
			item.put("basis", c.rule().basis());
			item.put("label", c.label());
			item.put("facts", c.rule().prompt());
			item.put("allowedNumbers", new TreeSet<>(c.numbers()));
			list.add(item);
		}
		return json.writeValueAsString(Map.of("page", page, "candidates", list));
	}

	static String cacheKey(UUID company, String page, UUID notice, List<Candidate> candidates) {
		StringBuilder s = new StringBuilder().append(company).append('|').append(page).append('|').append(notice);
		for (var c : candidates) s.append('|').append(c.rule().key()).append('|').append(c.rule().prompt());
		return ChatPolicy.hash(s.toString());
	}

	private static Provider http(String baseUrl, String path, String apiKey, String model, Duration timeout, int maxOutputTokens, JsonMapper json) {
		HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER)
			.version(HttpClient.Version.HTTP_1_1).build();
		return (system, user) -> {
			Map<String, Object> body = new LinkedHashMap<>();
			body.put("model", model);
			body.put("messages", List.of(Map.of("role", "system", "content", system), Map.of("role", "user", "content", user)));
			// 실 GMS는 max_tokens·temperature:0을 400으로 거절한다(분석 클라이언트 실측). 출력 상한은 max_completion_tokens.
			body.put("max_completion_tokens", maxOutputTokens);
			body.put("response_format", Map.of("type", "json_object"));
			body.put("store", false);
			var request = HttpRequest.newBuilder(URI.create(baseUrl.replaceAll("/+$", "") + path)).timeout(timeout)
				.header("Content-Type", "application/json").header("Authorization", "Bearer " + apiKey)
				.POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body), StandardCharsets.UTF_8)).build();
			var response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			if (response.statusCode() != 200) throw new IllegalStateException("HTTP " + response.statusCode());
			JsonNode root = json.readTree(response.body());
			JsonNode usage = root.path("usage");
			return new Reply(root.path("choices").path(0).path("message").path("content").asString(""),
				usage.path("prompt_tokens").isNumber() ? usage.path("prompt_tokens").asInt() : null,
				usage.path("completion_tokens").isNumber() ? usage.path("completion_tokens").asInt() : null);
		};
	}
}
