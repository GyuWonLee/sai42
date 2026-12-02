package a509.sai42.integration.ai.parse;

import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.integration.ai.parse.DocumentProcessContract.*;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.*;
import a509.sai42.notice.parse.ParseResultSink;

/** Owned loopback HTTP double by default; optional external Python API smoke through NOTICE_AI_TEST_* env. */
class LocalAiHttpContractTest {
    final JsonMapper json=new JsonMapper();
    @TempDir Path saved;
    PortableParseServer owned;
    String api,files,token;
    @BeforeEach void start() throws Exception {
        api=System.getenv("NOTICE_AI_TEST_URL");
        if(api==null) {owned=new PortableParseServer();api=owned.url();files=api+"/files";token=PortableParseServer.TOKEN;}
        else {files=Objects.requireNonNull(System.getenv("NOTICE_AI_TEST_FILES_URL"));token=Objects.requireNonNull(System.getenv("NOTICE_AI_TEST_TOKEN"));}
        if(!api.startsWith("http://127.0.0.1:") || !files.startsWith("http://127.0.0.1:"))throw new IllegalArgumentException("Smoke endpoints must be owned loopback servers");
    }
    @AfterEach void stop(){if(owned!=null)owned.close();}
    DocumentParseApiClient client(String credential) {return new DocumentParseApiClient(RestClient.builder().baseUrl(api).build(),credential,json);}
    Request request(String mode,boolean badHash) throws Exception {
        String fixture=Set.of("hwp","ocr","partial").contains(mode)?mode:"normal";
        var env=json.readTree(PortableParseServer.fixture(fixture));
        String digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(mode.getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
        return Request.notice(UUID.randomUUID().toString(),1,env.get("documentId").stringValue(),1,env.get("noticeVersionId").stringValue(),
            new FileRef(files+"/"+mode+".pdf",Instant.now().plusSeconds(300),FileFormat.PDF,mode+".pdf",mode.length(),badHash?"0".repeat(64):digest));
    }
    Status terminal(DocumentParseApiClient client,Request request,String job) throws Exception {
        for(int i=0;i<200;i++) {
            var state=client.status(request,job);
            if(state.status()!=JobStatus.QUEUED && state.status()!=JobStatus.PROCESSING)return state;
            Thread.sleep(25);
        }
        fail("Local API did not terminate");return null;
    }
    @Test void auth_normal_retry_correlation_and_result_seal() throws Exception {
        var request=request("normal",false);
        var error=assertThrows(DocumentParseApiException.class,()->client("wrong").submit(request));
        assertEquals(401,error.httpStatus());
        var client=client(token);var accepted=client.submit(request);
        var retry=client.submit(request);assertEquals(accepted.aiJobId(),retry.aiJobId());assertEquals(RequestDisposition.EXISTING_JOB,retry.requestDisposition());
        var state=terminal(client,request,accepted.aiJobId());assertEquals(DocumentStatus.PARSED,state.documentStatus());
        byte[] raw=client.resultBytes(accepted.aiJobId());var verified=DocumentProcessVerifier.verifyResult(request,state,raw,json);
        assertArrayEquals(raw,verified.rawBody());assertEquals(accepted.documentId(),request.documentId());
        byte[] tampered=raw.clone();tampered[raw.length/2]^=1;
        assertThrows(Violation.class,()->DocumentProcessVerifier.verifyResult(request,state,tampered,json));
        assertEquals(1,ParsedDocumentLocations.read(verified,json).blocks().size());
    }
    @Test void hash_partial_failure_and_cancel_remain_distinct() throws Exception {
        var client=client(token);
        var bad=request("normal",true);var a=client.submit(bad);var failed=terminal(client,bad,a.aiJobId());
        assertEquals(JobStatus.FAILED,failed.status());assertEquals("HASH_MISMATCH",failed.error().code());
        var partial=request("partial",false);a=client.submit(partial);var state=terminal(client,partial,a.aiJobId());
        assertEquals(JobStatus.SUCCEEDED,state.status());assertEquals(DocumentStatus.PARTIAL,state.documentStatus());
        assertEquals("PARTIAL",DocumentProcessVerifier.verifyResult(partial,state,client.resultBytes(a.aiJobId()),json).coverageState());
        var broken=request("failure",false);a=client.submit(broken);state=terminal(client,broken,a.aiJobId());
        assertEquals(JobStatus.FAILED,state.status());assertEquals("AI_PARSE_FAILED",state.error().code());
        var cancel=request("cancel",false);a=client.submit(cancel);
        var cancellation=client.cancel(Correlation.of(cancel),a.aiJobId(),"USER_CANCELLED");
        assertEquals(cancel.serviceJobId(),cancellation.serviceJobId());
        assertEquals(JobStatus.CANCELLED,terminal(client,cancel,a.aiJobId()).status());
    }
    @Test void sink_adapter_preserves_raw_conversion_ocr_partial_and_idempotency() throws Exception {
        var client=client(token);var sink=new FileSink(saved);
        for(String mode:List.of("hwp","ocr")) {
            var request=request(mode,false);var accepted=client.submit(request);var state=terminal(client,request,accepted.aiJobId());
            var result=DocumentProcessVerifier.verifyResult(request,state,client.resultBytes(accepted.aiJobId()),json);
            var locations=ParsedDocumentLocations.read(result,json);UUID run=UUID.fromString(request.serviceJobId());
            sink.accept(run,result,locations);sink.accept(run,result,locations);
            byte[] restored=Files.readAllBytes(saved.resolve(result.parseResultId()+".json"));assertArrayEquals(result.rawBody(),restored);
            var doc=json.readTree(restored).get("parsedDocument");var pa=doc.get("extensions").get("parseApi");
            if(mode.equals("hwp")) {
                assertEquals(request.file().sha256(),pa.get("conversion").get("inputSha256").stringValue());
                assertEquals("d".repeat(64),pa.get("conversion").get("derivedSha256").stringValue());
                assertEquals("DERIVED_HWPX",pa.get("conversion").get("locationBasis").stringValue());
                assertNull(locations.blocks().getFirst().page());assertFalse(doc.get("warnings").isEmpty());
            } else {
                assertEquals(DocumentStatus.PARTIAL,result.documentStatus());assertEquals("OCR",locations.blocks().getFirst().location().get("source").stringValue());
                assertFalse(pa.get("ocrSources").isEmpty());
            }
            var conflicting=new VerifiedResult(result.rawBody(),result.parseResultId(),"f".repeat(64),result.documentStatus(),result.coverageState(),result.parseIdentitySha256(),result.pipelineVersion(),result.blocksSha256());
            assertThrows(IllegalStateException.class,()->sink.accept(run,conflicting,locations));
        }
        assertEquals(2,sink.hashes.size());
    }
    /** Test-only owner adapter. No domain tables or production registration. */
    static class FileSink implements ParseResultSink {
        final Path root;final Map<String,String> hashes=new HashMap<>();
        FileSink(Path root){this.root=root;}
        public void accept(UUID run,VerifiedResult result,ParsedDocumentLocations.Parsed locations) {
            var previous=hashes.putIfAbsent(result.parseResultId(),result.resultContentSha256());
            if(previous!=null && !previous.equals(result.resultContentSha256()))throw new IllegalStateException("conflicting result identity");
            if(previous!=null)return;
            try {Files.write(root.resolve(result.parseResultId()+".json"),result.rawBody(),StandardOpenOption.CREATE_NEW);}
            catch(java.io.IOException e){throw new IllegalStateException("test sink failed");}
        }
    }
}
