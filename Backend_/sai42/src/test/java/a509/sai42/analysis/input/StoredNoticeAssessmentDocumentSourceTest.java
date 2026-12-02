package a509.sai42.analysis.input;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import a509.sai42.integration.storage.*;
import a509.sai42.common.idempotency.RequestHasher;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class StoredNoticeAssessmentDocumentSourceTest {
    static final java.util.UUID BUNDLE=java.util.UUID.randomUUID();
    UUID version=UUID.randomUUID(),doc=UUID.randomUUID();
    FileStorage storage=mock(FileStorage.class);
    byte[] bytes="test-pdf".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    Clock clock=Clock.fixed(Instant.parse("2026-11-03T00:00:00Z"),ZoneOffset.UTC);
    StoredNoticeAssessmentDocumentSource.StoredDocument ref(String hash,long size) {
        return new StoredNoticeAssessmentDocumentSource.StoredDocument(doc,version,"SPECIFICATION_ATTACHMENT","2026/11/test.pdf",hash,size,"application/pdf");
    }
    @Test void signsOnlyAfterActualBytesMatchFixedHashAndSize() {
        when(storage.open(any(),any())).thenReturn(new ByteArrayInputStream(bytes));
        when(storage.createSignedReadUrl(any(),any(),any())).thenReturn(URI.create("https://bucket.test/file?signature=secret"));
        var source=new StoredNoticeAssessmentDocumentSource((v,b,p)->List.of(ref(RequestHasher.sha256(bytes),bytes.length)),storage,clock,Duration.ofMinutes(5),5,1000);
        var result=source.findFixedDocuments(version,BUNDLE,1);assertEquals(1,result.size());assertEquals(clock.instant().plusSeconds(300),result.getFirst().expiresAt());
        assertFalse(result.getFirst().toString().contains("secret"));verify(storage).createSignedReadUrl(StorageArea.NOTICE_ATTACHMENTS,"2026/11/test.pdf",Duration.ofMinutes(5));
    }
    @Test void changedBytesNeverReceiveSignedUrl() {
        when(storage.open(any(),any())).thenReturn(new ByteArrayInputStream(bytes));
        var source=new StoredNoticeAssessmentDocumentSource((v,b,p)->List.of(ref("a".repeat(64),bytes.length)),storage,clock,Duration.ofMinutes(5),5,1000);
        assertThrows(RuntimeException.class,()->source.findFixedDocuments(version,BUNDLE,1));verify(storage,never()).createSignedReadUrl(any(),any(),any());
    }
    @Test void oversizedAndEmptyDocumentSetsFailClosed() {
        var source=new StoredNoticeAssessmentDocumentSource((v,b,p)->List.of(),storage,clock,Duration.ofMinutes(5),5,10);
        assertThrows(RuntimeException.class,()->source.findFixedDocuments(version,BUNDLE,1));
        var large=new StoredNoticeAssessmentDocumentSource((v,b,p)->List.of(ref("a".repeat(64),11)),storage,clock,Duration.ofMinutes(5),5,10);
        assertThrows(RuntimeException.class,()->large.findFixedDocuments(version,BUNDLE,1));verifyNoInteractions(storage);
    }
    @Test void derivedPdfKeepsOriginalAndFixedParseIdentityWithoutJsonStorage() {
        byte[] original="original-hwp".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var parsed=new StoredNoticeAssessmentDocumentSource.ParsedReference(UUID.randomUUID(),"source.hwp",RequestHasher.sha256(original),original.length,
            "application/x-hwp",UUID.randomUUID(),"prs-fixed","b".repeat(64),"c".repeat(64),UUID.randomUUID());
        var ref=new StoredNoticeAssessmentDocumentSource.StoredDocument(doc,version,"RFP","derived.pdf",RequestHasher.sha256(bytes),bytes.length,"application/pdf",parsed);
        var references=mock(StoredNoticeAssessmentDocumentSource.References.class);
        when(references.findAuthorizedFixedDocuments(version,BUNDLE,1)).thenReturn(List.of(ref));
        when(storage.open(StorageArea.NOTICE_ATTACHMENTS,"derived.pdf")).thenAnswer(i->new ByteArrayInputStream(bytes));
        when(storage.open(StorageArea.NOTICE_ATTACHMENTS,"source.hwp")).thenAnswer(i->new ByteArrayInputStream(original));
        when(storage.createSignedReadUrl(any(),any(),any())).thenReturn(URI.create("https://bucket.test/derived.pdf?signature=secret"));
        var source=new StoredNoticeAssessmentDocumentSource(references,storage,clock,Duration.ofMinutes(5),5,2000);
        var result=source.findFixedDocuments(version,BUNDLE,1).getFirst();
        assertEquals(parsed.originalSha256(),result.parsedContent().originalSha256());
        assertEquals(parsed.parseResultId(),result.parsedContent().parseResultId());
        assertEquals(parsed.pdfObjectId(),result.parsedContent().pdfObjectId());
        verify(storage,never()).store(any(),any(),any(),any());verify(storage,never()).delete(any(),any());
        verify(storage,times(2)).open(any(),any());
        clearInvocations(references,storage);
        when(storage.open(StorageArea.NOTICE_ATTACHMENTS,"source.hwp")).thenReturn(new ByteArrayInputStream(bytes));
        assertThrows(RuntimeException.class,()->source.findFixedDocuments(version,BUNDLE,1));
        verify(storage,never()).createSignedReadUrl(any(),any(),any());
        verify(storage,never()).store(any(),any(),any(),any());
    }
}
