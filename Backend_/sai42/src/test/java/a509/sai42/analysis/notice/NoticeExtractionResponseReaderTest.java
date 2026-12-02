package a509.sai42.analysis.notice;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import a509.sai42.analysis.llm.api.AssessmentFailure;

/** 원문 추출 모드(11-17) 공고 추출 응답 해석·검증. */
class NoticeExtractionResponseReaderTest {

	static final UUID REQUEST = UUID.fromString("00000000-0000-0000-0000-0000000000aa");
	static final UUID EXTRACTION = UUID.fromString("00000000-0000-0000-0000-0000000000bb");
	static final UUID DOC = UUID.fromString("00000000-0000-0000-0000-0000000000dd");
	static final List<NoticeExtractionResponseReader.ManifestDocument> MANIFEST =
		List.of(new NoticeExtractionResponseReader.ManifestDocument(DOC, "STANDARD_NOTICE", "제안요청서.pdf"));

	static String citation(String quote) {
		return "[{\"documentId\":\"" + DOC + "\",\"page\":3,\"location\":\"평가표\",\"quote\":\"" + quote + "\"}]";
	}

	/** 기술 80(정성 50·정량 30, 상위 묶음 아래) + 가격 20 = 100. 자격: AND 아래 면허·실적. 과업 1개. */
	static String response(String criteriaOverride) {
		String criteria = criteriaOverride != null ? criteriaOverride : """
			[{"localId":"tech","parentLocalId":null,"stage":"TECHNICAL","title":"기술평가","detail":"기술","points":null,"unit":"점","method":null,"scoringMethodText":null,"citations":[]},
			 {"localId":"c1","parentLocalId":"tech","stage":"TECHNICAL","title":"사업 이해도","detail":"이해도","points":50,"unit":"점","method":"QUALITATIVE","scoringMethodText":null,"citations":%s},
			 {"localId":"c2","parentLocalId":"tech","stage":"TECHNICAL","title":"수행 실적","detail":"실적","points":30,"unit":"점","method":"QUANTITATIVE","scoringMethodText":"3건 이상 30점","citations":%s},
			 {"localId":"p1","parentLocalId":null,"stage":"PRICE","title":"가격","detail":"가격","points":20,"unit":"점","method":null,"scoringMethodText":null,"citations":%s}]
			""".formatted(citation("사업 이해도 50점"), citation("수행 실적 30점"), citation("가격 20점"));
		return """
			{"schemaVersion":"notice-extraction-response-v1","requestId":"%s",
			 "documents":[{"documentId":"%s","status":"COMPLETE","reason":null}],
			 "criteria":%s,
			 "eligibilityRules":[
			   {"localId":"g","parentLocalId":null,"kind":"LOGICAL","logicalOperator":"AND","category":null,"requirement":null,"mandatory":true,"applicationScope":"ALL","comparison":null,"requiredValue":null,"citations":[]},
			   {"localId":"r1","parentLocalId":"g","kind":"CONDITION","logicalOperator":null,"category":"INDUSTRY_LICENSE","requirement":"소프트웨어사업자(1468)","mandatory":true,"applicationScope":"ALL","comparison":{"subject":"INDUSTRY_LICENSE"},"requiredValue":null,"citations":%s},
			   {"localId":"r2","parentLocalId":"g","kind":"CONDITION","logicalOperator":null,"category":"PROJECT_EXPERIENCE","requirement":"최근 3년 유사 실적 1건","mandatory":true,"applicationScope":"ALL","comparison":{"subject":"PERFORMANCE","operator":"GTE","unit":"COUNT","referenceBasis":"NOTICE_DATE","lookback":{"amount":3,"unit":"YEAR"},"performanceDateBasis":"COMPLETION","jointPerformance":"NOT_SPECIFIED"},"requiredValue":1,"citations":%s}],
			 "tasks":[{"localId":"t1","purpose":"AI 상담 챗봇 구축","technology":"LLM","deliverables":null,"scope":null,"citations":%s}],
			 "unresolved":[]}
			""".formatted(REQUEST, DOC, criteria, citation("업종 1468"), citation("유사 실적"), citation("챗봇 구축"));
	}

