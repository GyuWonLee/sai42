package a509.sai42.reanalysis.service;

import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.company.api.CompanyProfileQueryService;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.outbox.OutboxNotReadyException;
import a509.sai42.reanalysis.api.ReanalysisNoticeSource;
import a509.sai42.reanalysis.api.ReanalysisNotReadyException;
import a509.sai42.reanalysis.api.ReanalysisInterestSource;
import a509.sai42.reanalysis.api.ReanalysisRequestCommand;
import a509.sai42.reanalysis.api.ReanalysisNoticeSource.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import a509.sai42.reanalysis.model.ReanalysisAcceptanceInput.Target;

@Component
public class ReanalysisTargetResolver {
    private final MembershipQueryService memberships; private final CompanyProfileQueryService profiles;
    private final ObjectProvider<ReanalysisNoticeSource> notices;
    private final ObjectProvider<ReanalysisInterestSource> interests;
    private static final Logger log=LoggerFactory.getLogger(ReanalysisTargetResolver.class);
    public ReanalysisTargetResolver(MembershipQueryService memberships,CompanyProfileQueryService profiles,
        ObjectProvider<ReanalysisNoticeSource> notices,ObjectProvider<ReanalysisInterestSource> interests) {
        this.memberships=memberships;this.profiles=profiles;this.notices=notices;this.interests=interests;
    }
    public ReanalysisNoticeSource source() {
        var source=notices.getIfAvailable();
        if(source==null) throw new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR);
        return source;
    }
    public List<Target> resolve(ReanalysisRequestCommand command) {
        UUID queryAttemptId=IdGenerator.newId();
        UUID company=command.companyId(); DataBasis basis=command.dataBasis();
        List<UUID> affected=command.affectedNoticeIds();
        boolean noticeChange=command.producer()==ReanalysisRequestCommand.Producer.BE2;
        if(noticeChange) {
            // A안(2026-11-05): 원인 버전은 단위 002 집합으로 풀린다. 명시 affectedNoticeIds는 그 집합의 부분집합이어야 한다.
            List<UUID> causes=source().changedNotices(command.changedResource(),command.sourceVersions());
            // 11-09: 원인 공고로 대체하지 않는다(부모 공고는 분석 대상이 아니다). 단일 changedNotice만 구현한 어댑터는 포트 기본 구현이
            // 감싸므로 빈 목록은 "원인 버전에 확정 신청 단위가 아직 없음"(백필 전·기초금액 불일치)이다 → 미준비로 대기(시도 횟수 없음).
            // BE2 어댑터는 같은 경우 공용 미준비 예외를 직접 던진다(ApplicationUnitsNotReadyException).
            if(causes==null || causes.isEmpty())
                throw new ReanalysisNotReadyException(ReanalysisNotReadyException.Reason.NOTICE_NOT_FINALIZED,
                    "cause notice version has no finalized application units");
            if(causes.stream().anyMatch(Objects::isNull)
                || new HashSet<>(causes).size()!=causes.size()) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
            if(affected!=null && !affected.isEmpty()) {
                affected=expandOriginNotice(command,affected,causes);
                if(!new HashSet<>(causes).containsAll(affected)) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
                affected=List.copyOf(new LinkedHashSet<>(affected));
            } else affected=List.copyOf(causes);
        }
        boolean explicit=affected!=null && !affected.isEmpty();
        final Set<UUID> causeIds=noticeChange?Set.copyOf(affected):Set.of();
        List<UUID> companies=company==null?memberships.findAnalysisTargetCompanyIds(basis):List.of(company);
        List<Target> result=new ArrayList<>();
        for(UUID id:new TreeSet<>(companies)) {
            if(basis==DataBasis.PUBLIC_ONLY && !memberships.hasActiveAdminCandidate(id)) continue;
            TargetQuery query;
            if(explicit) query=new TargetQuery(QueryScope.EXPLICIT_NOTICES,List.copyOf(new LinkedHashSet<>(affected)),Map.of());
            else {
                var provider=interests.getIfAvailable();
                if(provider==null) throw new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR);
                var criteria=provider.criteria(id,basis);
                if(criteria==null) throw new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR);
                if(criteria.isEmpty()) {
                    log.info("reanalysis_selection dispatchRequestId={} queryAttemptId={} trigger={} companyId={} dataBasis={} scope=INTEREST_SCOPE selected=0 excluded=0",
                        command.dispatchRequestId(),queryAttemptId,command.trigger(),id,basis);
                    continue;
                }
                query=new TargetQuery(QueryScope.INTEREST_SCOPE,List.of(),criteria);
            }
            Long version=command.trigger()==ReanalysisRequestCommand.Trigger.COMPANY_EVIDENCE_CONFIRMED
                ? command.sourceVersions().companyProfileVersion() : profileVersion(id,basis);
            Set<UUID> seen=new HashSet<>();
            var selection=source().targets(id,basis,query);
            if(selection==null) throw new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR);
            for(var notice:selection.selected()) {
                if(!seen.add(notice.noticeId())) throw new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR);
                if(explicit && !query.noticeIds().contains(notice.noticeId()) || !"ACTIVE".equals(notice.recordStatus())
                    || notice.revisionId()==null) throw new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR);
                result.add(new Target(IdGenerator.newId(),id,notice.noticeId(),notice.versionNo(),version));
            }
            for(var excluded:selection.excluded()) {
                if(!seen.add(excluded.noticeId()) || explicit && !query.noticeIds().contains(excluded.noticeId()))
                    throw new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR);
            }
            if(explicit && !seen.containsAll(query.noticeIds())) throw new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR);
            // Counts and provider reason codes only; never log the original payload or interest/document contents.
            log.info("reanalysis_selection dispatchRequestId={} queryAttemptId={} trigger={} companyId={} dataBasis={} scope={} selected={} excluded={}",
                command.dispatchRequestId(),queryAttemptId,command.trigger(),id,basis,query.scope(),selection.selected().size(),selection.excluded().size());
            // 합의된 정상 제외 코드(DB-08, 2026-11-05)와 어댑터 확장 코드를 구분해 남긴다. 원인 공고 자체가 제외되면 따로 표시한다.
            selection.excluded().forEach(excluded->log.info(
                "reanalysis_exclusion dispatchRequestId={} queryAttemptId={} companyId={} noticeId={} reason={} agreed={} cause={}",
                command.dispatchRequestId(),queryAttemptId,id,excluded.noticeId(),excluded.reason(),excluded.agreed(),
                causeIds.contains(excluded.noticeId())));
        }
        return List.copyOf(result);
    }
    /**
     * 신청 단위 A안 이전 부모 기준 139 호환(11-09, 운영 46행 중 단위 백필 대상 44행). 기존 payload의 {@code affectedNoticeIds}에는
     * 원인 공고(부모 002)가 들어 있고, 백필 뒤 원인은 그 공고 버전에 달린 신청 단위로 풀린다. 이때 원인 공고 자신만 원인 단위들로
     * 펼친다. payload·{@code dispatchRequestId}·본문 검증은 원문 그대로이며 대상 계산에서만 바꾼다. 원인 공고도 원인 단위도 아닌 ID는
     * 그대로 남겨 호출부가 {@code INVALID_REQUEST}로 거절한다. 원인이 단위로 풀리지 않은 경우(백필 전)는 이 메서드 전에 미준비로 대기한다.
     */
    private List<UUID> expandOriginNotice(ReanalysisRequestCommand command,List<UUID> affected,List<UUID> causes) {
        if(new HashSet<>(causes).containsAll(affected)) return affected;
        UUID origin=source().changedNotice(command.changedResource(),command.sourceVersions());
        if(origin==null || causes.contains(origin) || !affected.contains(origin)) return affected;
        List<UUID> expanded=new ArrayList<>();
        for(UUID id:affected) {
            if(id.equals(origin)) expanded.addAll(causes); else expanded.add(id);
        }
        log.info("reanalysis_origin_expanded dispatchRequestId={} origin={} units={}",
            command.dispatchRequestId(),origin,causes.size());
        return expanded;
    }
    public Target onDemand(UUID company,UUID notice) {
        var n=source().notice(notice);
        if(n==null) throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);
        if(!notice.equals(n.noticeId())) throw new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR);
        if("CANCELLED".equals(n.recordStatus())) throw new BusinessException(CommonErrorCode.STATE_CONFLICT);
        if(n.revisionId()==null) throw new BusinessException(CommonErrorCode.STATE_CONFLICT);
        requireInServiceScope(company,notice);
        return new Target(IdGenerator.newId(),company,notice,n.versionNo(),profileVersion(company,DataBasis.COMPANY_SHARED));
    }
    /**
     * 11-14: 온디맨드도 자동 경로와 같은 서비스 범위 기준(NTC-002)을 쓴다. BE2 명시 공고 조회가 범위 밖을 정상 제외
     * ({@code OUT_OF_SERVICE_SCOPE})로 돌려주면 작업을 만들지 않고 409로 거절한다. 분류 전·코드표 불일치(공용 미준비
     * CLASSIFICATION_NOT_READY)도 409로 거절해 분류 뒤 다시 요청하게 한다. 관심 분야 밖은 막지 않는다(8.4 관심밖 온디맨드 허용).
     * 그 밖의 제외 사유는 기존 단건 검사 결과를 그대로 따른다.
     */
    private void requireInServiceScope(UUID company,UUID notice) {
        Selection selection;
        try {
            selection=source().targets(company,DataBasis.COMPANY_SHARED,
                new TargetQuery(QueryScope.EXPLICIT_NOTICES,List.of(notice),Map.of()));
        } catch(RuntimeException error) {
            if(classificationNotReady(error)) throw new BusinessException(CommonErrorCode.STATE_CONFLICT,
                "공고 분야 분류가 아직 끝나지 않았습니다. 잠시 뒤 다시 요청해 주세요.",List.of(),
                Map.of("notReadyReason",OutboxNotReadyException.Reason.CLASSIFICATION_NOT_READY.name()));
            throw error;
        }
        if(selection==null) throw new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR);
        if(selection.excluded().stream().anyMatch(e->notice.equals(e.noticeId())
            && ExclusionReason.OUT_OF_SERVICE_SCOPE.equals(e.reason())))
            throw new BusinessException(CommonErrorCode.STATE_CONFLICT,"서비스 범위(AI·SW 용역) 밖 공고는 분석할 수 없습니다.",
                List.of(),Map.of("reason",ExclusionReason.OUT_OF_SERVICE_SCOPE));
    }
    private static boolean classificationNotReady(Throwable error) {
        for(Throwable cause=error;cause!=null;cause=cause.getCause())
            if(cause instanceof OutboxNotReadyException notReady
                && notReady.reason()==OutboxNotReadyException.Reason.CLASSIFICATION_NOT_READY) return true;
        return false;
    }
    private Long profileVersion(UUID company,DataBasis basis) {
        var version=profiles.findLatestProfileVersion(company,basis);
        return version.isPresent()?version.getAsLong():null;
    }
}
