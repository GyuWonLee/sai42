package a509.sai42.notice.structuring;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.util.Objects;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * AI 353(11-11) 합성 FINAL 7종을 S2 차단 사유로 대조한다(파생 상태 허용값·미지원 상태 방어). DB 없이 {@link
 * ReviewAggregationAutoRule#areaBlocks}만 본다.
 */
class AiDerivedStatusContractTest {

	private final JsonMapper json = JsonMapper.builder().build();

	private JsonNode read(String name) throws Exception {
		try (InputStream in = Objects.requireNonNull(getClass()
			.getResourceAsStream("/contracts/ai-structuring-v2/s2-derived-353/" + name + ".json"))) {
			return json.readTree(in);
		}
	}

	@Test
	void 미지원_파생_상태는_모든_영역_구조_무효이고_해당_영역은_BE가_직접_막는다() throws Exception {
		JsonNode body = read("unsupported_status");
		var blocks = ReviewAggregationAutoRule.areaBlocks(body);
		for (String area : body.path("areas").propertyNames()) {
			assertThat(blocks.get(area)).contains("STRUCTURE_INVALID");
		}
		assertThat(blocks.get("ELIGIBILITY")).contains("DERIVED_STATUS_UNSUPPORTED");

		// 옛 AI·변형 응답처럼 validity가 정상이어도 BE 허용값 검사로 막힌다
		((ObjectNode) body.get("validity")).put("status", "NO_INVALID_PARTS");
		assertThat(ReviewAggregationAutoRule.areaBlocks(body).get("ELIGIBILITY")).containsExactly("DERIVED_STATUS_UNSUPPORTED");
	}

	@Test
	void 자격_트리_무효는_필수_영역을_모두_막는다() throws Exception {
		var blocks = ReviewAggregationAutoRule.areaBlocks(read("invalid_tree"));
		for (String area : NoticeStructuringAdoptionStep.REQUIRED_AREAS) {
			assertThat(blocks.get(area)).contains("STRUCTURE_INVALID");
		}
	}

	@Test
	void stage2_실패는_자격과_요약을_막는다() throws Exception {
		var blocks = ReviewAggregationAutoRule.areaBlocks(read("stage2_failed"));
		assertThat(blocks.get("ELIGIBILITY")).contains("DERIVED_FAILED");
		assertThat(blocks.get("OVERVIEW")).contains("DERIVED_FAILED");
	}

	@Test
	void 배점_미파싱은_평가를_막는다() throws Exception {
		assertThat(ReviewAggregationAutoRule.areaBlocks(read("points_unparsed")).get("EVALUATION"))
			.contains("EVALUATION_POINTS_UNPARSED");
	}

	@Test
	void 누락_힌트는_과업을_막는다() throws Exception {
		assertThat(ReviewAggregationAutoRule.areaBlocks(read("partial_rows")).get("TASK")).contains("POSSIBLE_OMISSIONS");
	}

	@Test
	void 정상은_검수_대기를_유지하고_차단이_없다() throws Exception {
		JsonNode body = read("normal");
		assertThat(body.path("humanReview").asString()).isEqualTo("PENDING");
		assertThat(body.path("automaticEligibilityDecisionAllowed").asBoolean()).isFalse();
		assertThat(ReviewAggregationAutoRule.areaBlocks(body)).isEmpty();
	}

	@Test
	void 정상_0건은_파생_결과의_목록_칸이_없어도_형식_오류로_막지_않는다() throws Exception {
		// 문서에 없음(NOT_FOUND_IN_DOCUMENT)이면 AI는 validationErrors·unparsedRanges 칸을 아예 보내지 않는다(zero.json).
		// 그 칸이 없다고 형식 오류로 막으면 "명시적 정상 0건이면 채택" 규칙이 한 번도 통과하지 못한다
		JsonNode zero = read("zero");
		var blocks = ReviewAggregationAutoRule.areaBlocks(zero);
		// 이 표본은 명시적 정상 0건이 아니다: 영역마다 입력 미준비·누락 힌트가 있어 그 사유로 막힌다(형식 오류는 아님)
		for (String area : NoticeStructuringAdoptionStep.REQUIRED_AREAS) {
			assertThat(blocks.get(area)).contains("INPUT_NOT_READY", "POSSIBLE_OMISSIONS")
				.noneMatch(reason -> reason.startsWith("FIELD_INVALID"));
		}

		// 같은 파생 상태에서 입력이 준비되고 누락 힌트가 없으면(명시적 정상 0건) 자격·평가·과업에 차단 사유가 없다
		for (String area : NoticeStructuringAdoptionStep.REQUIRED_AREAS) {
			ObjectNode node = (ObjectNode) zero.get("areas").get(area);
			((ObjectNode) node.get("inputReadiness")).put("status", "READY");
			node.putArray("possibleOmissions");
		}
		assertThat(ReviewAggregationAutoRule.areaBlocks(zero)).doesNotContainKeys("ELIGIBILITY", "EVALUATION", "TASK");
		// 요약은 실행되지 않았으니 개요 영역은 그대로 막힌다
		assertThat(ReviewAggregationAutoRule.areaBlocks(zero).get("OVERVIEW")).contains("DERIVED_NOT_EXECUTED");

		// 칸이 왔는데 배열이 아니면 여전히 형식 오류
		((ObjectNode) zero.get("derivedStatuses").get("ELIGIBILITY_TREE")).put("validationErrors", "x");
		assertThat(ReviewAggregationAutoRule.areaBlocks(zero).get("ELIGIBILITY"))
			.contains("FIELD_INVALID:derivedStatuses.ELIGIBILITY_TREE.validationErrors");
		// 결과가 있는 상태(REVIEW_REQUIRED·PARSED)에서 칸이 빠지면 형식 오류
		JsonNode normal = read("normal");
		((ObjectNode) normal.get("derivedStatuses").get("EVALUATION_POINTS")).remove("unparsedRanges");
		assertThat(ReviewAggregationAutoRule.areaBlocks(normal).get("EVALUATION"))
			.contains("FIELD_INVALID:derivedStatuses.EVALUATION_POINTS.unparsedRanges");
	}

	@Test
	void 정상_0건과_실패_영역은_영역_상태로_구분된다() throws Exception {
		JsonNode zero = read("zero").path("areas").path("TASK");
		assertThat(zero.path("status").asString()).isEqualTo("NOT_FOUND_IN_PROCESSED_INPUT");
		assertThat(zero.path("itemCount").asInt()).isZero();
		assertThat(read("partial_rows").path("areas").path("ELIGIBILITY").path("status").asString()).isEqualTo("FAILED");
	}
}
