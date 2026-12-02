package a509.sai42.analysis.llm.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.util.stream.StreamSupport;
import java.util.Set;

import org.junit.jupiter.api.Test;

import a509.sai42.analysis.llm.api.DocumentExtractionResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * BE3 → BE2 전달용 1단계 추출 결과 합성 표본(11-09)이 BE3 레코드로 그대로 읽히고, BE2 표본(3_ready_with_evidence)과 같은 묶음 문서·009 원문을 가리키는지.
 * BE2가 이 표본으로 CandidateMapping(candidateIds·citationSpans)을 만든다.
 */
class Be3ExtractionSampleContractTest {

	final JsonMapper json = new JsonMapper();

	JsonNode read(String path) throws Exception {
		try (InputStream in = getClass().getResourceAsStream("/contracts/" + path)) {
			return json.readTree(in);
		}
	}

	@Test
	void 추출_표본은_BE3_레코드로_읽히고_BE2_묶음의_요청_입력_문서와_009_원문을_가리킨다() throws Exception {
		var tree = (ObjectNode) read("be3-extraction/1_ready_with_evidence_extraction.json");
		tree.remove("_note");
		var response = json.treeToValue(tree, DocumentExtractionResponse.class);
		var be2 = read("be2-adoption-manifest/3_ready_with_evidence.json");
		var manifest = be2.get("manifest");
		Set<String> inputDocuments = StreamSupport.stream(manifest.get("resultSetInput_RI").spliterator(), false)
			.map(row -> row.get("document_id").asString()).collect(java.util.stream.Collectors.toSet());
		assertThat(inputDocuments).hasSize(2);
		assertThat(response.documents()).extracting(d -> d.documentId().toString())
			.containsExactlyInAnyOrderElementsOf(inputDocuments);
		assertThat(response.candidates()).extracting(DocumentExtractionResponse.Candidate::kind).containsExactly(
			DocumentExtractionResponse.Kind.ELIGIBILITY, DocumentExtractionResponse.Kind.ELIGIBILITY, DocumentExtractionResponse.Kind.ELIGIBILITY,
			DocumentExtractionResponse.Kind.OFFICIAL_QUALITATIVE, DocumentExtractionResponse.Kind.OFFICIAL_QUALITATIVE,
			DocumentExtractionResponse.Kind.OFFICIAL_QUANTITATIVE, DocumentExtractionResponse.Kind.TASK, DocumentExtractionResponse.Kind.TASK);
		assertThat(response.candidates()).flatExtracting(DocumentExtractionResponse.Candidate::citations)
			.allSatisfy(c -> assertThat(inputDocuments).contains(c.documentId().toString()))
			.allSatisfy(c -> assertThat(c.page()).isBetween(1, 4));

		var tasks = response.candidates(DocumentExtractionResponse.Kind.TASK);
		assertTaskQuotes(tasks.get(0), manifest, "D-4");
		assertTaskQuotes(tasks.get(1), manifest, "T-5");
		assertThat(response.unresolved()).isEmpty();

		JsonNode finalResponse;
		try (InputStream in = getClass().getResourceAsStream("/contract/postprocess-v1/02-final.response.json")) {
			finalResponse = json.readTree(in);
		}
		var sourceQuotes = StreamSupport.stream(finalResponse.get("evidence").spliterator(), false)
			.filter(row -> "SYNA".equals(row.path("documentId").asString()))
			.map(row -> row.get("quote").asString()).toList();
		assertThat(response.candidates(DocumentExtractionResponse.Kind.ELIGIBILITY))
			.flatExtracting(DocumentExtractionResponse.Candidate::citations)
			.allSatisfy(c -> assertThat(sourceQuotes).anyMatch(quote -> quote.contains(c.quote())));
	}

	private static void assertTaskQuotes(DocumentExtractionResponse.Candidate task, JsonNode manifest, String itemId) {
		var expected = StreamSupport.stream(manifest.get("representativeTasks_011_013_009_006").spliterator(), false)
			.filter(row -> itemId.equals(row.get("item_id").asString())).toList();
		assertThat(expected).isNotEmpty();
		assertThat(task.citations()).extracting(DocumentExtractionResponse.Citation::quote)
			.containsExactlyInAnyOrderElementsOf(expected.stream().map(row -> row.get("quote_text").asString()).toList());
		assertThat(task.citations()).allSatisfy(c -> {
			assertThat(c.documentId().toString()).isEqualTo(expected.getFirst().get("document_id").asString());
			if (expected.getFirst().get("page_no").isNull()) {
				assertThat(c.page()).isEqualTo(1);
				assertThat(expected).anyMatch(row -> row.get("span_key").asString().endsWith(":" + c.location()));
			} else {
				assertThat(c.page()).isEqualTo(expected.getFirst().get("page_no").asInt());
			}
		});
	}
}