	final NoticeExtractionResponseReader reader = new NoticeExtractionResponseReader();

	@Test
	void 정상_응답은_결정적_ID와_인용으로_항목을_만든다() {
		var items = reader.read(response(null), REQUEST, EXTRACTION, MANIFEST);
		assertThat(items.criteria()).hasSize(4);
		assertThat(items.eligibilityRules()).hasSize(3);
		assertThat(items.tasks()).hasSize(1);
		var c1 = items.criteria().get(1);
		assertThat(c1.id()).isEqualTo(NoticeExtractionItems.itemId(EXTRACTION, "criterion", "c1"));
		assertThat(c1.parentId()).isEqualTo(NoticeExtractionItems.itemId(EXTRACTION, "criterion", "tech"));
		assertThat(c1.method()).isEqualTo("QUALITATIVE");
		var citation = items.citations().stream().filter(c -> c.id().equals(c1.citationIds().getFirst())).findFirst().orElseThrow();
		assertThat(citation.fileName()).isEqualTo("제안요청서.pdf");
		assertThat(citation.page()).isEqualTo(3);
		assertThat(items.eligibilityRules().get(2).ruleType()).isEqualTo("PROJECT_EXPERIENCE");
		assertThat(items.eligibilityRules().get(2).comparison().path("subject").asString()).isEqualTo("PERFORMANCE");
		// 같은 응답이면 같은 ID·같은 해시
		assertThat(reader.read(response(null), REQUEST, EXTRACTION, MANIFEST).checksum()).isEqualTo(items.checksum());
		assertThat(ExtractedNoticeInputs.methods(items)).containsOnlyKeys(c1.id(), items.criteria().get(2).id());
	}

	@Test
	void 배점_잎_합이_100이_아니면_거절한다() {
		String criteria = """
			[{"localId":"c1","parentLocalId":null,"stage":"TECHNICAL","title":"이해도","detail":"x","points":70,"unit":"점","method":"QUALITATIVE","scoringMethodText":null,"citations":%s}]
			""".formatted(citation("이해도 70점"));
		assertThatThrownBy(() -> reader.read(response(criteria), REQUEST, EXTRACTION, MANIFEST))
			.isInstanceOf(AssessmentFailure.class).hasMessage("NOTICE_EXTRACTION_POINTS_NOT_100");
	}

