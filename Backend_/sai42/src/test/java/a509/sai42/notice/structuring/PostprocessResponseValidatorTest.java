package a509.sai42.notice.structuring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import a509.sai42.notice.structuring.PostprocessResponseValidator.Existing;
import a509.sai42.notice.structuring.PostprocessResponseValidator.Phase;
import a509.sai42.notice.structuring.PostprocessResponseValidator.Rejected;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 구조화 실행기 ② 응답 검증 — AI 11-09 계약 합성 예시(02-final 요청·응답)로 검사한다. */
class PostprocessResponseValidatorTest {

	private final JsonMapper json = new JsonMapper();
	private final PostprocessResponseValidator validator = new PostprocessResponseValidator(json);

	@Test
	void 계약_예시_FINAL_응답은_내용_지문과_resultId를_다시_계산해_같고_RI가_요청과_맞는다() {
		var v = validator.validate(request(), json.readTree(resource("02-final.response.json")));

		assertThat(v.phase()).isEqualTo(Phase.FINAL);
		assertThat(v.resultId()).hasToString("454c8e37-8013-5259-9915-a4192a770bef");
		assertThat(v.resultContentSha256()).isEqualTo("69a7457b277b2be6a93f845e236ed1cf802ba90b72c52ebdfa25b941e4d9f91f");
		assertThat(v.outcomes()).extracting(PostprocessResponseValidator.Outcome::inputKey)
			.containsExactly("PARSE:prs-SYNA-1", "PARSE:prs-SYNB-1");
		assertThat(v.outcomes()).allSatisfy(o -> {
			assertThat(o.outcomeStatus()).isEqualTo("PROCESSED");
			assertThat(o.outcomeComplete()).isTrue();
			assertThat(o.filledByConsumer()).isFalse();
		});
		assertThat(v.areaReadiness()).containsEntry("OVERVIEW", "READY");
	}

	@Test
	void 본문이_바뀌면_지문_불일치_resultId가_없으면_시도_실패다() {
		assertThat(reject(r -> ((List<Object>) r.get("items")).clear())).isEqualTo("CONTENT_SHA_MISMATCH");
		assertThat(reject(r -> r.remove("resultId"))).isEqualTo("RESULT_ID_MISSING");
		assertThat(reject(r -> r.put("resultId", "not-a-uuid"))).isEqualTo("RESULT_ID_INVALID");
		assertThat(reject(r -> r.put("postprocessSchemaVersion", "postprocess/v0"))).isEqualTo("SCHEMA_VERSION_MISMATCH");
		assertThat(reject(r -> r.put("structuringAttemptId", "attempt-other"))).isEqualTo("STRUCTURINGATTEMPTID_MISMATCH");
		// 지문을 다시 맞춰도 resultId가 내용과 다르면 거절
		assertThat(rejectResealed(r -> r.put("resultId", "00000000-0000-5000-8000-000000000000"), false))
			.isEqualTo("RESULT_ID_MISMATCH");
	}

	@Test
	void RI는_요청마다_하나_모르는_키와_중복은_거부_빠진_키는_미처리로_채우고_필수_영역_축소는_거부한다() {
		// 빠진 키 → NOT_PROCESSED·false, 소비 진단 표시(지문은 AI가 만든 그대로 유효해야 하므로 다시 봉인한 응답으로 확인)
		Map<String, Object> missing = response();
		((List<Object>) missing.get("inputOutcomes")).removeLast();
		reseal(missing, true);
		var v = validator.validate(request(), json.valueToTree(missing));
		assertThat(v.outcomes()).hasSize(2);
		assertThat(v.outcomes().get(1).filledByConsumer()).isTrue();
		assertThat(v.outcomes().get(1).outcomeStatus()).isEqualTo("NOT_PROCESSED");
		assertThat(v.outcomes().get(1).outcomeComplete()).isFalse();

		assertThat(rejectResealed(r -> outcome(r, 0).put("inputKey", "PARSE:prs-OTHER"), true))
			.isEqualTo("INPUT_OUTCOME_UNREQUESTED");
		assertThat(rejectResealed(r -> ((List<Object>) r.get("inputOutcomes"))
			.add(new LinkedHashMap<>(outcome(r, 0))), true)).isEqualTo("INPUT_OUTCOME_DUPLICATE");
		assertThat(rejectResealed(r -> scope(r, 0).put("requiredAreas", List.of("O")), true))
			.isEqualTo("REQUIRED_AREAS_CHANGED");
		assertThat(rejectResealed(r -> scope(r, 0).put("parseResultId", "prs-OTHER"), true))
			.isEqualTo("PROCESSED_SCOPE_MISMATCH");
		assertThat(rejectResealed(r -> scope(r, 0).put("contentVersion", 2), true))
			.isEqualTo("PROCESSED_SCOPE_MISMATCH");
	}

