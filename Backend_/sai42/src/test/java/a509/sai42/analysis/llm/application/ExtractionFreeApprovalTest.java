package a509.sai42.analysis.llm.application;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource;
import a509.sai42.analysis.input.NoticeFixedInputSource;
import a509.sai42.analysis.input.NoticeFixedInputSource.Area;
import a509.sai42.analysis.input.NoticeFixedInputSource.AreaStatus;
import a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput;
import a509.sai42.common.domain.DataBasis;

/**
 * 추출 없는 승인(기준 0건): 평가 영역이 EMPTY_CONFIRMED(증명 있음)이고 012가 0건일 때만 서버 판정 조립으로 간다.
 * 미준비·채택 묶음 불일치·고정 입력 없음은 empty라 호출자가 지금처럼 추출 경로(그 경로의 보류 사유)로 간다.
 */
class ExtractionFreeApprovalTest {
    final NoticeExtractionCandidateMappingSource mappings=mock(NoticeExtractionCandidateMappingSource.class);
    final NoticeFixedInputSource fixedInputs=mock(NoticeFixedInputSource.class);
    final MappedNoticeExtractionApproval.ApprovedAssembler assembler=mock(MappedNoticeExtractionApproval.ApprovedAssembler.class);
    final MappedNoticeExtractionApproval approval=new MappedNoticeExtractionApproval(mappings,fixedInputs,assembler);
    final UUID notice=UUID.randomUUID(),bundle=UUID.randomUUID(),proof=UUID.randomUUID();
    final NoticeExtractionApproval.FixedScope scope=new NoticeExtractionApproval.FixedScope(UUID.randomUUID(),UUID.randomUUID(),DataBasis.COMPANY_SHARED,
        UUID.randomUUID(),notice,bundle,1);
    final NoticeExtractionApproval.Approved approved=new NoticeExtractionApproval.Approved("a".repeat(64),a509.sai42.analysis.llm.AssessmentFixtures.seed(),
        java.util.Map.of(),java.util.Map.of(),a509.sai42.analysis.llm.AssessmentFixtures.judgments(),a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED,null);

    FixedInput fixed(Area criteria,UUID bundleId,long pointerSeq) {
        return new FixedInput(notice,1,bundleId,pointerSeq,"content",new Area(AreaStatus.EMPTY_CONFIRMED,proof),List.of(),criteria,List.of(),List.of(),
            new Area(AreaStatus.EMPTY_CONFIRMED,proof),List.of(),List.of());
    }

    @Test void provenEmptyCriteriaAreaIsApprovedFromServerJudgmentsOnly() {
        when(fixedInputs.fixedInput(notice)).thenReturn(Optional.of(fixed(new Area(AreaStatus.EMPTY_CONFIRMED,proof),bundle,1)));
        when(assembler.assembleWithoutExtraction(eq(scope),any())).thenReturn(approved);
        assertSame(approved,approval.findApprovedWithoutExtraction(scope).orElseThrow());
        verifyNoInteractions(mappings);
    }

    @Test void notReadyCriteriaChangedAdoptionOrMissingFixedInputIsNotThisPath() {
        when(fixedInputs.fixedInput(notice)).thenReturn(Optional.of(fixed(new Area(AreaStatus.NOT_READY,null),bundle,1)));
        assertTrue(approval.findApprovedWithoutExtraction(scope).isEmpty());
        when(fixedInputs.fixedInput(notice)).thenReturn(Optional.of(fixed(new Area(AreaStatus.EMPTY_CONFIRMED,proof),UUID.randomUUID(),1)));
        assertTrue(approval.findApprovedWithoutExtraction(scope).isEmpty());
        when(fixedInputs.fixedInput(notice)).thenReturn(Optional.of(fixed(new Area(AreaStatus.EMPTY_CONFIRMED,proof),bundle,2)));
        assertTrue(approval.findApprovedWithoutExtraction(scope).isEmpty());
        when(fixedInputs.fixedInput(notice)).thenReturn(Optional.empty());
        assertTrue(approval.findApprovedWithoutExtraction(scope).isEmpty());
        verify(assembler,never()).assembleWithoutExtraction(any(),any());
    }
}
