package a509.sai42.analysis.llm.application;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import a509.sai42.analysis.llm.AssessmentFixtures;
import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.llm.api.ClassificationInput.CompanyFact;
import a509.sai42.analysis.llm.api.DocumentExtractionResponse;
import a509.sai42.analysis.llm.api.DocumentExtractionResponse.*;

/** BE2 187 합의(11-09): 추출 후보가 없는 채택 010은 막지 않고, 추출된 참가 조건은 반드시 010에 대응한다. */
class ExtractedCriteriaAssemblerTest {

	final UUID document = UUID.randomUUID();
	final CompanyFact fact = new CompanyFact("fact-1", "PROFILE_ITEM", "certifications", Map.of(), "ISO 27001 보유", "G2B_VENDOR",
		"PUBLIC_SOURCE_CONFIRMED", List.of());

	DocumentExtractionResponse extraction() {
		return new DocumentExtractionResponse(UUID.randomUUID(), "a".repeat(64), List.of(), List.of(
			new Candidate("elig-1", null, Kind.ELIGIBILITY, "유사 실적", "최근 3년 유사 실적 1건 이상", null, null, null,
				List.of(new Citation(document, 2, "p2:b2", "최근 3년 유사 실적 1건 이상")))), List.of());
	}

	NoticeExtractionApproval.Approved approved(Map<String, UUID> ids) {
		return new NoticeExtractionApproval.Approved("a".repeat(64), AssessmentFixtures.seed(), ids, Map.of(), Map.of(), null, null);
	}

	@Test
	void 추출_후보가_없는_채택_규칙은_010_자체_근거로만_남는다() {
		var result = new ExtractedCriteriaAssembler().assemble(AssessmentFixtures.seed(), extraction(),
			approved(Map.of("elig-1", AssessmentFixtures.RULE_A)), fact);
		assertEquals(List.of(AssessmentFixtures.RULE_A, AssessmentFixtures.RULE_B),
			result.eligibilityRules().stream().map(r -> r.ruleId()).toList());
		var ruleA = result.eligibilityRules().get(0);
		var ruleB = result.eligibilityRules().get(1);
		assertTrue(ruleA.noticeEvidence().stream().anyMatch(ref -> ref.evidenceId().equals(document)),
			"대응된 규칙은 추출 인용 근거를 받는다");
		assertTrue(ruleB.noticeEvidence().isEmpty(), "후보 없는 규칙은 추출 인용 없이 010 근거만(여기서는 없음)");
	}

	/** 같은 010에 자격 후보 둘이 대응되면 마지막 인용만 남기고 진행하지 않는다. 포트 값은 만들 수 없고, 조립기도 거절한다. */
	@Test
	void 같은_010에_자격_후보_둘은_인용을_잃은_채_진행하지_않는다() {
		var two = new DocumentExtractionResponse(UUID.randomUUID(), "a".repeat(64), List.of(), List.of(
			new Candidate("elig-1", null, Kind.ELIGIBILITY, "유사 실적", "1건 이상", null, null, null,
				List.of(new Citation(document, 2, "p2:b2", "최근 3년 유사 실적"))),
			new Candidate("elig-2", null, Kind.ELIGIBILITY, "유사 실적(금액)", "3억 이상", null, null, null,
				List.of(new Citation(document, 2, "p2:b3", "3억원 이상")))), List.of());
		var ids = new java.util.LinkedHashMap<String, UUID>();
		ids.put("elig-1", AssessmentFixtures.RULE_A);
		ids.put("elig-2", AssessmentFixtures.RULE_A);
		assertThrows(IllegalArgumentException.class, () -> new a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource.CandidateMapping(
			ids, UUID.randomUUID(), 1, java.time.Instant.EPOCH, a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource.ApprovalSource.AUTO_MATCH));
		var failure = assertThrows(AssessmentFailure.class, () -> new ExtractedCriteriaAssembler().assemble(AssessmentFixtures.seed(), two,
			approved(ids), fact));
		assertEquals(AssessmentFailure.Kind.VALIDATION, failure.kind());
	}

	@Test
	void 채택_규칙에_없는_고정_ID로_대응된_참가_조건은_여전히_거절한다() {
		var failure = assertThrows(AssessmentFailure.class, () -> new ExtractedCriteriaAssembler().assemble(AssessmentFixtures.seed(),
			extraction(), approved(Map.of("elig-1", UUID.randomUUID())), fact));
		assertEquals(AssessmentFailure.Kind.VALIDATION, failure.kind());
	}
}