	@Test
	void 처리_상태는_허용값만이고_PROCESSED일_때만_완료다() {
		// AI 리뷰 P2: 지문을 맞춰도 상태·완료 조합이 계약과 다르면 거절
		assertThat(rejectResealed(r -> { outcome(r, 0).put("outcomeStatus", "NOT_PROCESSED"); outcome(r, 0).put("outcomeComplete", true); }, true))
			.isEqualTo("INPUT_OUTCOME_COMPLETE_MISMATCH");
		assertThat(rejectResealed(r -> { outcome(r, 0).put("outcomeStatus", "PARTIAL"); outcome(r, 0).put("outcomeComplete", true); }, true))
			.isEqualTo("INPUT_OUTCOME_COMPLETE_MISMATCH");
		assertThat(rejectResealed(r -> outcome(r, 0).put("outcomeComplete", false), true))
			.isEqualTo("INPUT_OUTCOME_COMPLETE_MISMATCH");
		assertThat(rejectResealed(r -> outcome(r, 0).put("outcomeStatus", "DONE"), true))
			.isEqualTo("INPUT_OUTCOME_INVALID");
		assertThat(rejectResealed(r -> outcome(r, 0).put("outcomeComplete", "true"), true))
			.isEqualTo("INPUT_OUTCOME_INVALID");
		// 허용 조합: PARTIAL·false, NOT_PROCESSED·false
		for (String status : List.of("PARTIAL", "NOT_PROCESSED")) {
			assertThat(rejectResealed(r -> { outcome(r, 0).put("outcomeStatus", status); outcome(r, 0).put("outcomeComplete", false); }, true))
				.isEqualTo("ACCEPTED");
		}
	}

	@Test
	void 평가_단계는_TECHNICAL_PRICE_null만이고_칸이_없으면_null로_본다() {
		assertThat(rejectResealed(r -> candidate(r, 0).put("evaluationStage", "MIXED"), true)).isEqualTo("EVALUATION_STAGE_INVALID");
		assertThat(rejectResealed(r -> candidate(r, 0).put("evaluationStage", 1), true)).isEqualTo("EVALUATION_STAGE_INVALID");
		assertThat(rejectResealed(r -> candidate(r, 0).put("evaluationStage", null), true)).isEqualTo("ACCEPTED");
		assertThat(rejectResealed(r -> candidate(r, 0).remove("evaluationStage"), true)).isEqualTo("ACCEPTED");
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> candidate(Map<String, Object> r, int i) {
		Map<String, Object> point = (Map<String, Object>) ((List<Object>) r.get("evaluationPoints")).get(0);
		return (Map<String, Object>) ((List<Object>) point.get("candidates")).get(i);
	}

	@Test
	void 준비_응답은_저장_대상이_아니고_같은_resultId는_지문으로_무시와_충돌을_가른다() {
		Map<String, Object> preparing = response();
		preparing.put("responsePhase", "PREPARING");
		preparing.remove("resultId");
		var v = validator.validate(request(), json.valueToTree(preparing));
		assertThat(v.phase()).isEqualTo(Phase.PREPARING);
		assertThat(v.resultId()).isNull();

		assertThat(PostprocessResponseValidator.compareExisting(null, "a")).isEqualTo(Existing.NEW);
		assertThat(PostprocessResponseValidator.compareExisting("a", "a")).isEqualTo(Existing.SAME_IGNORE);
		assertThat(PostprocessResponseValidator.compareExisting("a", "b")).isEqualTo(Existing.CONFLICT);
	}

	// ---- 도우미 ----

	private PostprocessRequest request() {
		return json.readValue(resource("02-final.request.json"), PostprocessRequest.class);
	}

	private Map<String, Object> response() {
		return json.readValue(resource("02-final.response.json"), new TypeReference<LinkedHashMap<String, Object>>() {
		});
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> outcome(Map<String, Object> r, int i) {
		return (Map<String, Object>) ((List<Object>) r.get("inputOutcomes")).get(i);
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> scope(Map<String, Object> r, int i) {
		return (Map<String, Object>) outcome(r, i).get("processedScope");
	}

	private String reject(Consumer<Map<String, Object>> change) {
		Map<String, Object> r = response();
		change.accept(r);
		return code(r);
	}

	/** 바꾼 뒤 AI처럼 지문(·resultId)을 다시 계산해, 지문이 아닌 다른 검사가 거절하는지 본다. */
	private String rejectResealed(Consumer<Map<String, Object>> change, boolean withResultId) {
		Map<String, Object> r = response();
		change.accept(r);
		reseal(r, withResultId);
		return code(r);
	}

	private static void reseal(Map<String, Object> r, boolean withResultId) {
		if (withResultId) {
			r.put("resultId", PostprocessResponseValidator.resultId(r).toString());
		}
		r.put("resultContentSha256", PostprocessResponseValidator.contentSha256(r));
	}

	private String code(Map<String, Object> r) {
		try {
			validator.validate(request(), json.valueToTree(r));
		} catch (Rejected e) {
			return e.code();
		}
		return "ACCEPTED";
	}

	private static String resource(String name) {
		try (InputStream in = PostprocessResponseValidatorTest.class.getResourceAsStream("/contract/postprocess-v1/" + name)) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		} catch (java.io.IOException e) {
			throw new IllegalStateException(e);
		}
	}
}
