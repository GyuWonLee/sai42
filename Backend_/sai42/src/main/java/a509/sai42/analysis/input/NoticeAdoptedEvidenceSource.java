package a509.sai42.analysis.input;

import java.util.*;
import a509.sai42.analysis.llm.api.CanonicalHashing;

/** Current adopted 013→009 source text. Historical bundles are never an execution source. */
public interface NoticeAdoptedEvidenceSource {
    Snapshot current(UUID noticeVersionId,UUID bundleId,long pointerSeq);
    record Span(UUID spanId,UUID documentId,Integer page,String spanKey,String quote) {
        public Span {
            Objects.requireNonNull(spanId);Objects.requireNonNull(documentId);
            if(page!=null&&page<1||spanKey==null||spanKey.isBlank()||quote==null||quote.isBlank())throw new IllegalArgumentException("Invalid adopted source span");
        }
        @Override public String toString(){return "Span[id="+spanId+", source=REDACTED]";}
    }
    record Snapshot(UUID noticeVersionId,UUID bundleId,long pointerSeq,Map<UUID,List<Span>> byEntity) {
        public Snapshot {
            Objects.requireNonNull(noticeVersionId);Objects.requireNonNull(bundleId);
            if(pointerSeq<=0)throw new IllegalArgumentException("pointerSeq");
            var copy=new TreeMap<UUID,List<Span>>();
            byEntity.forEach((id,spans)->copy.put(id,spans.stream().sorted(Comparator.comparing(Span::spanId)).toList()));
            byEntity=Collections.unmodifiableMap(copy);
        }
        public String checksum(){return CanonicalHashing.sha256(this);}
        @Override public String toString(){return "Snapshot[bundleId="+bundleId+", pointerSeq="+pointerSeq+", sources=REDACTED]";}
    }
}
