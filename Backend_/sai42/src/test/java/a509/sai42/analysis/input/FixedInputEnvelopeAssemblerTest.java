package a509.sai42.analysis.input;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.InputStream;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import a509.sai42.analysis.input.FixedInputEnvelopeAssembler.Catalog;
import a509.sai42.analysis.input.FixedInputEnvelopeAssembler.CompanyEvidence;
import a509.sai42.analysis.input.FixedInputEnvelopeAssembler.ResultSetSeal;
import a509.sai42.analysis.input.FixedInputEnvelopeAssembler.StructuredLimit;
import a509.sai42.analysis.input.FixedInputEnvelopeAssembler.Subject;
import a509.sai42.analysis.input.NoticeFixedInputSource.Area;
import a509.sai42.analysis.input.NoticeFixedInputSource.AreaStatus;
import a509.sai42.analysis.input.NoticeFixedInputSource.CoreTask;
import a509.sai42.analysis.input.NoticeFixedInputSource.EligibilityRule;
import a509.sai42.analysis.input.NoticeFixedInputSource.EvaluationCriterion;
import a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput;
import a509.sai42.analysis.input.NoticeFixedInputSource.TaskWeight;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 고정 입력 → 봉투 조립(§10, D1~D5 확정 11-11). 교환 벡터 E1(BE2 v2 표본)·E4(빈 과업)의 봉투를 고정 입력 모양으로 되돌려 다시 조립하면
 * 벡터와 같은 정규형·해시가 나와야 한다(Node 참조 구현과 같은 대응). AI 런타임 교환(11-13)은 이 해시를 그대로 쓴다.
 */
class FixedInputEnvelopeAssemblerTest {

	static final JsonMapper JSON = new JsonMapper();
	static JsonNode vectors;

	@BeforeAll
	static void load() throws Exception {
		try (InputStream in = FixedInputEnvelopeAssemblerTest.class.getResourceAsStream("/contracts/be3-envelope/be3-envelope-vectors.json")) {
			vectors = JSON.readTree(in);
		}
	}

	static JsonNode vector(String id) {
		for (JsonNode v : vectors.get("envelope")) if (v.get("id").asString().equals(id)) return v;
		throw new IllegalArgumentException(id);
	}

	static UUID uuid(JsonNode n) {
		return n == null || n.isNull() ? null : UUID.fromString(n.asString());
	}

	/** 벡터 봉투를 BE2 포트가 넘기는 고정 입력 모양으로 되돌린다(봉투에 없는 칸은 임의값: 해시에 들어가지 않아야 한다). */
	static FixedInput fixedInput(JsonNode e) {
		List<EligibilityRule> rules = new ArrayList<>();
		for (JsonNode r : e.get("eligibilityRules")) {
			List<UUID> ruleSpans = new ArrayList<>();
			r.get("noticeEvidenceIds").forEach(id -> ruleSpans.add(UUID.fromString(id.asString())));
			java.util.Collections.reverse(ruleSpans); // 받는 순서와 무관해야 한다
			rules.add(new EligibilityRule(uuid(r.get("ruleId")), uuid(r.get("parentRuleId")), r.get("kind").asString(),
				r.get("logicalOperator").isNull() ? null : r.get("logicalOperator").asString(), r.get("mandatory").asBoolean(),
				"원문 요구(해시 제외)", "ALL", null, null, null, null, ruleSpans));
		}
		List<EvaluationCriterion> criteria = new ArrayList<>();
		int order = 0;
		for (JsonNode c : e.get("evaluationCriteria")) {
			criteria.add(new EvaluationCriterion(uuid(c.get("criterionId")), uuid(c.get("parentId")), "TECHNICAL", "제목(해시 제외)", null,
				c.get("maxScore").isNull() ? null : new BigDecimal(c.get("maxScore").asString()), null,
				c.get("method").isNull() ? null : c.get("method").asString(), true, order++));
		}
		List<CoreTask> tasks = new ArrayList<>();
		List<TaskWeight> weights = new ArrayList<>();
		// 받는 순서와 무관해야 하므로 역순으로 넘긴다
		var taskNodes = new ArrayList<JsonNode>();
		e.get("tasks").forEach(taskNodes::add);
		java.util.Collections.reverse(taskNodes);
		for (JsonNode t : taskNodes) {
			List<UUID> spans = new ArrayList<>();
			t.get("noticeEvidenceIds").forEach(s -> spans.add(UUID.fromString(s.asString())));
			UUID id = uuid(t.get("taskId"));
			tasks.add(new CoreTask(id, "과업 설명(해시 제외)", null, null, null, spans));
			weights.add(new TaskWeight(id, new BigDecimal(e.get("weights").get("values").get(id.toString()).asString()),
				e.get("weights").get("policy").asString(), e.get("weights").get("mode").asString()));
		}
		Area ready = new Area(AreaStatus.READY_DATA, null);
		Area tasksArea = tasks.isEmpty() ? new Area(AreaStatus.EMPTY_CONFIRMED, UUID.randomUUID()) : ready;
		JsonNode notice = e.get("notice"), adoption = e.get("adoption");
		return new FixedInput(uuid(notice.get("noticeVersionId")), notice.get("versionNo").asLong(), uuid(adoption.get("bundleId")),
			adoption.get("pointerSeq").asLong(), adoption.get("bundleContentHash").asString(), ready, rules, ready, criteria, List.of(),
			tasksArea, tasks, weights);
	}

