package a509.sai42.notice.structuring;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** FINAL 응답 summary → 162 저장 값(AI 값 그대로, 문장은 AI 계약 안에서만). */
class ResultSummaryTest {

	private final JsonMapper json = JsonMapper.builder().build();

	private JsonNode response(Object summary) {
		return json.valueToTree(summary == null ? Map.of("humanReview", "PENDING")
			: Map.of("summary", summary, "humanReview", "PENDING"));
	}

	@Test
	void AI_DRAFT는_앞뒤_공백을_뺀_문장과_근거_키_검수_상태를_그대로_남긴다() {
		ResultSummary s = ResultSummary.from(response(Map.of("status", "AI_DRAFT", "text", "  합성 데이터 플랫폼 구축  ",
			"sourceUnitKeys", List.of("seg-v2:a:0", "seg-v2:a:1"), "humanReview", "PENDING")));

		assertThat(s).isEqualTo(new ResultSummary("AI_DRAFT", "합성 데이터 플랫폼 구축", List.of("seg-v2:a:0", "seg-v2:a:1"), "PENDING"));
		// 줄바꿈은 저장 때 바꾸지 않는다(공개 여부는 조회가 정함)
		assertThat(ResultSummary.from(response(Map.of("status", "AI_DRAFT", "text", "첫 줄\n둘째 줄"))).text()).isEqualTo("첫 줄\n둘째 줄");
	}

	@Test
	void 문장이_AI_계약을_벗어나면_문장만_남기지_않고_상태는_그대로_둔다() {
		String hundred = "가".repeat(100);
		assertThat(ResultSummary.from(response(Map.of("status", "AI_DRAFT", "text", hundred))).text()).isEqualTo(hundred);
		ResultSummary tooLong = ResultSummary.from(response(Map.of("status", "AI_DRAFT", "text", hundred + "가")));
		assertThat(tooLong.status()).isEqualTo("AI_DRAFT");
		assertThat(tooLong.text()).isNull();
		// 글자 수 기준(이모지 하나 = 한 글자)
		assertThat(ResultSummary.from(response(Map.of("status", "AI_DRAFT", "text", "😀".repeat(100)))).text()).isNotNull();
		assertThat(ResultSummary.from(response(Map.of("status", "AI_DRAFT", "text", "   "))).text()).isNull();
	}

	@Test
	void NUL_문자가_든_값은_쓰지_않아_R_저장을_막지_않는다() {
		String nul = String.valueOf((char) 0);
		ResultSummary textWithNul = ResultSummary.from(response(Map.of("status", "AI_DRAFT", "text", "문장" + nul + "끝",
			"sourceUnitKeys", List.of("seg-v2:a:0", "bad" + nul), "humanReview", "PENDING")));
		assertThat(textWithNul.status()).isEqualTo("AI_DRAFT");
		assertThat(textWithNul.text()).isNull();
		assertThat(textWithNul.sourceUnitKeys()).containsExactly("seg-v2:a:0");
		// 상태에 있으면 요약 없음
		assertThat(ResultSummary.from(response(Map.of("status", "AI" + nul, "text", "문장")))).isNull();
		// 전각 공백은 앞뒤에서 뺀다
		assertThat(ResultSummary.from(response(Map.of("status", "AI_DRAFT", "text", "　요약　"))).text()).isEqualTo("요약");
	}

	@Test
	void AI_DRAFT가_아니면_문장을_남기지_않고_요약이_없으면_null이다() {
		ResultSummary failed = ResultSummary.from(response(Map.of("status", "FAILED", "text", "남으면 안 됨")));
		assertThat(failed.status()).isEqualTo("FAILED");
		assertThat(failed.text()).isNull();
		// summary의 humanReview가 없으면 응답 최상위 값
		assertThat(failed.humanReview()).isEqualTo("PENDING");
		assertThat(failed.sourceUnitKeys()).isEmpty();

		assertThat(ResultSummary.from(response(null))).isNull();
		assertThat(ResultSummary.from(response(Map.of("text", "상태 없음")))).isNull();
		assertThat(ResultSummary.from(null)).isNull();
	}

	@Test
	void 봉인_해시는_요약이_다르면_달라지고_요약이_없으면_null로_넣는다() {
		var spec = new NoticeResultSetStore.SetSpec("AI_STRUCTURING", "v", "s", Map.of(), "r", "c");
		String none = ResultSetSealHash.compute(spec, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
		String explicitNone = ResultSetSealHash.compute(spec, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
			List.of(), null);
		String a = ResultSetSealHash.compute(spec, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
			new ResultSummary("AI_DRAFT", "가", List.of(), "PENDING"));
		String b = ResultSetSealHash.compute(spec, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
			new ResultSummary("AI_DRAFT", "나", List.of(), "PENDING"));

		assertThat(none).isEqualTo(explicitNone);
		assertThat(a).isNotEqualTo(b).isNotEqualTo(none);
		assertThat(ResultSetSealHash.adoptable("notice-result-set-seal/v2")).isTrue();
		assertThat(ResultSetSealHash.adoptable(ResultSetSealHash.SCHEMA)).isTrue();
		assertThat(ResultSetSealHash.adoptable(null)).isFalse();
	}
}
