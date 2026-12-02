package a509.sai42.analysis.input;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import a509.sai42.analysis.input.NoticeFixedInputSource.EligibilityRule;
import a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput;

/**
 * BE2 v3 채택 표본(`be2-adoption-manifest/4_v3_ready_with_evidence.json`)의 고정 입력 포트 값으로 봉투를 만든다.
 * 규칙 근거(010 {@code evidenceSpanIds})가 들어간 실제 포트 모양에서 봉투가 만들어지고, 규칙 근거가 봉투·해시에 들어가는지 본다(BE2 질문 11-12).
 */
class V3AdoptionSampleEnvelopeTest {

	static final JsonMapper JSON = new JsonMapper();

	static JsonNode sample() throws Exception {
		return sample("4_v3_ready_with_evidence.json");
	}

	static JsonNode sample(String name) throws Exception {
		try (InputStream in = V3AdoptionSampleEnvelopeTest.class.getResourceAsStream(
			"/contracts/be2-adoption-manifest/" + name)) {
			return JSON.readTree(in);
		}
	}

	static String hash(FixedInput input, JsonNode root) {
		return FixedInputEnvelope.inputHash(envelope(input, root));
	}

	static tools.jackson.databind.node.ObjectNode envelope(FixedInput input, JsonNode root) {
		var subject = new FixedInputEnvelopeAssembler.Subject(UUID.fromString("00000000-0000-4000-8000-0000000000c1"),
			UUID.fromString("00000000-0000-4000-8000-0000000000a1"), "COMPANY_SHARED");
		var seals = List.of(new FixedInputEnvelopeAssembler.ResultSetSeal(UUID.fromString(root.path("resultSetId").asString()),
			root.path("sealSchemaVersion").asString(), root.path("sealHash").asString()));
		return FixedInputEnvelopeAssembler.envelope(subject, input, seals, 1L, List.of(),
			List.of(), new FixedInputEnvelopeAssembler.Catalog("criteria-catalog-v1", "reason-codes-v1"));
	}

	/**
	 * 9.6 요청 근거 = 채택 근거 재생(체크리스트 §2, BE2 실제 채택 표본 013). 9.6 과업 근거는 BE2 포트 과업의 {@code evidenceSpanIds}
	 * (채택 013 DIRECT·EQUIVALENT → 009)를 그대로 보내고(`OperationalTaskFitInputs`), 101 봉투에도 같은 값이 고정된다.
	 * 송신 직전 대조(`TASK_EVIDENCE_ENVELOPE_MISMATCH`)가 통과하는 모양인지 실제 표본 세 개로 확인한다.
	 */
	@org.junit.jupiter.params.ParameterizedTest
	@org.junit.jupiter.params.provider.ValueSource(strings = {"4_v3_ready_with_evidence.json", "5_v3_certification_ready.json", "6_v3_company_size_ready.json"})
	void 실제_채택_표본에서_9_6_과업_근거와_봉투_과업_근거가_같다(String name) throws Exception {
		JsonNode root = sample(name);
		FixedInput input = JSON.treeToValue(root.path("be3Port"), FixedInput.class);
		assertThat(input.tasksArea().taskEvidenceState()).isEqualTo(NoticeFixedInputSource.TaskEvidenceState.ADOPTED_013);
		assertThat(input.tasks()).isNotEmpty().allSatisfy(t -> assertThat(t.evidenceSpanIds()).as("과업마다 채택 근거가 있다").isNotEmpty());

		// 9.6이 보내는 값(OperationalTaskFitInputs와 같은 규칙): 과업 ID → 근거 ID(소문자 UUID 정렬)
		java.util.Map<String, List<String>> sending = new java.util.LinkedHashMap<>();
		for (var task : input.tasks()) sending.put(task.taskId().toString(), task.evidenceSpanIds().stream().map(UUID::toString).sorted().toList());
		// 101에 고정되는 봉투 값(AnalysisInputFixingRepository.envelopeTasks와 같은 읽기)
		java.util.Map<String, List<String>> fixed = new java.util.LinkedHashMap<>();
		for (JsonNode task : envelope(input, root).path("tasks")) {
			List<String> ids = new ArrayList<>();
			task.path("noticeEvidenceIds").forEach(id -> ids.add(id.asString()));
			fixed.put(task.path("taskId").asString(), ids);
		}
		assertThat(fixed).as(name + ": 봉투 과업 근거 = 9.6 과업 근거").isEqualTo(sending);
	}

	@Test
	void v3_채택_표본의_포트_값으로_봉투가_만들어지고_규칙_근거가_해시에_들어간다() throws Exception {
		JsonNode root = sample();
		FixedInput input = JSON.treeToValue(root.path("be3Port"), FixedInput.class);
		assertThat(input.eligibilityRules()).isNotEmpty();
		assertThat(input.eligibilityRules()).allSatisfy(r -> assertThat(r.evidenceSpanIds()).isNotEmpty());

		String first = hash(input, root);
		assertThat(first).matches("[0-9a-f]{64}");
		assertThat(hash(JSON.treeToValue(root.path("be3Port"), FixedInput.class), root)).as("같은 입력이면 같은 해시").isEqualTo(first);

		// 규칙 근거를 하나 바꾸면 해시가 바뀐다(규칙 근거가 봉투에 들어 있다)
		List<EligibilityRule> changed = new ArrayList<>();
		for (var r : input.eligibilityRules()) {
			changed.add(new EligibilityRule(r.ruleId(), r.parentRuleId(), r.kind(), r.logicalOperator(), r.mandatory(), r.requirement(),
				r.applicationScope(), r.comparison(), r.requiredValue(), r.resultSchemaVersion(), r.processorVersion(),
				List.of(UUID.randomUUID())));
		}
		var other = new FixedInput(input.noticeVersionId(), input.revisionNo(), input.bundleId(), input.pointerSeq(), input.contentHash(),
			input.eligibilityArea(), changed, input.criteriaArea(), input.criteria(), input.stages(), input.tasksArea(), input.tasks(),
			input.weights(), input.ruleVersions(), input.dates());
		assertThat(hash(other, root)).isNotEqualTo(first);
	}
}
