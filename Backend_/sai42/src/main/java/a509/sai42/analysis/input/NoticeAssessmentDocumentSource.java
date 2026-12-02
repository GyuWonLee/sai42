package a509.sai42.analysis.input;

import java.util.*;
import a509.sai42.analysis.llm.api.AssessmentDocument;

/** BE2 owns the complete fixed document list and its storage authorization; BE3 never queries BE2 tables directly. */
public interface NoticeAssessmentDocumentSource {
    /**
     * 고정 입력과 같은 채택 묶음(묶음 ID·포인터 세대)의 S1 필수 문서(BE2 11-11 제안). 고정 입력을 만든 뒤 채택이 바뀌어도
     * 다른 묶음의 문서가 오지 않는다.
     */
    List<AssessmentDocument> findFixedDocuments(UUID noticeVersionId, UUID bundleId, long pointerSeq);
}
