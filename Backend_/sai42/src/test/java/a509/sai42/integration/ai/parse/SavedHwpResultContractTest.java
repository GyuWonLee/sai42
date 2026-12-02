package a509.sai42.integration.ai.parse;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.integration.ai.parse.DocumentProcessContract.*;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.*;

/** Packaged synthetic conversion/PARTIAL fixtures. Real SDK evidence is separate from this portable test. */
class SavedHwpResultContractTest {
    @TempDir Path saved;
    @Test void synthetic_hwps_survive_java_acceptance_and_sink() throws Exception {
        var json=new JsonMapper();var sink=new LocalAiHttpContractTest.FileSink(saved);
        for(String name:List.of("hwp","hwp-partial")) {
            byte[] body=PortableParseServer.fixture(name);var env=json.readTree(body);
            var state=new Status(env.get("serviceJobId").stringValue(),env.get("aiJobId").stringValue(),1,DocumentDomain.NOTICE,env.get("documentId").stringValue(),1L,env.get("noticeVersionId").stringValue(),JobStatus.SUCCEEDED,null,null,true,env.get("parsedDocument").get("parseResultId").stringValue(),env.get("resultContentSha256").stringValue(),DocumentStatus.valueOf(env.get("parsedDocument").get("documentStatus").stringValue()),null,false,1,false,null,"fixture",null);
            var correlation=new Correlation(env.get("serviceJobId").stringValue(),env.get("attemptNo").intValue(),DocumentDomain.NOTICE,
                env.get("documentId").stringValue(),env.get("contentVersion").longValue(),env.get("noticeVersionId").stringValue(),env.get("file").get("sha256").stringValue());
            var result=DocumentProcessVerifier.verifyResult(correlation,state,body,json);
            var locations=ParsedDocumentLocations.read(result,json);sink.accept(UUID.fromString(correlation.serviceJobId()),result,locations);
            sink.accept(UUID.fromString(correlation.serviceJobId()),result,locations);
            assertArrayEquals(body,Files.readAllBytes(saved.resolve(result.parseResultId()+".json")));
            var doc=env.get("parsedDocument");var conversion=doc.get("extensions").get("parseApi").get("conversion");
            assertEquals("DERIVED_HWPX",conversion.get("locationBasis").stringValue());
            assertEquals(correlation.fileSha256(),conversion.get("inputSha256").stringValue());
            assertNotEquals(conversion.get("inputSha256"),conversion.get("derivedSha256"));
            assertTrue(locations.blocks().stream().allMatch(b->b.page()==null));
            assertFalse(doc.get("warnings").isEmpty());
            if(name.equals("hwp-partial"))assertEquals(DocumentStatus.PARTIAL,result.documentStatus());
            else assertEquals(DocumentStatus.PARSED,result.documentStatus());
        }
        assertEquals(2,sink.hashes.size());
    }
}
