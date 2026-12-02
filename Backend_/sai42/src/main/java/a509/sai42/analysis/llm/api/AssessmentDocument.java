package a509.sai42.analysis.llm.api;

import java.net.URI;
import java.time.Instant;
import java.util.*;

/** URL is an expiring transport reference, never a document identity. Do not log it. */
public record AssessmentDocument(UUID documentId, UUID noticeVersionId, String role, String sha256,
                                 long byteSize, String mimeType, URI signedUrl, Instant expiresAt, ParsedContent parsedContent) {
    public AssessmentDocument(UUID documentId, UUID noticeVersionId, String role, String sha256,
                              long byteSize, String mimeType, URI signedUrl, Instant expiresAt) {
        this(documentId,noticeVersionId,role,sha256,byteSize,mimeType,signedUrl,expiresAt,null);
    }
    /** Original/fixed-parse/PDF provenance only; no parsed document body or JSON storage copy. */
    public record ParsedContent(UUID originalObjectId, String originalSha256, long originalByteSize, String originalMimeType,
                                UUID parseResultId, String parseResultKey, String responseBodySha256, String blocksSha256,
                                UUID pdfObjectId) {
        public ParsedContent {
            Objects.requireNonNull(originalObjectId);Objects.requireNonNull(parseResultId);
            Objects.requireNonNull(pdfObjectId);
            if(!CanonicalHashing.isSha256Hex(originalSha256) || !CanonicalHashing.isSha256Hex(responseBodySha256)
                || !CanonicalHashing.isSha256Hex(blocksSha256)
                || originalByteSize<=0 || originalMimeType==null || originalMimeType.isBlank()
                || parseResultKey==null || parseResultKey.isBlank())
                throw new IllegalArgumentException("Invalid notice parsed content");
        }
        public Map<String,Object> identity() {
            var result=new TreeMap<String,Object>();
            result.put("originalObjectId",originalObjectId);result.put("originalSha256",originalSha256);
            result.put("originalByteSize",originalByteSize);result.put("originalMimeType",originalMimeType);
            result.put("parseResultId",parseResultId);result.put("parseResultKey",parseResultKey);
            result.put("responseBodySha256",responseBodySha256);result.put("blocksSha256",blocksSha256);
            result.put("pdfObjectId",pdfObjectId);
            return Collections.unmodifiableMap(result);
        }
        @Override public String toString() { return "ParsedContent[parseResultId="+parseResultId+", contents=REDACTED]"; }
    }
    public AssessmentDocument {
        Objects.requireNonNull(documentId); Objects.requireNonNull(noticeVersionId);
        Objects.requireNonNull(signedUrl); Objects.requireNonNull(expiresAt);
        if (role == null || role.isBlank() || !CanonicalHashing.isSha256Hex(sha256) || byteSize <= 0
            || mimeType == null || mimeType.isBlank() || !"https".equals(signedUrl.getScheme())
            || signedUrl.getHost() == null || signedUrl.getUserInfo() != null || signedUrl.getFragment() != null)
            throw new IllegalArgumentException("Invalid assessment document");
    }
    /**
     * 같은 공고 버전 안에서 바이트(sha256·byteSize)가 같은 첨부는 한 문서의 파싱 결과로 갈음한다
     * (표준 공고서 56건 중 55건이 규격서와 동일 바이트). BE3도 같은 바이트를 두 번 전송하지 않고 하나만 보내되, 합쳐진 역할은
     * 정렬해 '+'로 잇고 대표 문서는 documentId가 가장 작은 것으로 고정한다. 제외된 문서 ID는 호출자가 기록한다.
     * byteSize가 다르면(해시 충돌 의심) 합치지 않는다.
     */
    public static Deduplicated distinctBySha256(List<AssessmentDocument> documents) {
        Map<String,List<AssessmentDocument>> groups=new TreeMap<>();
        // Derived PDFs can look identical while coming from different source/parse identities. Never drop that provenance.
        for(AssessmentDocument d:Objects.requireNonNull(documents)) groups.computeIfAbsent(d.sha256()+":"+d.byteSize()
            +(d.parsedContent()==null?"":":"+d.documentId()),k->new ArrayList<>()).add(d);
        List<AssessmentDocument> kept=new ArrayList<>(); Map<UUID,List<UUID>> omitted=new TreeMap<>();
        for(List<AssessmentDocument> group:groups.values()) {
            group.sort(Comparator.comparing(AssessmentDocument::documentId));
            AssessmentDocument head=group.getFirst();
            if(group.size()==1) { kept.add(head); continue; }
            String roles=String.join("+",new TreeSet<>(group.stream().map(AssessmentDocument::role).toList()));
            kept.add(new AssessmentDocument(head.documentId(),head.noticeVersionId(),roles,head.sha256(),head.byteSize(),head.mimeType(),head.signedUrl(),head.expiresAt(),head.parsedContent()));
            omitted.put(head.documentId(),group.subList(1,group.size()).stream().map(AssessmentDocument::documentId).toList());
        }
        kept.sort(Comparator.comparing(AssessmentDocument::documentId));
        return new Deduplicated(List.copyOf(kept),Collections.unmodifiableMap(omitted));
    }
    /** @param omittedByKept 대표 문서 ID → 같은 바이트라 제외한 문서 ID 목록(비어 있으면 중복 없음) */
    public record Deduplicated(List<AssessmentDocument> documents,Map<UUID,List<UUID>> omittedByKept) {}
    public Map<String,Object> identity() {
        var identity=new TreeMap<String,Object>(Map.of("documentId",documentId,"noticeVersionId",noticeVersionId,"role",role,
            "sha256",sha256,"byteSize",byteSize,"mimeType",mimeType));
        if(parsedContent!=null) identity.put("parsedContent",parsedContent.identity());
        return Collections.unmodifiableMap(identity);
    }
    @Override public String toString() { return "AssessmentDocument[documentId="+documentId+", sha256="+sha256+", signedUrl=REDACTED]"; }
}
