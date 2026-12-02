package a509.sai42.reanalysis;

import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import a509.sai42.company.api.*;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.exception.*;
import a509.sai42.reanalysis.api.*;
import a509.sai42.reanalysis.api.ReanalysisNoticeSource.*;
import a509.sai42.reanalysis.api.ReanalysisRequestCommand.*;
import a509.sai42.reanalysis.service.ReanalysisTargetResolver;

class ReanalysisTargetResolverTest {
    MembershipQueryService memberships=mock(MembershipQueryService.class);
    CompanyProfileQueryService profiles=mock(CompanyProfileQueryService.class);
    ReanalysisNoticeSource notices=mock(ReanalysisNoticeSource.class);
    ReanalysisInterestSource interests=mock(ReanalysisInterestSource.class);
    @SuppressWarnings("unchecked") ObjectProvider<ReanalysisNoticeSource> ns=mock(ObjectProvider.class);
    @SuppressWarnings("unchecked") ObjectProvider<ReanalysisInterestSource> is=mock(ObjectProvider.class);
    UUID company=UUID.randomUUID(),notice=UUID.randomUUID(),revision=UUID.randomUUID();
    ReanalysisTargetResolver resolver() {
        when(ns.getIfAvailable()).thenReturn(notices); when(is.getIfAvailable()).thenReturn(interests);
        when(profiles.findLatestProfileVersion(company,DataBasis.COMPANY_SHARED)).thenReturn(OptionalLong.of(3));
        return new ReanalysisTargetResolver(memberships,profiles,ns,is);
    }
    ReanalysisRequestCommand command(Producer producer,List<UUID> ids) {
        return new ReanalysisRequestCommand(UUID.randomUUID(),producer,company,DataBasis.COMPANY_SHARED,
            producer==Producer.BE2?Trigger.NOTICE_CORRECTED:Trigger.COMPANY_PROFILE_CHANGED,ChangeType.MODIFIED,
            new ChangedResource(producer==Producer.BE2?"NOTICE":"COMPANY_PROFILE",notice,1L),
            new SourceVersions(3L,revision,1L),ids,Instant.now(),"{}");
    }
    @Test void confirmedDocumentKeepsProfileVersionFromItsEvent() {
        var resolver = resolver();
        when(notices.targets(eq(company), eq(DataBasis.COMPANY_SHARED), any())).thenReturn(
            new Selection(List.of(new TargetNotice(notice, revision, 2, "ACTIVE")), List.of()));
        var event = new ReanalysisRequestCommand(UUID.randomUUID(), Producer.BE1, company,
            DataBasis.COMPANY_SHARED, Trigger.COMPANY_EVIDENCE_CONFIRMED, ChangeType.ADDED,
            new ChangedResource("COMPANY_DOCUMENT", UUID.randomUUID(), 7L),
            new SourceVersions(2L, null, null), List.of(notice), Instant.now(), "{}");

        assertEquals(2L, resolver.resolve(event).getFirst().targetProfileVersion());
        verify(profiles, never()).findLatestProfileVersion(any(), any());
    }

