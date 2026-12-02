package a509.sai42.analysis.llm.application;

import java.net.URI;
import java.time.Instant;
import java.util.*;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.*;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.common.domain.DataBasis;
import static org.junit.jupiter.api.Assertions.*;
import static a509.sai42.analysis.llm.api.DocumentExtractionResponse.*;

class CompactExtractionResponseParserTest {
    final JsonMapper mapper = new JsonMapper();
    final CompactExtractionResponseParser parser = new CompactExtractionResponseParser();
    DocumentExtractionResponse fixture() throws Exception {
        try (var in=getClass().getResourceAsStream("/contracts/be3-extraction/1_ready_with_evidence_extraction.json")) {
            var root=(ObjectNode)mapper.readTree(in);root.remove("_note");
            var old=mapper.treeToValue(root,DocumentExtractionResponse.class);
            // The historical DTO fixture predates mandatory wire detail. Form a valid v2 fixture using its own source quotes.
            return new DocumentExtractionResponse(old.requestId(),old.documentManifestHash(),old.documents(),
                old.candidates().stream().map(c->new Candidate(c.candidateId(),c.parentId(),c.kind(),c.title(),
                    c.detail()==null?c.citations().getFirst().quote():c.detail(),c.maxScore(),c.unit(),c.method(),c.citations())).toList(),
                old.extractionCoverage(),old.unresolved());
        }
    }
    DocumentExtractionInput input(DocumentExtractionResponse response) {
        UUID version=UUID.fromString("00000000-0000-0000-0000-000000000001");
        return new DocumentExtractionInput(response.requestId(),UUID.randomUUID(),UUID.randomUUID(),DataBasis.PUBLIC_ONLY,
            UUID.randomUUID(),version,response.documents().stream().map(d->new AssessmentDocument(d.documentId(),version,"RFP",
                "a".repeat(64),100,"application/pdf",URI.create("https://bucket.test/public.pdf"),Instant.parse("2099-01-01T00:00:00Z"))).toList());
    }
    ObjectNode compact(DocumentExtractionResponse response,DocumentExtractionInput input) {
        var root=mapper.createObjectNode().put("r",response.requestId().toString()).put("h",response.documentManifestHash());
        var docs=root.putArray("d");var citations=root.putArray("c");var refs=new LinkedHashMap<Citation,Integer>();
        var ids=input.documents().stream().map(AssessmentDocument::documentId).toList();
        response.documents().forEach(d->{var row=docs.addArray().add(ids.indexOf(d.documentId())).add(d.status().name());row.add(mapper.valueToTree(d.reason()));});
        for(String key:List.of("e","o","b","t"))root.putArray(key);
        for(var c:response.candidates()) {
            String key=switch(c.kind()){case ELIGIBILITY->"e";case TASK->"t";case OFFICIAL_BONUS->"b";default->"o";};
            var row=((ArrayNode)root.get(key)).addArray().add(c.candidateId());row.add(mapper.valueToTree(c.parentId()));
            if(key.equals("o"))row.add(c.kind()==Kind.OFFICIAL_QUANTITATIVE?"QUANTITATIVE":"QUALITATIVE");
            row.add(c.title()).add(c.detail()).add(mapper.valueToTree(c.maxScore())).add(mapper.valueToTree(c.unit())).add(mapper.valueToTree(c.method()));
            var reference=row.addArray();
            for(var cite:c.citations()) {
                if(!refs.containsKey(cite)) {
                    refs.put(cite,refs.size());citations.addArray().add(ids.indexOf(cite.documentId())).add(cite.page()).add(cite.location()).add(cite.quote());
                }
                reference.add(refs.get(cite));
            }
        }
        root.set("x",mapper.valueToTree(response.extractionCoverage()));root.set("u",mapper.valueToTree(response.unresolved()));
        return root;
    }
    @Test void existingBe3Be2ContractSampleRoundTripsEveryFieldAndChecksum() throws Exception {
        var original=fixture();var input=input(original);var wire=compact(original,input);
        var restored=parser.parse(mapper.writeValueAsString(wire),input);
        assertEquals(original,restored);assertEquals(original.checksum(),restored.checksum());
    }
    @Test void sharedQuotesPreserveLogicWhitespaceZeroPointsAndUnknowns() throws Exception {
        var seed=fixture();var input=input(seed);var cite=new Citation(input.documents().getFirst().documentId(),1,"표 1\n각주",
            "A 또는 B 그리고 C. 단, D는 제외.\n기준일 2026-11-13.  0점은 미평가가 아니다.");
        var gates=new Candidate("e-1",null,Kind.ELIGIBILITY,"자격","(A OR B) AND C, D 예외",null,null,null,List.of(cite));
        var bonus=new Candidate("b-1",null,Kind.OFFICIAL_BONUS,"원문 가점","원문 기준",BigDecimal.ZERO,"점","공식 배점",List.of(cite));
        var original=new DocumentExtractionResponse(seed.requestId(),seed.documentManifestHash(),seed.documents(),List.of(gates,bonus),List.of("전 문서 읽음"),List.of("미확인은 없음과 구분"));
        var wire=compact(original,input);assertEquals(1,wire.path("c").size());
        var restored=parser.parse(mapper.writeValueAsString(wire),input);assertEquals(original,restored);
        assertEquals(cite.quote(),restored.candidates().getLast().citations().getFirst().quote());
        assertEquals(BigDecimal.ZERO,restored.candidates().getLast().maxScore());
    }
    @Test void malformedReferencesAndTuplesAreRejectedRatherThanDropped() throws Exception {
        var original=fixture();var input=input(original);var good=compact(original,input);
        var bad=new ArrayList<ObjectNode>();
        var unknown=good.deepCopy();unknown.put("extra","data");bad.add(unknown);
        var missing=good.deepCopy();missing.remove("u");bad.add(missing);
        for(var value:List.<JsonNode>of(mapper.valueToTree(-1),mapper.valueToTree(0.5),mapper.valueToTree(input.documents().size()),mapper.valueToTree("0"))) {
            var altered=good.deepCopy();((ArrayNode)altered.path("c").get(0)).set(0,value);bad.add(altered);
        }
        for(int ref:List.of(-1,good.path("c").size())) {
            var altered=good.deepCopy();var row=(ArrayNode)altered.path("e").get(0);((ArrayNode)row.get(7)).set(0,mapper.valueToTree(ref));bad.add(altered);
        }
        var duplicate=good.deepCopy();var row=(ArrayNode)duplicate.path("e").get(0);((ArrayNode)row.get(7)).add(row.get(7).get(0));bad.add(duplicate);
        var arity=good.deepCopy();((ArrayNode)arity.path("e").get(0)).remove(7);bad.add(arity);
        var optional=good.deepCopy();((ArrayNode)optional.path("e").get(0)).set(6,mapper.valueToTree(12));bad.add(optional);
        var unused=good.deepCopy();((ArrayNode)unused.get("c")).add(unused.path("c").get(0));bad.add(unused);
        for(var wire:bad)assertEquals(AssessmentFailure.Kind.MALFORMED,
            assertThrows(AssessmentFailure.class,()->parser.parse(mapper.writeValueAsString(wire),input)).kind());
    }
    @Test void truncatedJsonAndWrongInputIdentityRemainFailures() throws Exception {
        var original=fixture();var input=input(original);var wire=compact(original,input);String raw=mapper.writeValueAsString(wire);
        assertThrows(AssessmentFailure.class,()->parser.parse(raw.substring(0,raw.length()-1),input));
        wire.put("h",input.documentManifestHash());
        new DocumentExtractionResponseValidator().validate(input,parser.parse(mapper.writeValueAsString(wire),input));
        wire.put("r",UUID.randomUUID().toString());var restored=parser.parse(mapper.writeValueAsString(wire),input);
        assertThrows(AssessmentFailure.class,()->new DocumentExtractionResponseValidator().validate(input,restored));
    }
    @Test void compactTransportReducesRepeatedSyntaxWithoutChangingFixtureContent() throws Exception {
        var original=fixture();var input=input(original);var wire=compact(original,input);
        var restored=parser.parse(mapper.writeValueAsString(wire),input);assertEquals(original,restored);
        // Byte size, not a claim about model latency or quality.
        int compact=mapper.writeValueAsBytes(wire).length;
        int normalized=mapper.writeValueAsBytes(original).length;
        assertTrue(compact<normalized,"Compact transport must eliminate repeated field names/UUIDs");
        System.out.println("COMPACT_FIXTURE_BYTES="+compact+" NORMALIZED_FIXTURE_BYTES="+normalized);
    }
}