	static JsonNode assemble(JsonNode e, List<StructuredLimit> extraction) {
		JsonNode s = e.get("subject"), p = e.get("profile");
		List<ResultSetSeal> sets = new ArrayList<>();
		e.get("adoption").get("resultSets").forEach(r -> sets.add(new ResultSetSeal(uuid(r.get("resultSetId")),
			r.get("sealSchemaVersion").asString(), r.get("sealHash").asString())));
		List<CompanyEvidence> evidence = new ArrayList<>();
		p.get("companyEvidence").forEach(c -> evidence.add(new CompanyEvidence(uuid(c.get("evidenceId")), c.get("contentHash").asString())));
		java.util.Collections.reverse(evidence);
		return FixedInputEnvelopeAssembler.envelope(new Subject(uuid(s.get("companyId")), uuid(s.get("opportunityId")), s.get("dataBasis").asString()),
			fixedInput(e), sets, p.get("profileVersion").asLong(), evidence, extraction,
			new Catalog(e.get("catalog").get("criteriaCatalogVersion").asString(), e.get("catalog").get("reasonCodeVersion").asString()));
	}

	@Test
	void 고정_입력에서_조립한_봉투가_교환_벡터_E1_E4_E5와_같은_정규형과_해시를_낸다() {
		for (String id : List.of("E1-normal", "E4-empty", "E5-rule-evidence")) {
			JsonNode v = vector(id);
			JsonNode built = assemble(v.get("input"), List.of());
			assertThat(JcsCanonicalizer.canonicalize(built)).as(id).isEqualTo(v.get("canonical").asString());
			assertThat(FixedInputEnvelope.inputHash(built)).as(id).isEqualTo(v.get("sha256").asString());
		}
	}

	@Test
	void 추출_한도와_010_비교에서_만든_한도는_limitId_순으로_들어가고_소수는_D1_문자열이다() {
		JsonNode e1 = vector("E1-normal").get("input");
		var input = fixedInput(e1);
		var first = input.eligibilityRules().getFirst();
		var withComparison = new ArrayList<>(input.eligibilityRules());
		withComparison.set(0, new EligibilityRule(first.ruleId(), first.parentRuleId(), first.kind(), first.logicalOperator(), first.mandatory(),
			first.requirement(), first.applicationScope(),
			JSON.readTree("{\"subject\":\"PERFORMANCE\",\"operator\":\"GTE\",\"unit\":\"KRW\",\"lookback\":{\"amount\":3,\"unit\":\"YEAR\"}}"),
			JSON.readTree("300000000.00"), "postprocess/v2", "p"));
		var limits = FixedInputEnvelopeAssembler.be2Limits(withComparison);
		assertThat(limits).singleElement().satisfies(l -> {
			assertThat(l.limitId()).isEqualTo(first.ruleId());
			assertThat(l.source()).isEqualTo("BE2_010");
			assertThat(l.value()).isEqualTo("300000000");
		});
		assertThat(FixedInputEnvelopeAssembler.decimal(new BigDecimal("1.20"))).isEqualTo("1.2");
		assertThat(FixedInputEnvelopeAssembler.decimal(new BigDecimal("0.00"))).isEqualTo("0");
		assertThat(FixedInputEnvelopeAssembler.decimal(new BigDecimal("1E+3"))).isEqualTo("1000");
		assertThat(FixedInputEnvelopeAssembler.decimal(new BigDecimal("-0.50"))).isEqualTo("-0.5");
	}

	@Test
	void 봉투에_없는_값이_바뀌어도_해시는_같고_근거가_바뀌면_해시가_바뀐다() {
		JsonNode v = vector("E1-normal");
		String base = FixedInputEnvelope.inputHash(assemble(v.get("input"), List.of()));
		var changed = (tools.jackson.databind.node.ObjectNode) v.get("input").deepCopy();
		((tools.jackson.databind.node.ObjectNode) changed.get("profile").get("companyEvidence").get(0)).put("contentHash", "c".repeat(64));
		assertThat(FixedInputEnvelope.inputHash(assemble(changed, List.of()))).isNotEqualTo(base);
		var limit = new StructuredLimit(UUID.fromString("01a1beb6-0000-7000-8000-0000000f0002"), "BE3_EXTRACTION", "PERFORMANCE", "GTE", "COUNT", "2");
		assertThat(FixedInputEnvelope.inputHash(assemble(v.get("input"), List.of(limit)))).isNotEqualTo(base);
	}

	@Test
	void 봉인_형식이_없는_결과_묶음이나_값_없는_가중치로는_봉투를_만들지_않는다() {
		JsonNode e1 = vector("E1-normal").get("input");
		var input = fixedInput(e1);
		var subject = new Subject(UUID.randomUUID(), UUID.randomUUID(), "COMPANY_SHARED");
		var catalog = new Catalog("c", "r");
		assertThatThrownBy(() -> FixedInputEnvelopeAssembler.envelope(subject, input,
			List.of(new ResultSetSeal(UUID.randomUUID(), null, "h")), 1, List.of(), List.of(), catalog))
			.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("seal schema version");
		var noWeight = new ArrayList<>(input.weights());
		noWeight.set(0, new TaskWeight(noWeight.getFirst().taskId(), null, noWeight.getFirst().weightVersion(), noWeight.getFirst().basis()));
		var unweighted = new FixedInput(input.noticeVersionId(), input.revisionNo(), input.bundleId(), input.pointerSeq(), input.contentHash(),
			input.eligibilityArea(), input.eligibilityRules(), input.criteriaArea(), input.criteria(), input.stages(), input.tasksArea(), input.tasks(), noWeight);
		assertThatThrownBy(() -> FixedInputEnvelopeAssembler.envelope(subject, unweighted,
			List.of(new ResultSetSeal(UUID.randomUUID(), "v", "h")), 1, List.of(), List.of(), catalog))
			.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("weight is not set");
	}
}