    @Test void explicitTargetsNeverConsultCompanyInterestsAndExclusionsAreNotExecutionItems() {
        var resolver=resolver(); UUID missing=UUID.randomUUID();
        when(notices.targets(eq(company),eq(DataBasis.COMPANY_SHARED),any())).thenAnswer(call->{
            TargetQuery query=call.getArgument(2);
            assertEquals(QueryScope.EXPLICIT_NOTICES,query.scope()); assertTrue(query.interestCriteria().isEmpty());
            return new Selection(List.of(new TargetNotice(notice,revision,2,"ACTIVE")),List.of(new Exclusion(missing,"NOT_FOUND")));
        });
        var targets=resolver.resolve(command(Producer.BE1,List.of(notice,missing)));
        assertEquals(1,targets.size()); assertEquals(notice,targets.getFirst().opportunityId()); verifyNoInteractions(interests);
    }
    @Test void omittedAndEmptyCompanyTargetsUseValidatedInterestsAndConfirmedEmptyDoesNotQueryNotices() {
        var resolver=resolver(); when(interests.criteria(company,DataBasis.COMPANY_SHARED)).thenReturn(Map.of());
        assertTrue(resolver.resolve(command(Producer.BE1,null)).isEmpty());
        assertTrue(resolver.resolve(command(Producer.BE1,List.of())).isEmpty()); verifyNoInteractions(notices);
    }
    @Test void interestQueryCarriesConditionsRatherThanLeavingBe2ToInferThem() {
        var resolver=resolver(); when(interests.criteria(company,DataBasis.COMPANY_SHARED)).thenReturn(Map.of("field","value"));
        when(notices.targets(eq(company),eq(DataBasis.COMPANY_SHARED),any())).thenAnswer(call->{
            TargetQuery q=call.getArgument(2); assertEquals(QueryScope.INTEREST_SCOPE,q.scope());
            assertEquals(Map.of("field","value"),q.interestCriteria()); assertTrue(q.noticeIds().isEmpty());
            return new Selection(List.of(),List.of());
        });
        assertTrue(resolver.resolve(command(Producer.BE1,List.of())).isEmpty());
    }
    /** 11-09: 원인 버전에 확정 신청 단위가 없으면 원인 공고(부모)로 대체하지 않고 미준비로 대기한다. 관심 범위로도 넓히지 않는다. */
    @Test void unidentifiedNoticeChangeWaitsAsNotReadyAndNeverFallsBackToOriginOrInterestScope() {
        var resolver=resolver(); when(notices.changedNotice(any(),any())).thenReturn(notice); // 단일 원인 메서드는 더 이상 대체 경로가 아니다
        var ex=assertThrows(ReanalysisNotReadyException.class,()->resolver.resolve(command(Producer.BE2,List.of())));
        assertEquals(ReanalysisNotReadyException.Reason.NOTICE_NOT_FINALIZED,ex.reason());
        when(notices.changedNotices(any(),any())).thenReturn(null);
        assertThrows(ReanalysisNotReadyException.class,()->resolver.resolve(command(Producer.BE2,List.of(notice))));
        verifyNoInteractions(interests); verify(notices,never()).targets(any(),any(),any());
    }
    @Test void nullOrDuplicateCauseUnitsAreInvalidRatherThanNotReady() {
        var resolver=resolver(); UUID unit=UUID.randomUUID();
        when(notices.changedNotices(any(),any())).thenReturn(List.of(unit,unit));
        var ex=assertThrows(BusinessException.class,()->resolver.resolve(command(Producer.BE2,null)));
        assertFalse(ex instanceof ReanalysisNotReadyException); assertEquals(CommonErrorCode.INVALID_REQUEST,ex.getErrorCode());
        doReturn(Arrays.asList(unit,null)).when(notices).changedNotices(any(),any());
        assertEquals(CommonErrorCode.INVALID_REQUEST,assertThrows(BusinessException.class,()->resolver.resolve(command(Producer.BE2,null))).getErrorCode());
    }
    @Test void noticeChangeUsesOnlyValidatedCauseNotice() {
        var resolver=resolver(); when(notices.changedNotices(any(),any())).thenReturn(List.of(notice));
        when(notices.targets(eq(company),eq(DataBasis.COMPANY_SHARED),any())).thenReturn(
            new Selection(List.of(new TargetNotice(notice,revision,2,"ACTIVE")),List.of()));
        assertEquals(1,resolver.resolve(command(Producer.BE2,null)).size());
        assertThrows(BusinessException.class,()->resolver.resolve(command(Producer.BE2,List.of(UUID.randomUUID()))));
        verifyNoInteractions(interests);
    }
    /** 11-09 운영 46행 호환: 부모 기준 payload의 원인 공고는 대상 계산에서만 원인 신청 단위들로 펼친다. 그 밖의 ID는 그대로 거절. */
    @Test void parentAffectedNoticeExpandsToItsCauseUnitsOnlyForTargetCalculation() {
        var resolver=resolver(); UUID unitA=UUID.randomUUID(),unitB=UUID.randomUUID();
        when(notices.changedNotices(any(),any())).thenReturn(List.of(unitA,unitB));
        when(notices.changedNotice(any(),any())).thenReturn(notice);
        when(notices.targets(eq(company),eq(DataBasis.COMPANY_SHARED),any())).thenAnswer(call->{
            TargetQuery query=call.getArgument(2);
            assertEquals(QueryScope.EXPLICIT_NOTICES,query.scope());
            return new Selection(query.noticeIds().stream().map(id->new TargetNotice(id,UUID.randomUUID(),1,"ACTIVE")).toList(),List.of());
        });
        var command=command(Producer.BE2,List.of(notice));
        var targets=resolver.resolve(command);
        assertEquals(List.of(unitA,unitB),targets.stream().map(t->t.opportunityId()).toList());
        assertEquals(List.of(notice),command.affectedNoticeIds()); // 원문 명령·payload는 바꾸지 않는다
        // 원인 공고도 원인 단위도 아닌 ID가 섞이면 지금처럼 거절, 원인 단위를 직접 주면 펼치지 않는다
        assertThrows(BusinessException.class,()->resolver.resolve(command(Producer.BE2,List.of(notice,UUID.randomUUID()))));
        assertEquals(List.of(unitA),resolver.resolve(command(Producer.BE2,List.of(unitA))).stream().map(t->t.opportunityId()).toList());
    }
    @Test void lookupFailureIsNotNormalZeroAndIncompleteExplicitResponseIsRejected() {
        var resolver=resolver(); when(notices.targets(any(),any(),any())).thenThrow(new IllegalStateException("unavailable"));
        assertThrows(IllegalStateException.class,()->resolver.resolve(command(Producer.BE1,List.of(notice))));
        doReturn(new Selection(List.of(),List.of())).when(notices).targets(any(),any(),any());
        assertThrows(BusinessException.class,()->resolver.resolve(command(Producer.BE1,List.of(notice))));
    }
    @Test void singleLookupDistinguishesMissingCancelledAndNoFinalizedRevision() {
        var resolver=resolver();
        assertEquals(CommonErrorCode.RESOURCE_NOT_FOUND,assertThrows(BusinessException.class,()->resolver.onDemand(company,notice)).getErrorCode());
        when(notices.notice(notice)).thenReturn(new TargetNotice(notice,null,(Long)null,"ACTIVE"));
        assertEquals(CommonErrorCode.STATE_CONFLICT,assertThrows(BusinessException.class,()->resolver.onDemand(company,notice)).getErrorCode());
        when(notices.notice(notice)).thenReturn(new TargetNotice(notice,null,(Long)null,"CANCELLED"));
        assertEquals(CommonErrorCode.STATE_CONFLICT,assertThrows(BusinessException.class,()->resolver.onDemand(company,notice)).getErrorCode());
    }
    /** 11-14: 온디맨드도 BE2 명시 공고 조회의 서비스 범위 기준을 따른다(범위 밖 작업 생성 금지). */
    @Test void onDemandRejectsOutOfServiceScopeBeforeBuildingATarget() {
        var resolver=resolver();
        when(notices.notice(notice)).thenReturn(new TargetNotice(notice,revision,2,"ACTIVE"));
        when(notices.targets(any(),any(),any())).thenReturn(
            new Selection(List.of(),List.of(new Exclusion(notice,ExclusionReason.OUT_OF_SERVICE_SCOPE))));
        var error=assertThrows(BusinessException.class,()->resolver.onDemand(company,notice));
        assertEquals(CommonErrorCode.STATE_CONFLICT,error.getErrorCode());
        assertEquals(ExclusionReason.OUT_OF_SERVICE_SCOPE,error.getDetails().get("reason"));
        verify(notices).targets(company,DataBasis.COMPANY_SHARED,new TargetQuery(QueryScope.EXPLICIT_NOTICES,List.of(notice),Map.of()));
        verify(profiles,never()).findLatestProfileVersion(any(),any());
    }
    @Test void onDemandRejectsUnclassifiedNoticeAsNotReadyAndPropagatesOtherLookupFailures() {
        var resolver=resolver();
        when(notices.notice(notice)).thenReturn(new TargetNotice(notice,revision,2,"ACTIVE"));
        when(notices.targets(any(),any(),any())).thenThrow(new IllegalStateException("unclassified",
            new a509.sai42.common.outbox.OutboxNotReadyException(
                a509.sai42.common.outbox.OutboxNotReadyException.Reason.CLASSIFICATION_NOT_READY,"notice classification NOT_READY")));
        var error=assertThrows(BusinessException.class,()->resolver.onDemand(company,notice));
        assertEquals(CommonErrorCode.STATE_CONFLICT,error.getErrorCode());
        assertEquals("CLASSIFICATION_NOT_READY",error.getDetails().get("notReadyReason"));
        doThrow(new IllegalStateException("unavailable")).when(notices).targets(any(),any(),any());
        assertThrows(IllegalStateException.class,()->resolver.onDemand(company,notice));
        doReturn(null).when(notices).targets(any(),any(),any());
        assertEquals(CommonErrorCode.INTERNAL_SERVER_ERROR,assertThrows(BusinessException.class,()->resolver.onDemand(company,notice)).getErrorCode());
    }
    @Test void onDemandAcceptsInScopeNoticeAndKeepsOtherExclusionsAsBefore() {
        var resolver=resolver();
        when(notices.notice(notice)).thenReturn(new TargetNotice(notice,revision,2,"ACTIVE"));
        when(notices.targets(any(),any(),any())).thenReturn(
            new Selection(List.of(new TargetNotice(notice,revision,2,"ACTIVE")),List.of()));
        var target=resolver.onDemand(company,notice);
        assertEquals(notice,target.opportunityId()); assertEquals(2L,target.targetNoticeVersionNo()); assertEquals(3L,target.targetProfileVersion());
        // 범위 밖이 아닌 제외 사유(예: 품질 차단)는 이번 가드의 대상이 아니다. 기존처럼 단건 검사 결과로 접수한다
        doReturn(new Selection(List.of(),List.of(new Exclusion(notice,ExclusionReason.QUALITY_BLOCKED)))).when(notices).targets(any(),any(),any());
        assertEquals(notice,resolver.onDemand(company,notice).opportunityId());
    }
    @Test void explicitEmptyIsRepresentableAndNeverMeansInterestScope() {
        var q=new TargetQuery(QueryScope.EXPLICIT_NOTICES,List.of(),Map.of()); assertTrue(q.noticeIds().isEmpty());
        assertThrows(IllegalArgumentException.class,()->new TargetQuery(QueryScope.INTEREST_SCOPE,List.of(),Map.of()));
        assertThrows(IllegalArgumentException.class,()->new TargetQuery(QueryScope.EXPLICIT_NOTICES,List.of(),Map.of("x","y")));
    }

