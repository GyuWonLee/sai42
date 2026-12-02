package a509.sai42.analysis.input;

import java.io.InputStream;
import java.time.*;
import java.util.*;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.common.idempotency.RequestHasher;
import a509.sai42.integration.storage.*;

/** Bridges an authorized BE2 006→007 projection to shared FileStorage; no arbitrary URL fetch or SQL. */
public final class StoredNoticeAssessmentDocumentSource implements NoticeAssessmentDocumentSource {
    public record StoredDocument(UUID documentId, UUID noticeVersionId, String role, String storageKey,
                                 String sha256, long byteSize, String mimeType, ParsedReference parsed) {
        public StoredDocument(UUID documentId, UUID noticeVersionId, String role, String storageKey,
                              String sha256,long byteSize,String mimeType) {
            this(documentId,noticeVersionId,role,storageKey,sha256,byteSize,mimeType,null);
        }
    }
    public record ParsedReference(UUID originalObjectId,String originalStorageKey,String originalSha256,
                                  long originalByteSize,String originalMimeType,UUID parseResultId,String parseResultKey,
                                  String responseBodySha256,String blocksSha256,UUID pdfObjectId) {
        @Override public String toString() { return "ParsedReference[parseResultId="+parseResultId+", contents=REDACTED]"; }
    }
    public interface References {
        /**
         * Only ACTIVE/DOWNLOADED 006 and STORED/unexpired 007, complete required list under the fixed version.
         * BE2 어댑터가 구현한다(11-11): 그 묶음·포인터 세대의 S1 필수 DOCUMENT 입력 전부, 하나라도 어긋나면 빈 목록.
         */
        List<StoredDocument> findAuthorizedFixedDocuments(UUID noticeVersionId, UUID bundleId, long pointerSeq);
    }
    private final References references; private final FileStorage storage; private final Clock clock;
    private final Duration ttl; private final int maxFiles; private final long maxBytes;
    public StoredNoticeAssessmentDocumentSource(References references, FileStorage storage, Clock clock, Duration ttl, int maxFiles, long maxBytes) {
        this.references=Objects.requireNonNull(references);this.storage=Objects.requireNonNull(storage);this.clock=Objects.requireNonNull(clock);
        this.ttl=Objects.requireNonNull(ttl);this.maxFiles=maxFiles;this.maxBytes=maxBytes;
        if(ttl.isNegative() || ttl.isZero() || maxFiles<=0 || maxBytes<=0 || maxBytes>=Integer.MAX_VALUE) throw new IllegalArgumentException("Document budget");
    }
    @Override public List<AssessmentDocument> findFixedDocuments(UUID version, UUID bundleId, long pointerSeq) {
        Objects.requireNonNull(bundleId);
        if(pointerSeq<=0) throw failure("Fixed adoption pointer is required");
        var refs=List.copyOf(references.findAuthorizedFixedDocuments(version,bundleId,pointerSeq));
        if(refs.isEmpty() || refs.size()>maxFiles) throw failure("Fixed document list unavailable or over budget");
        Set<UUID> ids=new HashSet<>(); long total=0;
        List<AssessmentDocument> result=new ArrayList<>();
        for(var ref:refs) {
            if(!version.equals(ref.noticeVersionId()) || !ids.add(ref.documentId()) || !CanonicalHashing.isSha256Hex(ref.sha256())
                || ref.byteSize()<=0 || ref.byteSize()>maxBytes-total) throw failure("Fixed document identity or size mismatch");
            total+=ref.byteSize();
            if(!"application/pdf".equals(ref.mimeType())) throw failure("A verified PDF is required for extraction");
            // Hash actual stored bytes; a source URL or expired/changed storage object is not a substitute.
            try(InputStream in=storage.open(StorageArea.NOTICE_ATTACHMENTS,ref.storageKey())) {
                byte[] bytes=in.readNBytes((int)ref.byteSize()+1);
                if(bytes.length!=ref.byteSize() || !RequestHasher.sha256(bytes).equals(ref.sha256())) throw failure("Stored document content mismatch");
            } catch(java.io.IOException ex) { throw failure("Stored document unavailable"); }
            AssessmentDocument.ParsedContent parsed=null;
            if(ref.parsed()!=null) {
                var p=ref.parsed();
                if(p.originalByteSize()<=0 || p.originalByteSize()>maxBytes-total) throw failure("Original document bytes exceed budget");
                total+=p.originalByteSize();
                try(InputStream in=storage.open(StorageArea.NOTICE_ATTACHMENTS,p.originalStorageKey())) {
                    byte[] bytes=in.readNBytes((int)p.originalByteSize()+1);
                    if(bytes.length!=p.originalByteSize() || !RequestHasher.sha256(bytes).equals(p.originalSha256()))
                        throw failure("Original document content mismatch");
                } catch(java.io.IOException ex) { throw failure("Original document unavailable"); }
                parsed=new AssessmentDocument.ParsedContent(p.originalObjectId(),p.originalSha256(),p.originalByteSize(),p.originalMimeType(),
                    p.parseResultId(),p.parseResultKey(),p.responseBodySha256(),p.blocksSha256(),p.pdfObjectId());
            }
            Instant issuedAt=clock.instant();
            var url=storage.createSignedReadUrl(StorageArea.NOTICE_ATTACHMENTS,ref.storageKey(),ttl);
            result.add(new AssessmentDocument(ref.documentId(),version,ref.role(),ref.sha256(),ref.byteSize(),ref.mimeType(),url,issuedAt.plus(ttl),parsed));
        }
        return result.stream().sorted(Comparator.comparing(AssessmentDocument::documentId)).toList();
    }
    private static AssessmentFailure failure(String message) { return new AssessmentFailure(AssessmentFailure.Stage.EXTRACTION,AssessmentFailure.Kind.VALIDATION,message); }
}
