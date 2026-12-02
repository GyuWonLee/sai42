package a509.sai42.analysis.llm.application;

import java.time.Instant;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource.*;
import a509.sai42.analysis.input.NoticeFixedInputSource;
import a509.sai42.analysis.llm.api.DocumentExtractionResponse;
import a509.sai42.analysis.llm.api.AssessmentDocument;
import a509.sai42.analysis.llm.api.DocumentExtractionResponse.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MappedNoticeCitationTest {
    @Test void deliveredReadyBundleHoldsBeforeAssemblerWhenMappingOrWeightsAreIncomplete() throws Exception {
        NoticeFixedInputSource.FixedInput fixed;
        var mapper = new tools.jackson.databind.json.JsonMapper();
        try (var fixture = getClass().getResourceAsStream("/contracts/be2-fixed-input/1_ready.json")) {
            assertNotNull(fixture);
            fixed = mapper.treeToValue(mapper.readTree(fixture).get("be3Port"), NoticeFixedInputSource.FixedInput.class);
        }
        var document = document(UUID.randomUUID(), fixed.noticeVersionId(), "STANDARD_NOTICE");
        var input = new a509.sai42.analysis.llm.api.DocumentExtractionInput(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
            a509.sai42.common.domain.DataBasis.COMPANY_SHARED, UUID.randomUUID(), fixed.noticeVersionId(), List.of(document));
        var response = new DocumentExtractionResponse(input.requestId(),input.documentManifestHash(),List.of(),List.of(
            new Candidate("a",null,Kind.TASK,"플랫폼 구축","detail",null,null,null,List.of()),
            new Candidate("c",null,Kind.TASK,"데이터 이관","detail",null,null,null,List.of())),List.of());
        var mappings = mock(a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource.class);
        var source = mock(NoticeFixedInputSource.class);
        var assembler = mock(MappedNoticeExtractionApproval.ApprovedAssembler.class);
        var approval = new MappedNoticeExtractionApproval(mappings,source,assembler);
        var ids = Map.of("a",fixed.tasks().get(0).taskId(),"c",fixed.tasks().get(1).taskId());
        var mapping = new CandidateMapping(ids,fixed.bundleId(),fixed.pointerSeq(),Instant.EPOCH,ApprovalSource.REVIEWED);
        when(source.fixedInput(input.noticeVersionId())).thenReturn(java.util.Optional.of(fixed));
        when(mappings.findMapping(input.noticeVersionId(),response)).thenReturn(java.util.Optional.empty())
            .thenReturn(java.util.Optional.of(new CandidateMapping(ids,fixed.bundleId(),fixed.pointerSeq()+1,Instant.EPOCH,ApprovalSource.REVIEWED)))
            .thenReturn(java.util.Optional.of(new CandidateMapping(Map.of("a",ids.get("a")),fixed.bundleId(),fixed.pointerSeq(),Instant.EPOCH,ApprovalSource.REVIEWED)))
            .thenReturn(java.util.Optional.of(mapping));

        assertTrue(approval.findApproved(input,response).isEmpty());
        assertTrue(approval.findApproved(input,response).isEmpty());
        // 추출 후보 "c"가 대응되지 않은 부분 대응은 실패가 아니라 승인 대기다
        assertTrue(approval.findApproved(input,response).isEmpty());
        var missingWeight = new NoticeFixedInputSource.FixedInput(fixed.noticeVersionId(),fixed.revisionNo(),
            fixed.bundleId(),fixed.pointerSeq(),fixed.contentHash(),fixed.eligibilityArea(),fixed.eligibilityRules(),
            fixed.criteriaArea(),fixed.criteria(),fixed.stages(),fixed.tasksArea(),fixed.tasks(),List.of(fixed.weights().getFirst()));
        when(source.fixedInput(input.noticeVersionId())).thenReturn(java.util.Optional.of(missingWeight));
        assertTrue(assertThrows(a509.sai42.analysis.llm.api.AssessmentFailure.class,()->approval.findApproved(input,response))
            .getMessage().startsWith("WEIGHTS_NOT_READY"));
        verifyNoInteractions(assembler);
    }
    /** BE2 11-08 합의 뒤: 증명된 빈 과업은 승인 단계에서 보류하지 않는다(과업 적합도는 9.6 없이 UNDETERMINED). */
    @Test void provenEmptyTaskAreaIsNoLongerHeldAtApproval() throws Exception {
        NoticeFixedInputSource.FixedInput fixed;
        var mapper = new tools.jackson.databind.json.JsonMapper();
        try (var fixture = getClass().getResourceAsStream("/contracts/be2-fixed-input/3_empty_confirmed.json")) {
            assertNotNull(fixture);
            fixed = mapper.treeToValue(mapper.readTree(fixture).get("be3Port"), NoticeFixedInputSource.FixedInput.class);
        }
        assertEquals(NoticeFixedInputSource.AreaStatus.EMPTY_CONFIRMED, fixed.tasksArea().status());
        assertTrue(fixed.ready());
        var document = document(UUID.randomUUID(), fixed.noticeVersionId(), "STANDARD_NOTICE");
        var input = new a509.sai42.analysis.llm.api.DocumentExtractionInput(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
            a509.sai42.common.domain.DataBasis.COMPANY_SHARED, UUID.randomUUID(), fixed.noticeVersionId(), List.of(document));
        var response = new DocumentExtractionResponse(input.requestId(),input.documentManifestHash(),List.of(),List.of(),List.of());
        var mappings = mock(a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource.class);
        var source = mock(NoticeFixedInputSource.class);
        var assembler = mock(MappedNoticeExtractionApproval.ApprovedAssembler.class);
        when(source.fixedInput(input.noticeVersionId())).thenReturn(java.util.Optional.of(fixed));
        // 과업 외 후보 하나로 승인된 대응. 예전에는 대응 검증 전에 TASKS_EMPTY_POLICY_PENDING으로 보류했다
        var mapping = new CandidateMapping(Map.of("eligibility-1",UUID.randomUUID()),fixed.bundleId(),fixed.pointerSeq(),
            Instant.EPOCH,ApprovalSource.REVIEWED);
        when(mappings.findMapping(input.noticeVersionId(),response)).thenReturn(java.util.Optional.of(mapping));

        try {
            new MappedNoticeExtractionApproval(mappings,source,assembler).findApproved(input,response);
        } catch (a509.sai42.analysis.llm.api.AssessmentFailure failure) {
            // 대응 검증 등 다른 이유의 실패는 있을 수 있지만 빈 과업 보류(PLAN_NOT_READY)는 더 없다
            assertFalse(failure.kind()==a509.sai42.analysis.llm.api.AssessmentFailure.Kind.PLAN_NOT_READY
                && failure.getMessage().startsWith("TASKS_EMPTY_POLICY_PENDING"), failure.getMessage());
        }
    }
    @Test void be2SampleShapeUsesOnlyTheRepresentative006AndAllowsPageLess009() {
        UUID version = UUID.randomUUID();
        UUID representative = new UUID(Long.MIN_VALUE, 1);
        UUID duplicate = new UUID(0, 2);
        var docs = AssessmentDocument.distinctBySha256(List.of(
            document(duplicate, version, "SPECIFICATION_ATTACHMENT"),
            document(representative, version, "STANDARD_NOTICE")));
        assertEquals(representative, docs.documents().getFirst().documentId());
        assertEquals(Map.of(representative, List.of(duplicate)), docs.omittedByKept());

        var mapping = new CandidateMapping(Map.of("task-cand-1", UUID.randomUUID(), "task-cand-2", UUID.randomUUID()),
            UUID.randomUUID(), 1, Instant.EPOCH, ApprovalSource.REVIEWED, Map.of(
                "task-cand-1", List.of(new CitationSpan(representative, 3, "p3:b12", UUID.randomUUID(), 0),
                    new CitationSpan(representative, 4, "p4:b01", UUID.randomUUID(), 1)),
                "task-cand-2", List.of(new CitationSpan(representative, null, "body:b07", UUID.randomUUID(), 0))));
        assertTrue(MappedNoticeExtractionApproval.citationsReady(mapping, extractionWithCitations(representative)));
        assertFalse(MappedNoticeExtractionApproval.citationsReady(mapping, extractionWithCitations(duplicate)));
    }

    private static AssessmentDocument document(UUID id, UUID version, String role) {
        return new AssessmentDocument(id, version, role, "a".repeat(64), 100, "application/pdf",
            URI.create("https://fixture.test/notice.pdf"), Instant.EPOCH.plusSeconds(300));
    }

    private static DocumentExtractionResponse extractionWithCitations(UUID document) {
        return new DocumentExtractionResponse(UUID.randomUUID(), "a".repeat(64), List.of(), List.of(
            new Candidate("task-cand-1", null, Kind.TASK, "First task", "Detail", null, null, null,
                List.of(new Citation(document, 3, "p3:b12", "first"), new Citation(document, 4, "p4:b01", "second"))),
            new Candidate("task-cand-2", null, Kind.TASK, "Second task", "Detail", null, null, null,
                List.of(new Citation(document, 1, "body:b07", "page-less source")))), List.of());
    }
    @Test void requiresMatchingSpanAndAllowsSourcesWithoutPage() {
        var citation = new Citation(UUID.randomUUID(), 2, "table-1", "quoted");
        var candidate = new Candidate("task", null, Kind.TASK, "Task", "detail", null, null, null, List.of(citation));
        var response = new DocumentExtractionResponse(UUID.randomUUID(), "a".repeat(64), List.of(), List.of(candidate), List.of());
        assertFalse(MappedNoticeExtractionApproval.citationsReady(mapping(List.of()), response));
        assertFalse(MappedNoticeExtractionApproval.citationsReady(mapping(List.of(span(citation.documentId(),3, "table-1"))), response));
        assertFalse(MappedNoticeExtractionApproval.citationsReady(mapping(List.of(span(citation.documentId(),2, "table-2"))), response));
        assertTrue(MappedNoticeExtractionApproval.citationsReady(mapping(List.of(span(citation.documentId(),null, "table-1"))), response));
    }

    @Test void samePageAndLocationInDifferentDocumentsRequireDistinctMappings() {
        UUID announcement = UUID.randomUUID(), specification = UUID.randomUUID();
        var citations = List.of(new Citation(announcement, 2, "table-1", "notice"),
            new Citation(specification, 2, "table-1", "spec"));
        var candidate = new Candidate("task", null, Kind.TASK, "Task", "detail", null, null, null, citations);
        var response = new DocumentExtractionResponse(UUID.randomUUID(), "a".repeat(64), List.of(), List.of(candidate), List.of());
        var first = span(announcement, 2, "table-1");
        var second = span(specification, 2, "table-1");
        assertFalse(MappedNoticeExtractionApproval.citationsReady(mapping(List.of(first)), response));
        assertTrue(MappedNoticeExtractionApproval.citationsReady(mapping(List.of(first, second)), response));
    }

    @Test void incompleteAdoptedTasksHoldAndForeignWeightsAreRejected() {
        var task = UUID.randomUUID();
        var other = UUID.randomUUID();
        var mapping = new CandidateMapping(Map.of("task", task), UUID.randomUUID(), 1, Instant.EPOCH,
            ApprovalSource.REVIEWED);
        var candidate = new Candidate("task", null, Kind.TASK, "Task", "detail", null, null, null, List.of());
        var response = new DocumentExtractionResponse(UUID.randomUUID(), "a".repeat(64), List.of(), List.of(candidate), List.of());
        assertEquals(a509.sai42.analysis.llm.api.AssessmentFailure.Kind.PLAN_NOT_READY,
            assertThrows(a509.sai42.analysis.llm.api.AssessmentFailure.class, () ->
                MappedNoticeExtractionApproval.validateMapping(mapping, fixed(task, other, List.of()), response)).kind());
        assertEquals(a509.sai42.analysis.llm.api.AssessmentFailure.Kind.VALIDATION,
            assertThrows(a509.sai42.analysis.llm.api.AssessmentFailure.class, () ->
                MappedNoticeExtractionApproval.validateMapping(mapping, fixed(task, other,
                    List.of(new NoticeFixedInputSource.TaskWeight(UUID.randomUUID(), null, null, null))), response)).kind());
    }

    private static NoticeFixedInputSource.FixedInput fixed(UUID task, UUID other, List<NoticeFixedInputSource.TaskWeight> weights) {
        var empty = new NoticeFixedInputSource.Area(NoticeFixedInputSource.AreaStatus.EMPTY_CONFIRMED, UUID.randomUUID());
        var ready = new NoticeFixedInputSource.Area(NoticeFixedInputSource.AreaStatus.READY_DATA, null);
        return new NoticeFixedInputSource.FixedInput(UUID.randomUUID(), 1, UUID.randomUUID(), 1, "hash",
            empty, List.of(), empty, List.of(), List.of(), ready,
            List.of(new NoticeFixedInputSource.CoreTask(task, "Task", null, null, null),
                new NoticeFixedInputSource.CoreTask(other, "Other", null, null, null)), weights);
    }

    @Test void completeTaskMappingStillHoldsWhenAnAdoptedWeightIsMissing() {
        var task = UUID.randomUUID();
        var other = UUID.randomUUID();
        var mapping = new CandidateMapping(Map.of("task", task, "other", other), UUID.randomUUID(), 1,
            Instant.EPOCH, ApprovalSource.REVIEWED);
        var response = new DocumentExtractionResponse(UUID.randomUUID(), "a".repeat(64), List.of(),
            List.of(new Candidate("task", null, Kind.TASK, "Task", "detail", null, null, null, List.of()),
                new Candidate("other", null, Kind.TASK, "Other", "detail", null, null, null, List.of())), List.of());
        var zero = new NoticeFixedInputSource.TaskWeight(task, java.math.BigDecimal.ZERO, null, null);
        var failure = assertThrows(a509.sai42.analysis.llm.api.AssessmentFailure.class, () ->
            MappedNoticeExtractionApproval.validateMapping(mapping, fixed(task, other, List.of(zero)), response));
        assertEquals(a509.sai42.analysis.llm.api.AssessmentFailure.Kind.PLAN_NOT_READY, failure.kind());
        assertTrue(failure.getMessage().startsWith("WEIGHTS_NOT_READY"));
        assertDoesNotThrow(() -> MappedNoticeExtractionApproval.validateMapping(mapping,
            fixed(task, other, List.of(zero, new NoticeFixedInputSource.TaskWeight(other, java.math.BigDecimal.ONE, null, null))), response));
    }

    @Test void unmappedCandidatesAreListedInExtractionOrder() {
        var response = extractionWithCitations(UUID.randomUUID());
        var partial = new CandidateMapping(Map.of("task-cand-2", UUID.randomUUID()), UUID.randomUUID(), 1, Instant.EPOCH, ApprovalSource.AUTO_MATCH);
        assertEquals(List.of("task-cand-1"), MappedNoticeExtractionApproval.unmappedCandidates(partial, response));
        var full = new CandidateMapping(Map.of("task-cand-1", UUID.randomUUID(), "task-cand-2", UUID.randomUUID()), UUID.randomUUID(), 1,
            Instant.EPOCH, ApprovalSource.AUTO_MATCH);
        assertTrue(MappedNoticeExtractionApproval.unmappedCandidates(full, response).isEmpty());
    }

    private static CitationSpan span(UUID documentId, Integer page, String location) {
        return new CitationSpan(documentId, page, location, UUID.randomUUID(), 0);
    }

    private static CandidateMapping mapping(List<CitationSpan> spans) {
        return new CandidateMapping(Map.of("task", UUID.randomUUID()), UUID.randomUUID(), 1, Instant.EPOCH,
            ApprovalSource.REVIEWED, Map.of("task", spans));
    }
}