    /**
     * §15 가입 직후 첫 추천(11-10): 프로필 확정 138은 관심 분야가 없으면 대상 0건으로 끝나고, 관심 분야를 넣을 때 나가는 138이
     * 그때의 관심 분야로 대상을 만든다. 두 사건 모두 대상 공고를 명시하지 않으므로 같은 규칙(현재 관심 분야 조회)을 탄다.
     * 관심 분야를 먼저 넣고 프로필이 나중에 확정되는 순서도 같다.
     */
    @Test void signupProfileEventSelectsNothingUntilInterestsArrive() {
        var resolver=resolver();
        var interestEvent=new ReanalysisRequestCommand(UUID.randomUUID(),Producer.BE1,company,DataBasis.COMPANY_SHARED,
            Trigger.INTEREST_INDUSTRIES_CHANGED,ChangeType.MODIFIED,new ChangedResource("COMPANY_INTEREST",company,1L),
            new SourceVersions(3L,revision,1L),null,Instant.now(),"{}");
        // 1) 가입 직후 프로필 확정: 관심 분야 없음 → 대상 0건, 공고 조회도 하지 않음
        when(interests.criteria(company,DataBasis.COMPANY_SHARED)).thenReturn(Map.of());
        assertTrue(resolver.resolve(command(Producer.BE1,null)).isEmpty());
        verifyNoInteractions(notices);
        // 2) 관심 분야 입력: 그때의 관심 분야로 대상 선정
        when(interests.criteria(company,DataBasis.COMPANY_SHARED)).thenReturn(Map.of("techFields",List.of("AI")));
        when(notices.targets(eq(company),eq(DataBasis.COMPANY_SHARED),any())).thenAnswer(call->{
            TargetQuery q=call.getArgument(2); assertEquals(QueryScope.INTEREST_SCOPE,q.scope());
            return new Selection(List.of(new TargetNotice(notice,revision,1L,"ACTIVE")),List.of());
        });
        var targets=resolver.resolve(interestEvent);
        assertEquals(1,targets.size()); assertEquals(notice,targets.getFirst().opportunityId());
        assertEquals(3L,targets.getFirst().targetProfileVersion());
        // 3) 반대 순서: 관심 분야를 먼저 넣고 프로필이 아직 없으면 프로필 버전 없이 대상을 만든다(실행 때 확정 프로필로 고정)
        when(profiles.findLatestProfileVersion(company,DataBasis.COMPANY_SHARED)).thenReturn(OptionalLong.empty());
        var early=resolver.resolve(interestEvent);
        assertEquals(1,early.size()); assertNull(early.getFirst().targetProfileVersion());
    }
}
