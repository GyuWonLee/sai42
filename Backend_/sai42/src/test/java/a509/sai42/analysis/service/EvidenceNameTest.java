package a509.sai42.analysis.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import a509.sai42.company.api.RevisionEvidence;

/** 8.2 평가 기준 "근거 있음" 행에 근거 이름(특허명·과제명)을 붙이는 규칙. */
class EvidenceNameTest {

	private static RevisionEvidence.Content content(String type, String title, Object value) {
		return new RevisionEvidence.Content(type, title, "field", Map.of(), value, null, null, null);
	}

	@Test
	void 특허는_값의_이름을_수행_이력은_제목의_과제명을_쓰고_이름이_없으면_null이다() {
		assertEquals("AI 기반 문항 자동 생성 방법",
			CompanyAnalysisEvidenceAccess.evidenceName(content("PATENT", "KIPRIS_PATENT patents",
				Map.of("applicationNo", "1020250000001", "title", "AI 기반 문항 자동 생성 방법"))));
		assertEquals("공공 데이터 의미 기반 검색 구축",
			CompanyAnalysisEvidenceAccess.evidenceName(content("PROJECT_EXPERIENCE", "NTIS 수행 이력 2025: 공공 데이터 의미 기반 검색 구축", null)));
		assertNull(CompanyAnalysisEvidenceAccess.evidenceName(content("REGISTRATION", "G2B_VENDOR supplyProducts", List.of("소프트웨어"))));
		assertNull(CompanyAnalysisEvidenceAccess.evidenceName(null));
	}

	@Test
	void 정해진_문구_뒤에_근거_이름을_최대_3개_붙이고_이름이_없으면_문구_그대로다() {
		String phrase = "회사 근거를 확인했습니다.";
		Map<String, Object> patent = Map.of("sourceCode", "KIPRIS_PATENT", "name", "AI 기반 문항 자동 생성 방법");
		Map<String, Object> vendor = Map.of("sourceCode", "G2B_VENDOR");
		assertEquals(phrase + " 근거: AI 기반 문항 자동 생성 방법", AnalysisResponseAssembler.withEvidenceNames(phrase, List.of(patent, vendor, patent)));
		assertEquals(phrase, AnalysisResponseAssembler.withEvidenceNames(phrase, List.of(vendor)));
		assertEquals(phrase, AnalysisResponseAssembler.withEvidenceNames(phrase, List.of()));
		List<Object> many = List.of(Map.of("name", "a"), Map.of("name", "b"), Map.of("name", "c"), Map.of("name", "d"), Map.of("name", "e"));
		assertEquals(phrase + " 근거: a, b, c 외 2건", AnalysisResponseAssembler.withEvidenceNames(phrase, many));
		assertNull(AnalysisResponseAssembler.withEvidenceNames(null, List.of(patent)));
	}
}
