package a509.sai42.analysis.worker;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import a509.sai42.analysis.taskfit.integration.TaskMatchClient;
import a509.sai42.analysis.taskfit.integration.TaskMatchWire;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.company.api.PerformanceRecord;

/**
 * 9.6 요청 바이트 실측: 바뀐 실적 설명(기관 종류·연구 목표·내용·키워드)을 넣은 요청을 실제 조립기
 * ({@link OperationalTaskFitInputs#projectDescription}·{@link TaskMatchWire})로 만들어 BE3가 보내는 본문 크기를 잰다.
 * <ul>
 *   <li>prepare 본문: BE3 → AI 준비 요청(고정 입력 전체).</li>
 *   <li>finish 본문: prepare 본문 + 준비 지문 + 보관한 GMS 응답(과업별 판정, 대표 크기).</li>
 *   <li>GMS 송신 본문은 AI가 고정 입력으로 만든다(프롬프트 포함) — BE3 쪽 하한은 고정 입력 크기이고 실제 값은 AI가 잰다.</li>
 * </ul>
 * 한도: 9.6 요청 1,000,000바이트(원장 TASK_MATCH requestMaxBytes·AI 송신 보호), 응답 1 MiB. 결과는 표준 출력으로 남긴다.
 */
class TaskMatchRequestSizeTest {

	static final JsonMapper JSON = new JsonMapper();
	static final TaskMatchWire WIRE = new TaskMatchWire(JSON);
	static final int REQUEST_LIMIT = 1_000_000;

	/** NTIS 원천은 약 200자에서 잘린다(BE1). 한글 200자 연구 문장. */
	static String hangul(int length) {
		String base = "공공 데이터 수집과 의미 기반 검색 엔진을 개발하고 검색 품질 평가 체계를 구축하여 행정 서비스에 적용하는 연구";
		StringBuilder b = new StringBuilder();
		while (b.length() < length) b.append(base).append(' ');
		return b.substring(0, length);
	}

	static Set<UUID> ids(int n) {
		Set<UUID> ids = new LinkedHashSet<>();
		for (int i = 0; i < n; i++) ids.add(UUID.randomUUID());
		return ids;
	}

	static PerformanceRecord ntis(int titleLength, int keywords) {
		List<String> words = new ArrayList<>();
		for (int i = 0; i < keywords; i++) words.add(i % 2 == 0 ? "의미검색" + i : "semantic search " + i);
		var research = new PerformanceRecord.ResearchDetails(hangul(200), true, hangul(200), true, words);
		return new PerformanceRecord(UUID.randomUUID(), PerformanceRecord.PerformanceType.RND_PROJECT, hangul(titleLength), "정보통신기획평가원",
			null, null, null, null, "NTIS_PROJECT", "PUBLIC_SOURCE_CONFIRMED", null, null, PerformanceRecord.AmountScope.UNKNOWN,
			PerformanceRecord.AmountBasis.NONE, null, null, List.of(), null, null, null, null, null, null, null, research,
			PerformanceRecord.AgencyKind.ORDER_AGENCY);
	}

	static PerformanceRecord procurement() {
		return new PerformanceRecord(UUID.randomUUID(), PerformanceRecord.PerformanceType.PROCUREMENT_CONTRACT, hangul(40), "조달청",
			null, null, null, null, "G2B_CONTRACT", "PUBLIC_SOURCE_CONFIRMED");
	}

	static TaskMatchClient.Request request(List<PerformanceRecord> records, int evidencePerProject) {
		List<TaskMatchClient.Task> tasks = new ArrayList<>();
		// v3 채택 표본(BE2 4번) 과업 모양: 과업 3개, 과업마다 근거 3~6개
		tasks.add(new TaskMatchClient.Task(UUID.randomUUID(), "5. 계약조건\n가. 계약 체결 후 7일 이내 착수계를 제출하여야 함\n나. 과업 완료 시 결과보고서를 제출하여야 함", ids(3),
			TaskMatchClient.EvidenceSource.ADOPTED_013));
		for (int i = 0; i < 2; i++)
			tasks.add(new TaskMatchClient.Task(UUID.randomUUID(), "1. 과업 내용\n가. 공공 데이터 수집 기능 구축\n나. 의미 기반 검색 기능 구축\n2. 산출물\n가. 착수보고서\n나. 완료보고서",
				ids(6), TaskMatchClient.EvidenceSource.ADOPTED_013));
		List<TaskMatchClient.Project> projects = records.stream().map(r -> new TaskMatchClient.Project(r.recordId(), r.title(),
			OperationalTaskFitInputs.projectDescription(r), r.sourceType(), ids(evidencePerProject))).toList();
		return new TaskMatchClient.Request(UUID.randomUUID(), DataBasis.COMPANY_SHARED, UUID.randomUUID(), 3, UUID.randomUUID(), tasks, projects,
			true, null);
	}

