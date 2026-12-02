package a509.sai42.analysis.eligibility;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import a509.sai42.analysis.eligibility.StructuredEligibilityJudge.Basis;
import a509.sai42.analysis.eligibility.StructuredEligibilityJudge.Judgment;
import a509.sai42.analysis.input.NoticeStructuredLimitSource;

/** §2(11-10): 정형 제한 판정 → 112 필터 결과 행. 불명은 통과·제외로 바꾸지 않는다. */
class StructuredFilterResultsTest {

	final UUID version = UUID.randomUUID(), source = UUID.randomUUID(), item = UUID.randomUUID();

	ProfileEligibilityInputs inputs() {
		return new ProfileEligibilityInputs(List.of(), List.of(), false, List.of(
			new ProfileEligibilityInputs.UsedItem("industryCodes", item, "G2B_VENDOR", Basis.PUBLIC),
			new ProfileEligibilityInputs.UsedItem("headquartersRegion", null, "USER_SUPPLEMENT", Basis.USER_INPUT)), 0);
	}

	@Test
	void 판정별_상태와_사유와_근거를_그대로_옮긴다() {
		var provenance = new StructuredEligibilityService.Provenance(version, source, NoticeStructuredLimitSource.Status.COLLECTED,
			"a".repeat(64), NoticeStructuredLimitSource.Status.EMPTY, null);
		var result = new StructuredEligibilityService.Result(
			new Judgment(JudgmentStatus.PARTICIPATION_RESTRICTED, "INDUSTRY_NOT_HELD", Basis.PUBLIC),
			null, new Judgment(JudgmentStatus.SATISFIED, "NOT_SANCTIONED", Basis.PUBLIC), provenance, inputs());

		var rows = StructuredFilterResults.rows(result);
		assertEquals(List.of(StructuredFilterResults.INDUSTRY, StructuredFilterResults.REGION, StructuredFilterResults.SANCTION),
			rows.stream().map(StructuredFilterResults.Row::ruleCode).toList());
		assertEquals(List.of(FilterResultJudge.Status.EXCLUDED, FilterResultJudge.Status.NOT_APPLICABLE, FilterResultJudge.Status.PASSED),
			StructuredFilterResults.statuses(rows));
		assertEquals("INDUSTRY_NOT_HELD", rows.get(0).reason());
		assertEquals("NO_STRUCTURED_LIMIT", rows.get(1).reason());
		assertEquals(item.toString(), rows.get(0).inputRefs().getFirst().get("itemId"));
		assertEquals("LICENSE_LIMIT", rows.get(0).basisRefs().getFirst().get("type"));
		assertEquals(source.toString(), rows.get(0).basisRefs().getFirst().get("sourceVersionId"));
		assertEquals("a".repeat(64), rows.get(0).basisRefs().getFirst().get("contentSha256"));
		assertEquals("headquartersRegion", rows.get(1).inputRefs().getFirst().get("field"));
		assertTrue(rows.get(2).basisRefs().isEmpty());
	}

	/** BE1 11-11: 제재로 참가 제한이면 걸린 제재(사유·근거 법령 포함)를 근거로 남겨 미충족 이유를 보여 준다. */
	@Test
	void 제재_참가_제한은_걸린_제재를_근거로_남긴다() {
		var detail = new java.util.LinkedHashMap<String, String>();
		detail.put("agency", "조달청");
		detail.put("from", "2026-11-01");
		detail.put("until", null);
		detail.put("progress", "제재");
		detail.put("reason", "입찰 담합");
		detail.put("lawName", "국가계약법");
		detail.put("referenceDate", "2026-11-20");
		var rows = StructuredFilterResults.rows(new StructuredEligibilityService.Result(null, null,
			new Judgment(JudgmentStatus.PARTICIPATION_RESTRICTED, "SANCTIONED_AT_DEADLINE", Basis.PUBLIC, detail), null, inputs()));
		var sanction = rows.get(2);
		assertEquals(FilterResultJudge.Status.EXCLUDED, sanction.status());
		var ref = sanction.basisRefs().getFirst();
		assertEquals("SANCTION_RECORD", ref.get("type"));
		assertEquals("PROFILE_COLLECTION", ref.get("observedAt"));
		assertEquals("입찰 담합", ref.get("reason"));
		assertEquals("국가계약법", ref.get("lawName"));
		assertEquals("2026-11-20", ref.get("referenceDate"));
		assertTrue(ref.containsKey("until"));
	}

	@Test
	void 회사_정보_필요와_원문_확인_필요는_불명으로_남긴다() {
		for (var status : List.of(JudgmentStatus.COMPANY_INFO_REQUIRED, JudgmentStatus.SOURCE_REVIEW_REQUIRED, JudgmentStatus.ACTION_REQUIRED)) {
			assertEquals(FilterResultJudge.Status.UNDETERMINED,
				StructuredFilterResults.status(new Judgment(status, "REASON", Basis.NONE)), status.name());
		}
		// 정형값 출처가 없으면(포트 미구현) 근거 참조 없이 불명으로 남는다
		var unavailable = new Judgment(JudgmentStatus.SOURCE_REVIEW_REQUIRED, StructuredEligibilityService.SOURCE_UNAVAILABLE, Basis.NONE);
		var rows = StructuredFilterResults.rows(new StructuredEligibilityService.Result(unavailable, unavailable,
			new Judgment(JudgmentStatus.SATISFIED, "NOT_SANCTIONED", Basis.PUBLIC), null, inputs()));
		assertEquals(FilterResultJudge.Status.UNDETERMINED, rows.get(0).status());
		assertTrue(rows.get(0).basisRefs().isEmpty());
	}
}