	/** 운영 11-17(NIA·경북TP): 공고서만 첨부돼 항목별 배점이 하나도 없으면 평가 항목 0건·배점 미확인으로 받아들인다. */
	@Test
	void 배점이_하나도_없으면_평가_항목_없이_배점_미확인으로_받아들인다() {
		String ratioOnly = """
			[{"localId":"c1","parentLocalId":null,"stage":"TECHNICAL","title":"기술능력평가","detail":"반영비율 90%%","points":null,"unit":"%%","method":null,"scoringMethodText":null,"citations":%s},
			 {"localId":"c2","parentLocalId":null,"stage":"PRICE","title":"입찰가격평가","detail":"반영비율 10%%","points":null,"unit":"%%","method":null,"scoringMethodText":null,"citations":%s}]
			""".formatted(citation("기술능력평가 90%"), citation("입찰가격평가 10%"));
		var items = reader.read(response(ratioOnly), REQUEST, EXTRACTION, MANIFEST);
		assertThat(items.criteria()).isEmpty();
		assertThat(NoticeExtractionResponseReader.pointsUnconfirmed(items)).isTrue();
		assertThat(items.eligibilityRules()).hasSize(3);
		assertThat(items.tasks()).hasSize(1);
		// 배점이 일부라도 있으면 지금처럼 합계를 검사한다
		String partial = ratioOnly.replaceFirst("\"points\":null", "\"points\":70").replaceFirst("\"method\":null", "\"method\":\"QUALITATIVE\"");
		assertThatThrownBy(() -> reader.read(response(partial), REQUEST, EXTRACTION, MANIFEST)).hasMessage("NOTICE_EXTRACTION_POINTS_NOT_100");
		// 평가 항목 자체가 없으면 지금처럼 거절한다. 모델이 배점 미확인 문장을 써도 피해 가지 못한다
		assertThatThrownBy(() -> reader.read(response("[]"), REQUEST, EXTRACTION, MANIFEST)).hasMessage("NOTICE_EXTRACTION_NO_CRITERIA");
		String forged = response("[]").replace("\"unresolved\":[]", "\"unresolved\":[\"" + NoticeExtractionResponseReader.EVALUATION_POINTS_UNCONFIRMED + "\"]");
		assertThatThrownBy(() -> reader.read(forged, REQUEST, EXTRACTION, MANIFEST)).hasMessage("NOTICE_EXTRACTION_NO_CRITERIA");
		// 배점 미확인이어도 자격 규칙 트리 검사는 그대로 한다(조건 아래 조건)
		String badTree = response(ratioOnly).replace("\"parentLocalId\":\"g\",\"kind\":\"CONDITION\",\"logicalOperator\":null,\"category\":\"PROJECT_EXPERIENCE\"",
			"\"parentLocalId\":\"r1\",\"kind\":\"CONDITION\",\"logicalOperator\":null,\"category\":\"PROJECT_EXPERIENCE\"");
		assertThat(badTree).isNotEqualTo(response(ratioOnly));
		assertThatThrownBy(() -> reader.read(badTree, REQUEST, EXTRACTION, MANIFEST)).hasMessage("NOTICE_EXTRACTION_RULE_TREE_INVALID");
	}

	@Test
	void 기술_잎의_방식이나_인용이_없으면_거절한다() {
		String noMethod = """
			[{"localId":"c1","parentLocalId":null,"stage":"TECHNICAL","title":"이해도","detail":"x","points":100,"unit":"점","method":null,"scoringMethodText":null,"citations":%s}]
			""".formatted(citation("이해도"));
		assertThatThrownBy(() -> reader.read(response(noMethod), REQUEST, EXTRACTION, MANIFEST)).hasMessage("NOTICE_EXTRACTION_METHOD_MISSING");
		String noCitation = """
			[{"localId":"c1","parentLocalId":null,"stage":"TECHNICAL","title":"이해도","detail":"x","points":100,"unit":"점","method":"QUALITATIVE","scoringMethodText":null,"citations":[]}]
			""";
		assertThatThrownBy(() -> reader.read(response(noCitation), REQUEST, EXTRACTION, MANIFEST)).hasMessage("NOTICE_EXTRACTION_CITATION_MISSING");
	}

	@Test
	void 요청_ID_문서_미해결이_다르면_거절한다() {
		assertThatThrownBy(() -> reader.read(response(null), UUID.randomUUID(), EXTRACTION, MANIFEST))
			.hasMessage("NOTICE_EXTRACTION_IDENTITY_MISMATCH");
		String partial = response(null).replace("\"status\":\"COMPLETE\"", "\"status\":\"PARTIAL\"");
		assertThatThrownBy(() -> reader.read(partial, REQUEST, EXTRACTION, MANIFEST)).hasMessage("NOTICE_EXTRACTION_DOCUMENT_INCOMPLETE");
		assertThatThrownBy(() -> reader.read("not json", REQUEST, EXTRACTION, MANIFEST)).hasMessage("NOTICE_EXTRACTION_MALFORMED");
	}

	@Test
	void 미해결_항목은_거절하지_않고_추출_결과에_남긴다() {
		String unresolved = response(null).replace("\"unresolved\":[]", "\"unresolved\":[\"가격 구간 산식이 원문에 없다\"]");
		assertThat(reader.read(unresolved, REQUEST, EXTRACTION, MANIFEST).unresolved()).containsExactly("가격 구간 산식이 원문에 없다");
	}

