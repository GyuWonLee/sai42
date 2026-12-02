package a509.sai42.analysis.taskfit.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.taskfit.integration.TaskMatchClient.EvidenceSource;
import a509.sai42.analysis.taskfit.integration.TaskMatchClient.Project;
import a509.sai42.analysis.taskfit.integration.TaskMatchClient.Request;
import a509.sai42.analysis.taskfit.integration.TaskMatchClient.Task;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.idempotency.RequestHasher;
import a509.sai42.company.api.PerformanceRecord;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 9.6 요청 전체 바이트 실측(AI·인프라 리뷰 후속). 바뀐 실적 설명(기관 이름표 + NTIS 연구 목표·내용·키워드, 잘리면 " (일부)")을 넣은
 * 요청을 실제 조립 코드로 만들어 세 본문을 따로 잰다.
 * <ol>
 *   <li><b>prepare</b>(BE3 → AI {@code POST /internal/v1/task-matches/prepare}): {@link TaskMatchWire#prepareRequest}를
 *       {@link RestTaskMatchAiEndpoint}와 같은 {@code new JsonMapper().writeValueAsBytes}로 직렬화한 바이트. <b>실측</b>.</li>
 *   <li><b>GMS 송신</b>({@link TaskMatchWireBytes#of}(modelRequest)): modelRequest는 AI가 만든다. AI 1.2 표본
 *       ({@code fixtures/adopted/prepare.response.json}·{@code model-request.bin})과 같은 모양(고정 system 프롬프트 + user 메시지에 고정 입력
 *       compact JSON 문자열)으로 만들어 BE3 실제 송신 경로({@link TaskMatchWire#prepared})로 바이트를 얻는다. <b>추정</b>
 *       (방식은 표본으로 보정: 표본 고정 입력으로 만든 바이트 길이가 {@code model-request.bin}과 같아야 한다). AI 쪽 개인정보 가림({@code [PII:*]})은 반영하지 않는다.</li>
 *   <li><b>finish</b>(BE3 → AI {@code POST /internal/v1/task-matches}): {@link TaskMatchWire#validateRequest} 바이트. 요청 부분은 <b>실측</b>,
 *       안에 든 GMS 응답({@code modelResponse})은 대역이다(대표: 과업마다 사유 300자, 최악: {@code max_completion_tokens=8000}을 넉넉히 넘는 64 KB 본문).</li>
 * </ol>
 * 한도: 요청 1,000,000 B(원장 TASK_MATCH {@code requestMaxBytes}가 GMS 송신 바이트에 적용, AI 송신 보호), 응답 1 MiB(원장 {@code responseMaxBytes}).
 * BE3의 송신 전 검사({@link LedgerTaskMatchClient#requireWithinContractLimits})는 칸별 계약 상한만 보고 전체 바이트는 보지 않는다.
 * 결과 표는 표준 출력으로 남겨 시험 보고서에 보이게 한다.
 */
class TaskMatchRequestSizeMeasurementTest {

	static final int REQUEST_LIMIT = 1_000_000;
	static final int RESPONSE_LIMIT = 1_048_576;
	static final String MODEL = "gpt-6.1-sol";
	static final JsonMapper JSON = new JsonMapper();
	static final TaskMatchWire WIRE = new TaskMatchWire(JSON);

	// ---------- 실제 실적 설명 조립(OperationalTaskFitInputs.projectDescription, 패키지 전용이라 리플렉션으로 부른다) ----------

	static final Method PROJECT_DESCRIPTION;
	static {
		try {
			PROJECT_DESCRIPTION = Class.forName("a509.sai42.analysis.worker.OperationalTaskFitInputs")
				.getDeclaredMethod("projectDescription", PerformanceRecord.class);
			PROJECT_DESCRIPTION.setAccessible(true);
		} catch (ReflectiveOperationException ex) {
			throw new ExceptionInInitializerError(ex);
		}
	}

	static String description(PerformanceRecord record) {
		try {
			return (String) PROJECT_DESCRIPTION.invoke(null, record);
		} catch (ReflectiveOperationException ex) {
			throw new IllegalStateException(ex);
		}
	}

	// ---------- 표본 글 ----------

	static final String[] TITLES = {
		"지능형 공공데이터 통합 검색 플랫폼 구축 사업", "차세대 전자조달 시스템 고도화 및 유지관리 용역", "인공지능 기반 민원 상담 챗봇 개발",
		"스마트시티 통합 플랫폼 데이터 허브 구축", "공공기관 클라우드 전환 컨설팅 및 이행 사업", "빅데이터 분석 기반 행정 의사결정 지원 시스템 개발",
	};
	static final String RESEARCH = "공공 데이터 수집과 의미 기반 검색 엔진을 개발하고 검색 품질 평가 체계를 구축하여 행정 서비스에 적용하는 연구로서 "
		+ "대규모 언어모델을 활용한 질의 이해와 문서 요약 기술을 고도화하고 실증 환경에서 정확도와 응답 시간을 검증한다 ";

	/** 한글 위주 n자(코드 포인트). 한글은 UTF-8 3바이트라 같은 글자 수에서 가장 큰 쪽이다. */
	static String korean(int length) {
		StringBuilder b = new StringBuilder();
		while (b.length() < length) b.append(RESEARCH);
		b.setLength(length);
		b.setCharAt(length - 1, '다'); // 끝 공백이 strip으로 빠지지 않게
		return b.toString();
	}

	static String allHangul(int length) {
		return "가".repeat(length);
	}

	static long seq = 1;

	static UUID id() {
		return new UUID(0x5a1e_0000_0000_0000L, seq++);
	}

	static Set<UUID> ids(int n) {
		Set<UUID> ids = new LinkedHashSet<>();
		for (int i = 0; i < n; i++) ids.add(id());
		return ids;
	}

	static PerformanceRecord procurement(String title, String agency) {
		return new PerformanceRecord(id(), PerformanceRecord.PerformanceType.PROCUREMENT_CONTRACT, title, agency, null, null, null, null,
			"G2B_CONTRACT", "PUBLIC_SOURCE_CONFIRMED");
	}

	static PerformanceRecord ntis(String title, String agency, int goal, int summary, List<String> keywords) {
		var research = new PerformanceRecord.ResearchDetails(korean(goal), true, korean(summary), true, keywords);
		return new PerformanceRecord(id(), PerformanceRecord.PerformanceType.RND_PROJECT, title, agency, null, null, null, null,
			"NTIS_PROJECT", "PUBLIC_SOURCE_CONFIRMED", null, null, PerformanceRecord.AmountScope.UNKNOWN, PerformanceRecord.AmountBasis.NONE,
			null, null, List.of(), null, null, null, null, null, null, null, research, PerformanceRecord.AgencyKind.ORDER_AGENCY);
	}

	static Project project(PerformanceRecord r, int evidence) {
		return new Project(r.recordId(), r.title(), description(r), r.sourceType(), ids(evidence));
	}

	static Task task(String text, int evidence) {
		return new Task(id(), text, ids(evidence), EvidenceSource.ADOPTED_013);
	}

	static Request request(List<Task> tasks, List<Project> projects) {
		return new Request(id(), DataBasis.COMPANY_SHARED, id(), 3, id(), tasks, projects, true, null);
	}

	static List<String> keywords(int korean, int english) {
		List<String> words = new ArrayList<>();
		for (int i = 0; i < korean; i++) words.add("의미기반검색기술" + i);
		for (int i = 0; i < english; i++) words.add("semantic retrieval " + i);
		return words;
	}

	// ---------- 세 본문 ----------

	/** prepare 본문: RestTaskMatchAiEndpoint와 같은 직렬화. */
	static int prepareBytes(Request request) {
		return JSON.writeValueAsBytes(WIRE.prepareRequest("size-measure", MODEL, request)).length;
	}

	/** finish 본문: 보관 GMS 응답(대역)을 넣은 검증 요청. */
	static int finishBytes(Request request, JsonNode modelResponse) {
		return JSON.writeValueAsBytes(WIRE.validateRequest("size-measure", MODEL, request, "a".repeat(64), modelResponse)).length;
	}

	static JsonNode fixture(String path) {
		try (InputStream in = TaskMatchRequestSizeMeasurementTest.class.getResourceAsStream("/contracts/ai-task-match-1.2/fixtures/adopted/" + path)) {
			return JSON.readTree(in.readAllBytes());
		} catch (IOException ex) {
			throw new UncheckedIOException(ex);
		}
	}

	static byte[] fixtureBytes(String path) {
		try (InputStream in = TaskMatchRequestSizeMeasurementTest.class.getResourceAsStream("/contracts/ai-task-match-1.2/fixtures/adopted/" + path)) {
			return in.readAllBytes();
		} catch (IOException ex) {
			throw new UncheckedIOException(ex);
		}
	}

	/**
	 * AI 1.2 표본과 같은 모양의 modelRequest: 표본의 준비 응답 modelRequest를 복사하고 user 메시지만 이 고정 입력의 compact JSON
	 * (Python json.dumps(ensure_ascii=False, separators=(",",":")) 상당)으로 바꾼다. 키 순서는 길이에 영향이 없다.
	 */
	static ObjectNode modelRequest(JsonNode fixedInput) {
		ObjectNode modelRequest = (ObjectNode) fixture("prepare.response.json").get("modelRequest").deepCopy();
		modelRequest.put("model", MODEL);
		var user = (ObjectNode) modelRequest.get("messages").get(1);
		user.put("content", new String(TaskMatchWireBytes.of(fixedInput), java.nio.charset.StandardCharsets.UTF_8));
		return modelRequest;
	}

	/** GMS 송신 바이트(추정 modelRequest를 BE3 실제 송신 경로 TaskMatchWire.prepared로 통과). */
	static int gmsBytes(Request request) {
		ObjectNode modelRequest = modelRequest(WIRE.fixedInput(request));
		byte[] wire = TaskMatchWireBytes.of(modelRequest);
		ObjectNode response = (ObjectNode) fixture("prepare.response.json").deepCopy();
		response.set("modelRequest", modelRequest);
		response.put("wireRequestSha256", RequestHasher.sha256(wire));
		var prepared = WIRE.prepared(response);
		assertThat(prepared.wireBody()).isEqualTo(wire);
		return prepared.wireBody().length;
	}

	/** 대표 GMS 응답 대역: 과업마다 판정·근거와 한글 사유 300자. */
	static JsonNode modelResponse(Request request, int reasonLength) {
		ObjectNode content = JSON.createObjectNode();
		var matches = content.putArray("matches");
		for (var task : request.tasks()) {
			var m = matches.addObject();
			m.put("taskId", task.id().toString());
			m.put("comparable", true);
			m.put("relevance", "PARTIAL");
			m.putNull("nonComparableReason");
			var notice = m.putArray("noticeEvidenceIds");
			task.noticeEvidenceIds().forEach(i -> notice.add(i.toString()));
			var company = m.putArray("companyEvidenceIds");
			var projects = m.putArray("projectIds");
			request.projects().stream().limit(5).forEach(p -> {
				projects.add(p.id().toString());
				p.companyEvidenceIds().forEach(i -> company.add(i.toString()));
			});
			m.put("reason", allHangul(reasonLength));
		}
		return envelope(JSON.writeValueAsString(content));
	}

	/** 출력 상한(max_completion_tokens 8000)을 넉넉히 넘는 64 KB 본문(토큰당 8바이트 가정)의 응답 대역. */
	static JsonNode maxModelResponse() {
		return envelope("{\"matches\":[{\"reason\":\"" + allHangul((8_000 * 8 - 40) / 3) + "\"}]}");
	}

	static JsonNode envelope(String content) {
		ObjectNode root = JSON.createObjectNode();
		root.put("id", "chatcmpl-size-measure");
		root.put("object", "chat.completion");
		root.put("model", MODEL);
		var choice = root.putArray("choices").addObject();
		choice.put("index", 0);
		choice.put("finish_reason", "stop");
		choice.putObject("message").put("role", "assistant").put("content", content);
		root.putObject("usage").put("prompt_tokens", 100_000).put("completion_tokens", 8_000).put("total_tokens", 108_000);
		return root;
	}

	// ---------- 표 ----------

	record Row(String name, String shape, long prepare, long gms, long finish, String note) {
		String line() {
			return String.format("| %-34s | %-44s | %,13d | %,13d | %,13d | %s |", name, shape, prepare, gms, finish, note);
		}
	}

	static final List<Row> TABLE = new ArrayList<>();

	static Row measure(String name, String shape, Request request, JsonNode modelResponse, String note) {
		assertThatCode(() -> LedgerTaskMatchClient.requireWithinContractLimits(request)).doesNotThrowAnyException();
		Row row = new Row(name, shape, prepareBytes(request), gmsBytes(request), finishBytes(request, modelResponse), note);
		TABLE.add(row);
		return row;
	}

	static void print(String title) {
		System.out.println("[9.6 요청 크기] " + title + " (UTF-8 바이트, 요청 한도 " + String.format("%,d", REQUEST_LIMIT) + " B)");
		System.out.println("| 경우 | 모양 | prepare(실측) | GMS 송신(추정) | finish(요청 실측+응답 대역) | 비고 |");
		TABLE.forEach(row -> System.out.println(row.line()));
		TABLE.clear();
	}

	// ---------- 시험 ----------

	@Test
	void GMS_송신_추정_방식은_AI_표본_바이트_길이와_같다() {
		// 표본 고정 입력으로 같은 방식의 modelRequest를 만들면 model-request.bin과 길이가 같아야 한다(키 순서만 다를 수 있음)
		JsonNode fixedInput = fixture("prepare.request.json").get("fixedInput");
		ObjectNode modelRequest = modelRequest(fixedInput);
		modelRequest.put("model", fixture("prepare.response.json").path("modelRequest").path("model").asString());
		assertThat(TaskMatchWireBytes.of(modelRequest)).hasSize(fixtureBytes("model-request.bin").length);
		int prepare = fixtureBytes("prepare.request.json").length;
		System.out.printf("[9.6 요청 크기] AI 표본: prepare.request %,d B(들여쓰기 포함), model-request.bin %,d B → GMS 본문 = 고정 system 프롬프트 약 %,d B + 고정 입력 compact JSON(따옴표 이스케이프로 약간 커짐)%n",
			prepare, fixtureBytes("model-request.bin").length,
			fixture("prepare.response.json").path("modelRequest").path("messages").path(0).path("content").asString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
	}

	@Test
	void 대표_요청은_세_본문_모두_한도의_작은_일부다() {
		// 대표: 핵심 과업 3개(BE2 v3 채택 표본 모양, 근거 3~6개), 실적 30건(조달 15 + NTIS 15, 목표·내용 200자 잘림, 키워드 6개), 실적 근거 2개
		List<Task> tasks = List.of(
			task("5. 계약조건\n가. 계약 체결 후 7일 이내 착수계를 제출하여야 함\n나. 과업 완료 시 결과보고서를 제출하여야 함", 3),
			task("1. 과업 내용\n가. 공공 데이터 수집 기능 구축\n나. 의미 기반 검색 기능 구축\n2. 산출물\n가. 착수보고서\n나. 완료보고서", 6),
			task("3. 기술 요구사항\n가. 대규모 언어모델 기반 질의 이해 및 문서 요약\n나. 검색 정확도 90% 이상, 평균 응답 2초 이내\n다. 행정망 클라우드(CSAP) 환경 배포", 5));
		List<Project> projects = new ArrayList<>();
		for (int i = 0; i < 15; i++) projects.add(project(procurement(TITLES[i % TITLES.length], "조달청 서울지방조달청"), 2));
		for (int i = 0; i < 15; i++)
			projects.add(project(ntis(TITLES[i % TITLES.length] + " 핵심기술 연구", "정보통신기획평가원", 200, 200, keywords(3, 3)), 2));
		var request = request(tasks, projects);
		Row row = measure("대표", "과업 3, 실적 30(조달15+NTIS15), 근거 2", request, modelResponse(request, 300), "");
		print("대표");

		assertThat(row.prepare()).isLessThan(REQUEST_LIMIT / 20);
		assertThat(row.gms()).isLessThan(REQUEST_LIMIT / 20);
		assertThat(row.finish()).isLessThan(REQUEST_LIMIT / 20);
	}

	@Test
	void 현실_최악_요청과_계약_상한_이론_최대에서_한도가_어디서_걸리는지_잰다() {
		// 현실 최악 실적 1건: 제목 200자, 기관 30자, 연구 목표·내용 각 200자(NTIS 원천 잘림, " (일부)"), 키워드 국문 10 + 영문 10, 근거 10개.
		// 실적 수는 9.6 계약 상한 500건(BE1 스냅샷은 NTIS만 20쪽×100행까지 받을 수 있어 500건을 넘을 수 있고, 넘으면 송신 전 보류)
		List<Task> realisticTasks = new ArrayList<>();
		for (int i = 0; i < 20; i++) realisticTasks.add(task(korean(2_000), 30)); // 핵심 과업 20개, 과업 문장 2,000자, 근거 30개
		List<Project> worst = new ArrayList<>();
		for (int i = 0; i < 500; i++)
			worst.add(project(ntis(korean(200), "과학기술정보통신부 정보통신기획평가원 전문기관", 200, 200, keywords(10, 10)), 10));
		var worstRequest = request(realisticTasks, worst);
		Row worstRow = measure("현실 최악(실적 500)", "과업 20×2,000자×근거30, NTIS최악 500×근거10", worstRequest, maxModelResponse(), "한도 초과");

		// 한도 안에 들어가는 현실 최악 실적 수(GMS 송신이 가장 크다): 실적 1건 증분으로 계산하고 그 수로 다시 만들어 확인한다
		int one = gmsBytes(request(realisticTasks, worst.subList(0, 1)));
		int perProject = gmsBytes(request(realisticTasks, worst.subList(0, 2))) - one;
		int fits = 1 + (REQUEST_LIMIT - one) / perProject;
		Row fitRow = measure("현실 최악(한도 안 최대 실적)", "위와 같고 실적 " + fits + "건", request(realisticTasks, worst.subList(0, fits)), maxModelResponse(),
			"GMS 실적 1건 증분 " + perProject + " B");
		Row overRow = measure("현실 최악(한도 + 1건)", "위와 같고 실적 " + (fits + 1) + "건", request(realisticTasks, worst.subList(0, fits + 1)),
			maxModelResponse(), "GMS 한도 초과");

		// 대표 과업(3개)에 현실 최악 실적만 500건
		List<Task> fewTasks = List.of(task(korean(300), 6), task(korean(300), 6), task(korean(300), 6));
		Row projectsOnly = measure("과업 대표 + 실적 최악 500", "과업 3×300자, NTIS최악 500×근거10", request(fewTasks, worst), maxModelResponse(), "한도 초과");
		int fewOne = gmsBytes(request(fewTasks, worst.subList(0, 1)));
		int fewFits = 1 + (REQUEST_LIMIT - fewOne) / (gmsBytes(request(fewTasks, worst.subList(0, 2))) - fewOne);
		int finishOne = finishBytes(request(fewTasks, worst.subList(0, 1)), maxModelResponse());
		int finishFits = 1 + (REQUEST_LIMIT - finishOne) / (finishBytes(request(fewTasks, worst.subList(0, 2)), maxModelResponse()) - finishOne);
		Row fewFitRow = measure("과업 대표 + 실적 최악(한도 안 최대)", "위와 같고 실적 " + fewFits + "건", request(fewTasks, worst.subList(0, fewFits)),
			maxModelResponse(), "finish(64 KB 응답)는 " + finishFits + "건까지");

		// 실적 상한을 채운 큰 기업 혼합: 조달 400건(제목 60자, 기관 15자, 근거 3) + NTIS 최악 100건
		List<Project> mixed = new ArrayList<>();
		for (int i = 0; i < 400; i++) mixed.add(project(procurement(korean(60), "조달청 서울지방조달청 계약과"), 3));
		mixed.addAll(worst.subList(0, 100));
		Row mixedRow = measure("과업 대표 + 혼합 500", "과업 3×300자, 조달400×근거3 + NTIS최악100", request(fewTasks, mixed), maxModelResponse(), "");

		// 계약 상한 이론 최대: 과업 200×20,000자×근거200, 실적 500×(제목 2,000자 + 설명 30,000자, 전부 한글)×근거200.
		// 전부 만들면 수십 MB라 같은 항목 2개 요청의 증분으로 외삽한다(같은 항목을 더하면 바이트가 정확히 선형으로 는다)
		Task maxTask = task(allHangul(LedgerTaskMatchClient.MAX_TASK_TEXT), LedgerTaskMatchClient.MAX_TASK_EVIDENCE);
		Task maxTask2 = task(allHangul(LedgerTaskMatchClient.MAX_TASK_TEXT), LedgerTaskMatchClient.MAX_TASK_EVIDENCE);
		Project maxProject = new Project(id(), allHangul(LedgerTaskMatchClient.MAX_PROJECT_TITLE), allHangul(LedgerTaskMatchClient.MAX_PROJECT_DESCRIPTION),
			"N".repeat(LedgerTaskMatchClient.MAX_SOURCE_TYPE), ids(LedgerTaskMatchClient.MAX_PROJECT_EVIDENCE));
		Project maxProject2 = new Project(id(), maxProject.title(), maxProject.description(), maxProject.sourceType(),
			ids(LedgerTaskMatchClient.MAX_PROJECT_EVIDENCE));
		long[] base = all(request(List.of(maxTask), List.of(maxProject)));
		long[] twoTasks = all(request(List.of(maxTask, maxTask2), List.of(maxProject)));
		long[] twoProjects = all(request(List.of(maxTask), List.of(maxProject, maxProject2)));
		long[] theoretical = new long[3];
		for (int i = 0; i < 3; i++)
			theoretical[i] = base[i] + (LedgerTaskMatchClient.MAX_TASKS - 1L) * (twoTasks[i] - base[i])
				+ (LedgerTaskMatchClient.MAX_PROJECTS - 1L) * (twoProjects[i] - base[i]);
		TABLE.add(new Row("계약 상한 이론 최대(외삽)", "과업 200×20,000자×200, 실적 500×32,000자×200", theoretical[0], theoretical[1],
			theoretical[2], "칸별 검사 통과·전체 바이트 초과"));
		long perMaxProject = twoProjects[1] - base[1];
		long maxProjectsFit = (REQUEST_LIMIT - (base[1] - perMaxProject)) / perMaxProject;
		print("현실 최악·이론 최대");
		System.out.printf("[9.6 요청 크기] 항목 1건 증분(prepare/GMS/finish): 현실 최악 실적 GMS %,d B, 계약 상한 과업 %,d/%,d/%,d B, 계약 상한 실적 %,d/%,d/%,d B%n",
			perProject, twoTasks[0] - base[0], twoTasks[1] - base[1], twoTasks[2] - base[2],
			twoProjects[0] - base[0], twoProjects[1] - base[1], twoProjects[2] - base[2]);
		System.out.printf("[9.6 요청 크기] 계약 상한 실적(설명 30,000자 한글)은 1건에 GMS %,d B → 과업 최대 1건과 함께면 실적 %d건부터 1,000,000 B를 넘는다%n",
			perMaxProject, maxProjectsFit + 1);
		System.out.printf("[9.6 요청 크기] 응답: GMS 응답은 max_completion_tokens=8000이라 64 KB 대역으로도 %,d B(1 MiB의 %.1f%%)%n",
			JSON.writeValueAsBytes(maxModelResponse()).length, JSON.writeValueAsBytes(maxModelResponse()).length * 100.0 / RESPONSE_LIMIT);

		// GMS 본문이 세 본문 중 가장 크고(이스케이프), prepare와 거의 비례한다
		assertThat(worstRow.gms()).isGreaterThan(worstRow.prepare());
		assertThat(worstRow.gms()).isGreaterThan(REQUEST_LIMIT);
		assertThat(fitRow.gms()).isLessThanOrEqualTo(REQUEST_LIMIT);
		assertThat(overRow.gms()).isGreaterThan(REQUEST_LIMIT);
		// 과업이 적어도 NTIS 최악 실적이 약 370건을 넘으면 GMS 본문이 한도를 넘는다(9.6 실적 상한 500건 안에서 생길 수 있음)
		assertThat(projectsOnly.gms()).isGreaterThan(REQUEST_LIMIT);
		assertThat(fewFitRow.gms()).isLessThanOrEqualTo(REQUEST_LIMIT);
		assertThat(fewFits).isLessThan(LedgerTaskMatchClient.MAX_PROJECTS);
		assertThat(mixedRow.gms()).isLessThan(REQUEST_LIMIT);
		assertThat(theoretical[1]).isGreaterThan(10L * REQUEST_LIMIT);
		assertThat(JSON.writeValueAsBytes(maxModelResponse()).length).isLessThan(RESPONSE_LIMIT / 10);
		// 칸별 계약 상한을 넘는 실적 설명은 지금처럼 송신 전에 보류된다
		Project over = new Project(id(), "t", allHangul(LedgerTaskMatchClient.MAX_PROJECT_DESCRIPTION + 1), "NTIS_PROJECT", Set.of());
		assertThatThrownBy(() -> LedgerTaskMatchClient.requireWithinContractLimits(request(List.of(), List.of(over))))
			.isInstanceOf(AssessmentFailure.class).hasMessageContaining("projects.description");
	}

	static long[] all(Request request) {
		return new long[] {prepareBytes(request), gmsBytes(request), finishBytes(request, maxModelResponse())};
	}
}
