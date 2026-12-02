package a509.sai42.analysis.llm.application;

import java.net.URI;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.common.domain.DataBasis;
import static a509.sai42.analysis.llm.api.DocumentExtractionResponse.*;
import static org.junit.jupiter.api.Assertions.*;

class DocumentExtractionResponseValidatorTest {
    UUID version=UUID.randomUUID(),doc=UUID.randomUUID(),id=UUID.randomUUID(),profile=UUID.randomUUID();
    DocumentExtractionInput input() { return new DocumentExtractionInput(id,UUID.randomUUID(),UUID.randomUUID(),DataBasis.PUBLIC_ONLY,profile,version,
        List.of(new AssessmentDocument(doc,version,"RFP","a".repeat(64),10,"application/pdf",URI.create("https://bucket.test/file"),Instant.parse("2026-12-01T00:00:00Z")))); }
    Candidate candidate(String key,String parent,UUID document) { return new Candidate(key,parent,Kind.OFFICIAL_QUALITATIVE,"기술 대응","상세 기준",new java.math.BigDecimal("10"),"점","QUALITATIVE",List.of(new Citation(document,1,"table 1","정확한 원문"))); }
    DocumentExtractionResponse response(DocumentExtractionInput input,List<Candidate> candidates,ReadStatus status) { return new DocumentExtractionResponse(id,input.documentManifestHash(),List.of(new DocumentRead(doc,status,status==ReadStatus.COMPLETE?null:"unreadable page")),candidates,List.of("p1-3 read"),List.of()); }
    @Test void completeCitedCandidateNeedsBe2ReviewNotAutomaticAdoption() {
        var input=input();assertEquals(DocumentExtractionResponseValidator.Verdict.READY_FOR_BE2_REVIEW,new DocumentExtractionResponseValidator().validate(input,response(input,List.of(candidate("c1",null,doc)),ReadStatus.COMPLETE)));
    }
    @Test void legacyMissingOfficialAllocationOrMethodDoesNotOptIntoScopedReview() {
        var input=input();var validator=new DocumentExtractionResponseValidator();
        for(var kind:List.of(Kind.OFFICIAL_BONUS,Kind.OFFICIAL_QUANTITATIVE,Kind.OFFICIAL_QUALITATIVE)) {
            var candidate=new Candidate("missing",null,kind,"채택 단계 확인","원문 후보",null,null,null,List.of(new Citation(doc,1,"table 1","원문")));
            var legacy=response(input,List.of(candidate),ReadStatus.COMPLETE);
            assertTrue(new ExtractionReviewPolicy().assess(legacy).heldScopes().isEmpty());
            assertEquals(DocumentExtractionResponseValidator.Verdict.REVIEW_REQUIRED,validator.validate(input,legacy));
            var scoped=new DocumentExtractionResponse(legacy.requestId(),legacy.documentManifestHash(),legacy.documents(),legacy.candidates(),legacy.extractionCoverage(),legacy.unresolved(),new ExtractionReview(List.of(),List.of()));
            assertEquals(DocumentExtractionResponseValidator.Verdict.SCOPED_REVIEW,validator.validate(input,scoped));
        }
    }
    @Test void partialAndEmptyAreReviewRequiredNeverNormalZero() {
        var input=input();var validator=new DocumentExtractionResponseValidator();
        assertEquals(DocumentExtractionResponseValidator.Verdict.REVIEW_REQUIRED,validator.validate(input,response(input,List.of(),ReadStatus.COMPLETE)));
        assertEquals(DocumentExtractionResponseValidator.Verdict.REVIEW_REQUIRED,validator.validate(input,response(input,List.of(candidate("c1",null,doc)),ReadStatus.PARTIAL)));
    }
    @Test void foreignCitationDuplicateAndCyclesReject() {
        var input=input();var validator=new DocumentExtractionResponseValidator();
        assertThrows(AssessmentFailure.class,()->validator.validate(input,response(input,List.of(candidate("c1",null,UUID.randomUUID())),ReadStatus.COMPLETE)));
        assertThrows(AssessmentFailure.class,()->validator.validate(input,response(input,List.of(candidate("c1",null,doc),candidate("c1",null,doc)),ReadStatus.COMPLETE)));
        assertThrows(AssessmentFailure.class,()->validator.validate(input,response(input,List.of(candidate("c1","c2",doc),candidate("c2","c1",doc)),ReadStatus.COMPLETE)));
    }
    @Test void refreshedUrlKeepsSemanticManifestButAnotherProfileRevisionChangesInputIdentity() {
        var a=input();var document=a.documents().getFirst();
        var urlChanged=new AssessmentDocument(doc,version,"RFP",document.sha256(),10,"application/pdf",URI.create("https://bucket.test/file?new=token"),document.expiresAt().plusSeconds(1));
        var b=new DocumentExtractionInput(a.requestId(),a.analysisId(),a.companyId(),a.dataBasis(),a.profileRevisionId(),version,List.of(urlChanged));
        assertEquals(a.checksum(),b.checksum());
        var c=new DocumentExtractionInput(a.requestId(),a.analysisId(),a.companyId(),a.dataBasis(),UUID.randomUUID(),version,List.of(urlChanged));
        assertNotEquals(a.checksum(),c.checksum());
    }
    @Test void contractShapeParsesGroupsIntoKindsAndRejectsUnknownEvaluationType() {
        var input=input();
        String body="{\"requestId\":\""+id+"\",\"documentManifestHash\":\""+input.documentManifestHash()+"\","
            +"\"documentReadStatus\":[{\"documentId\":\""+doc+"\",\"status\":\"COMPLETE\",\"reason\":null}],"
            +"\"eligibilityCandidates\":[{\"candidateId\":\"elig-1\",\"parentId\":null,\"title\":\"실적\",\"detail\":\"3년 1건\",\"originalPoints\":null,\"unit\":null,\"method\":null,"
            +"\"noticeCitations\":[{\"documentId\":\""+doc+"\",\"page\":2,\"location\":\"2장\",\"quote\":\"최근 3년\"}]}],"
            +"\"officialCriteria\":[{\"candidateId\":\"crit-1\",\"parentId\":null,\"evaluationType\":\"QUANTITATIVE\",\"title\":\"가격\",\"detail\":\"산식\",\"originalPoints\":20,\"unit\":\"점\",\"method\":\"비율\","
            +"\"noticeCitations\":[{\"documentId\":\""+doc+"\",\"page\":5,\"location\":\"표 1\",\"quote\":\"가격 20점\"}]}],"
            +"\"officialBonusCriteria\":[],\"taskCandidates\":[{\"candidateId\":\"task-1\",\"parentId\":null,\"title\":\"검색 구축\",\"detail\":\"포털\",\"originalPoints\":null,\"unit\":null,\"method\":null,"
            +"\"noticeCitations\":[{\"documentId\":\""+doc+"\",\"page\":7,\"location\":\"과업\",\"quote\":\"검색 구축\"}]}],"
            +"\"extractionCoverage\":[\"p1-9 읽음\"],\"unresolvedItems\":[]}";
        var parsed=new DocumentExtractionResponseParser().parse(body);
        assertEquals(List.of(Kind.ELIGIBILITY,Kind.OFFICIAL_QUANTITATIVE,Kind.TASK),parsed.candidates().stream().map(Candidate::kind).toList());
        assertEquals(new java.math.BigDecimal("20"),parsed.candidates(Kind.OFFICIAL_QUANTITATIVE).getFirst().maxScore());
        assertEquals(List.of("p1-9 읽음"),parsed.extractionCoverage());
        assertEquals(DocumentExtractionResponseValidator.Verdict.READY_FOR_BE2_REVIEW,new DocumentExtractionResponseValidator().validate(input,parsed));
        assertEquals(AssessmentFailure.Kind.MALFORMED,assertThrows(AssessmentFailure.class,()->new DocumentExtractionResponseParser().parse(body.replace("QUANTITATIVE","OTHER"))).kind());
        assertEquals(AssessmentFailure.Kind.MALFORMED,assertThrows(AssessmentFailure.class,()->new DocumentExtractionResponseParser().parse(body.replace("\"extractionCoverage\":[\"p1-9 읽음\"],",""))).kind());
    }
}