	static int bytes(JsonNode node) {
		return JSON.writeValueAsString(node).getBytes(StandardCharsets.UTF_8).length;
	}

	/** 보관한 GMS 응답 대역: 과업별 판정 + 근거 ID(실제 응답 모양에 가까운 크기). */
	static JsonNode modelResponse(TaskMatchClient.Request request) {
		var root = JSON.createObjectNode();
		root.put("id", "chatcmpl-size");
		root.put("model", "gpt-6.1-sol");
		var content = JSON.createObjectNode();
		var matches = content.putArray("matches");
		for (var task : request.tasks()) {
			var m = matches.addObject();
			m.put("taskId", task.id().toString());
			m.put("comparable", true);
			m.put("relevance", "PARTIAL");
			m.putNull("nonComparableReason");
			var notice = m.putArray("noticeEvidenceIds");
			task.noticeEvidenceIds().forEach(id -> notice.add(id.toString()));
			var projects = m.putArray("projectIds");
			request.projects().stream().limit(5).forEach(p -> projects.add(p.id().toString()));
			m.put("reason", hangul(300));
		}
		root.putArray("choices").addObject().put("finish_reason", "stop").putObject("message").put("content", JSON.writeValueAsString(content));
		return root;
	}

	record Measured(String name, int projects, int descriptionBytes, int prepare, int finish) {
		String line() {
			return String.format("%s: 실적 %d건, 실적 설명 최대 %d B, prepare %,d B, finish %,d B (한도 %,d B 대비 prepare %.1f%%)",
				name, projects, descriptionBytes, prepare, finish, REQUEST_LIMIT, prepare * 100.0 / REQUEST_LIMIT);
		}
	}

	static Measured measure(String name, TaskMatchClient.Request request) {
		int description = request.projects().stream().mapToInt(p -> p.description() == null ? 0 : p.description().getBytes(StandardCharsets.UTF_8).length)
			.max().orElse(0);
		int prepare = bytes(WIRE.prepareRequest("size-check", "gpt-6.1-sol", request));
		int finish = bytes(WIRE.validateRequest("size-check", "gpt-6.1-sol", request, "a".repeat(64), modelResponse(request)));
		var measured = new Measured(name, request.projects().size(), description, prepare, finish);
		System.out.println("[9.6 요청 크기] " + measured.line());
		return measured;
	}

	@Test
	void 대표_표본은_한도의_작은_일부다() {
		List<PerformanceRecord> records = new ArrayList<>();
		for (int i = 0; i < 10; i++) records.add(procurement());
		for (int i = 0; i < 10; i++) records.add(ntis(60, 10));
		var measured = measure("대표(조달 10 + NTIS 10, 근거 3)", request(records, 3));
		assertThat(measured.prepare()).isLessThan(REQUEST_LIMIT / 10);
		assertThat(measured.finish()).isLessThan(REQUEST_LIMIT / 10);
	}

	@Test
	void 최악_표본에서_한도를_넘지_않는_실적_수를_잰다() {
		// 최악: 모든 실적이 NTIS 연구 정보 최대(목표·요약 200자 잘림, 키워드 20개, 제목 200자), 실적마다 근거 10개
		int perProject = measure("NTIS 최악 1건", request(List.of(ntis(200, 20)), 10)).prepare()
			- measure("과업만(실적 0)", request(List.of(), 10)).prepare();
		List<PerformanceRecord> records = new ArrayList<>();
		for (int i = 0; i < 500; i++) records.add(ntis(200, 20)); // 9.6 입력 상한(실적 500건)
		var worst = measure("NTIS 최악 500건(입력 상한)", request(records, 10));
		int fits = (REQUEST_LIMIT - (worst.prepare() - perProject * 500)) / perProject;
		System.out.println("[9.6 요청 크기] NTIS 최악 실적 1건 ≈ " + perProject + " B → prepare 한도 안 실적 수 ≈ " + fits + "건");
		// 실적 설명 하나는 입력 상한(30,000자)보다 훨씬 작다
		assertThat(worst.descriptionBytes()).isLessThan(30_000);
		assertThat(perProject).isPositive();
	}
}