	/** 기술평가표 원배점 100 + 가격 비율 10(잎 합 110)은 받아들이고, 가격 잎 없이 110이면 거절한다(11-17). */
	@Test
	void 기술_원배점_100에_가격_비율이_따로_있으면_받아들인다() {
		String techHundredPlusPrice = """
			[{"localId":"c1","parentLocalId":null,"stage":"TECHNICAL","title":"이해도","detail":"x","points":60,"unit":"점","method":"QUALITATIVE","scoringMethodText":null,"citations":%s},
			 {"localId":"c2","parentLocalId":null,"stage":"TECHNICAL","title":"실적","detail":"x","points":40,"unit":"점","method":"QUANTITATIVE","scoringMethodText":"3건 40점","citations":%s},
			 {"localId":"p1","parentLocalId":null,"stage":"PRICE","title":"가격","detail":"x","points":10,"unit":"점","method":null,"scoringMethodText":null,"citations":%s}]
			""".formatted(citation("이해도 60점"), citation("실적 40점"), citation("가격 10%"));
		assertThat(reader.read(response(techHundredPlusPrice), REQUEST, EXTRACTION, MANIFEST).criteria()).hasSize(3);
		String noPrice = techHundredPlusPrice.replace("\"stage\":\"PRICE\"", "\"stage\":\"TECHNICAL\"").replace("\"method\":null,\"scoringMethodText\":null,\"citations\":"
			+ citation("가격 10%"), "\"method\":\"QUANTITATIVE\",\"scoringMethodText\":null,\"citations\":" + citation("가격 10%"));
		assertThatThrownBy(() -> reader.read(response(noPrice), REQUEST, EXTRACTION, MANIFEST)).hasMessage("NOTICE_EXTRACTION_POINTS_NOT_100");
	}

	/** 실제 GMS 응답(해군 AI 조교 공고, 11-17 수동 호출): 기술 100 + 가격 10, 미해결 2건. 통과해야 한다. */
	@Test
	void 해군_AI_조교_공고_실제_응답을_받아들인다() throws Exception {
		String content = new String(getClass().getResourceAsStream("/notice-extraction/navy-ai-assistant-response.json").readAllBytes(),
			java.nio.charset.StandardCharsets.UTF_8);
		UUID request = UUID.fromString("fd5b9f2e-68c7-76ee-a97e-69aa65db17d0");
		var manifest = List.of(
			new NoticeExtractionResponseReader.ManifestDocument(UUID.fromString("ac44f2fb-6e25-7760-adaa-0814f1185dc9"), "STANDARD_NOTICE", "1. 재공고문.pdf"),
			new NoticeExtractionResponseReader.ManifestDocument(UUID.fromString("adbdbe6b-0fe8-73bc-a92b-809e79a39850"), "SPECIFICATION_ATTACHMENT", "4. 제안요청서.pdf"));
		var items = reader.read(content, request, EXTRACTION, manifest);
		assertThat(items.criteria()).hasSize(27);
		assertThat(items.eligibilityRules()).hasSize(9);
		assertThat(items.tasks()).hasSize(6);
		assertThat(items.unresolved()).hasSize(2);
		assertThat(ExtractedNoticeInputs.methods(items)).hasSize(21);
	}

	@Test
	void 없는_상위나_조건_아래_조건은_거절한다() {
		String dangling = response(null).replace("\"parentLocalId\":\"tech\",\"stage\":\"TECHNICAL\",\"title\":\"사업 이해도\"",
			"\"parentLocalId\":\"nope\",\"stage\":\"TECHNICAL\",\"title\":\"사업 이해도\"");
		assertThatThrownBy(() -> reader.read(dangling, REQUEST, EXTRACTION, MANIFEST)).hasMessage("NOTICE_EXTRACTION_PARENT_MISSING");
		String underCondition = response(null).replace("{\"localId\":\"r2\",\"parentLocalId\":\"g\"", "{\"localId\":\"r2\",\"parentLocalId\":\"r1\"");
		assertThatThrownBy(() -> reader.read(underCondition, REQUEST, EXTRACTION, MANIFEST)).hasMessage("NOTICE_EXTRACTION_RULE_TREE_INVALID");
	}
}
