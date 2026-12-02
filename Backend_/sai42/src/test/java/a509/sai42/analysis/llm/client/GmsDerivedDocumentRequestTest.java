package a509.sai42.analysis.llm.client;

import a509.sai42.analysis.llm.api.*;
import a509.sai42.common.domain.DataBasis;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import java.net.URI;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class GmsDerivedDocumentRequestTest {
    @Test void sendsOnlyPdfWithBoundSourceIdentityWithoutParsedJsonOrCompanyData() {
        UUID version=UUID.randomUUID(),id=UUID.randomUUID();
        var provenance=new AssessmentDocument.ParsedContent(UUID.randomUUID(),"a".repeat(64),10,"application/x-hwp",
            UUID.randomUUID(),"prs-fixed","b".repeat(64),"c".repeat(64),UUID.randomUUID());
        var document=new AssessmentDocument(id,version,"RFP","d".repeat(64),20,"application/pdf",
            URI.create("https://bucket.test/derived.pdf?signature=private"),Instant.parse("2026-11-13T10:00:00Z"),provenance);
        var input=new DocumentExtractionInput(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),DataBasis.COMPANY_SHARED,
            UUID.randomUUID(),version,List.of(document));
        var request=new JsonMapper().readTree(new GmsExtractionRequestMapper().map(input,"model","instructions",500).json());
        var parts=request.path("input").get(0).path("content");
        assertEquals(2,parts.size());assertEquals("input_text",parts.get(0).path("type").asString());
        assertEquals("input_file",parts.get(1).path("type").asString());
        assertEquals(document.signedUrl().toASCIIString(),parts.get(1).path("file_url").asString());
        String manifest=parts.get(0).path("text").asString();
        assertTrue(manifest.toLowerCase(Locale.ROOT).matches("(?s).*\\bjson\\b.*"),
            "Responses JSON mode requires json in an input message, not only in instructions");
        assertTrue(manifest.contains(provenance.parseResultId().toString()));
        assertTrue(manifest.contains(provenance.pdfObjectId().toString()));
        assertFalse(request.toString().contains("NOTICE_PARSED_DOCUMENT"));
        assertFalse(request.toString().contains("jsonObjectId"));
        assertFalse(request.toString().contains("jsonSha256"));
        assertFalse(parts.get(0).path("text").asString().contains("signature"));
        assertFalse(request.toString().contains(input.companyId().toString()));assertFalse(request.path("store").asBoolean());
        var second=new AssessmentDocument(UUID.randomUUID(),version,"NOTICE",document.sha256(),20,"application/pdf",document.signedUrl(),document.expiresAt(),provenance);
        assertEquals(2,AssessmentDocument.distinctBySha256(List.of(document,second)).documents().size());
        assertThrows(IllegalArgumentException.class,()->new AssessmentDocument.ParsedContent(provenance.originalObjectId(),"bad-hash",10,"application/x-hwp",
            provenance.parseResultId(),"prs-fixed","b".repeat(64),"c".repeat(64),provenance.pdfObjectId()));
    }
}
