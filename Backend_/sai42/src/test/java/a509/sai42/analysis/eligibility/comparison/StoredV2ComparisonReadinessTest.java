package a509.sai42.analysis.eligibility.comparison;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import a509.sai42.analysis.eligibility.JudgmentStatus;
import a509.sai42.analysis.input.NoticeFixedInputSource.NoticeDates;
import a509.sai42.common.domain.DataBasis;

/**
 * BE2 어댑터가 채운 comparison·requiredValue·날짜 4칸으로 판정 입력을 확인한다.
 * v3 전에 저장된 010 행(postprocess v1·v2)에는 새 칸(referenceBasis·lookback 등)이 없다. 그 행이 판정기에 들어오면
 * 충족·미충족으로 잘못 나오지 않고 모두 판정 불가(원문 확인)로 나오는지 본다. 추천을 막지는 않고 "부족 정보"가 늘어나는 쪽이다(합의된 동작).
 * <ul>
 *   <li>표본: AI 인계 postprocess v1 최종 응답(실적·인증 비교가 들어 있음)과 v2 표본(비교가 모두 null)</li>
 *   <li>어댑터 규칙: {@code predicate_json.comparison}이 객체가 아니면 null, {@code required_value_json} 원문 그대로</li>
 * </ul>
 */
class StoredV2ComparisonReadinessTest {

	final JsonMapper json = new JsonMapper();

	JsonNode read(String path) throws Exception {
		try (InputStream in = getClass().getResourceAsStream(path)) {
			return json.readTree(in);
		}
	}

	/** 응답 안의 모든 CONDITION 노드의 (comparison, requiredValue). 어댑터처럼 객체가 아닌 comparison은 null로 넘긴다. */
	List<JsonNode[]> conditions(JsonNode root) {
		List<JsonNode[]> found = new ArrayList<>();
		walk(root, found);
		return found;
	}

	void walk(JsonNode node, List<JsonNode[]> found) {
		if (node == null) return;
		if (node.isObject()) {
			if ("CONDITION".equals(node.path("kind").asString(null)) && node.has("comparison")) {
				JsonNode comparison = node.get("comparison");
				found.add(new JsonNode[] {comparison != null && comparison.isObject() ? comparison : null, node.get("requiredValue")});
			}
			node.forEach(child -> walk(child, found));
		} else if (node.isArray()) {
			node.forEach(child -> walk(child, found));
		}
	}

	Map<String, Integer> reasons(JsonNode root) {
		Map<String, Integer> counts = new LinkedHashMap<>();
		for (JsonNode[] c : conditions(root)) {
			var parsed = ComparisonCondition.parse(c[0], c[1]);
			assertThat(parsed.supported()).as("v3 전 저장 행은 판정하지 않는다: " + c[0]).isFalse();
			counts.merge(parsed.unsupported().replaceAll(":.*", ""), 1, Integer::sum);
		}
		return counts;
	}

	@Test
	void v1_비교가_있는_실적_인증_조건도_새_칸이_없어_판정하지_않는다() throws Exception {
		var counts = reasons(read("/contract/postprocess-v1/02-final.response.json"));
		assertThat(counts).as("실적·인증 비교가 있지만 기준일(referenceBasis)이 없어 판정 불가").containsKey("REFERENCE_BASIS_UNSUPPORTED");
		// 판정 불가 결과는 원문 확인으로 나간다(충족·미충족·참가 제한이 아님)
		var unsupported = ComparisonJudgment.unsupported("REFERENCE_BASIS_UNSUPPORTED");
		assertThat(unsupported.status()).isEqualTo(JudgmentStatus.SOURCE_REVIEW_REQUIRED);
	}

	@Test
	void v2_비교가_비어_있는_조건은_비교_없음으로_판정하지_않는다() throws Exception {
		var counts = reasons(read("/contracts/ai-structuring-v2/normal/03.response.json"));
		assertThat(counts).isNotEmpty().containsOnlyKeys("COMPARISON_MISSING");
	}

	/** 어댑터가 넘기는 날짜 4칸으로 자격 기준일·인증 끝 기준일이 잡히는지(정정 공고: 이 차수 게시일과 최초 게시일이 다름). */
	@Test
	void 날짜_4칸으로_기준일이_잡히고_빠진_마감은_남은_마감으로_대신한다() {
		var corrected = new NoticeDates(Instant.parse("2026-11-09T06:47:00Z"), Instant.parse("2026-10-27T10:34:00Z"),
			Instant.parse("2026-11-20T06:00:00Z"), Instant.parse("2026-11-25T01:00:00Z"));
		var notSpecified = ComparisonCondition.parse(json.readTree(
			"{\"subject\":\"CERTIFICATION\",\"operator\":\"EXISTS\",\"targetCode\":\"ISO_27001\",\"referenceBasis\":\"NOT_SPECIFIED\"}"), null).condition();
		var noticeDate = ComparisonCondition.parse(json.readTree(
			"{\"subject\":\"CERTIFICATION\",\"operator\":\"EXISTS\",\"targetCode\":\"ISO_27001\",\"referenceBasis\":\"NOTICE_DATE\"}"), null).condition();
		assertThat(CertificationJudge.referenceDate(notSpecified, corrected)).as("명시 없음 = 등록 마감(KST)").isEqualTo(LocalDate.of(2026, 11, 20));
		assertThat(CertificationJudge.endReferenceDate(notSpecified, corrected, LocalDate.of(2026, 11, 20))).as("끝 = 입찰 마감")
			.isEqualTo(LocalDate.of(2026, 11, 25));
		assertThat(CertificationJudge.referenceDate(noticeDate, corrected)).as("공고일 = 최초 게시일(000 차수)").isEqualTo(LocalDate.of(2026, 10, 27));

		// 어댑터가 날짜를 못 읽은 공고(NoticeDates.UNKNOWN)는 인증·규모 모두 원문 확인으로 보류
		var judged = new CertificationJudge().judge(notSpecified, List.of(), null, false, NoticeDates.UNKNOWN, DataBasis.COMPANY_SHARED);
		assertThat(judged.status()).isEqualTo(JudgmentStatus.SOURCE_REVIEW_REQUIRED);
		assertThat(judged.reasonCode()).isEqualTo("REFERENCE_DATE_UNKNOWN");
	}
}
