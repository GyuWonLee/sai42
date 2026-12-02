package a509.sai42.recommendation.service;
import java.time.Clock;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.analysis.api.AnalysisEvidenceAccess;
import a509.sai42.analysis.repository.AnalysisQueryRepository;
import a509.sai42.analysis.service.AnalysisResponseAssembler;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.exception.*;
import a509.sai42.common.response.CursorPage;
import a509.sai42.recommendation.api.*;
import a509.sai42.recommendation.dto.*;
import a509.sai42.recommendation.dto.response.*;
import a509.sai42.recommendation.pagination.RecommendationCursorCodec;
import a509.sai42.recommendation.repository.RecommendationListQueryRepository;
@Service
public class RecommendationListQueryService {
    private final MembershipQueryService memberships; private final RecommendationListQueryRepository repository;
    private final AnalysisQueryRepository analyses; private final AnalysisResponseAssembler assembler; private final JsonMapper json;
    private final RecommendationCursorCodec cursors; private final ObjectProvider<RecommendationInterestSource> interests;
    private final ObjectProvider<NoticeCardSource> notices; private final ObjectProvider<AnalysisEvidenceAccess> evidence;
    private final Clock clock;
    public RecommendationListQueryService(MembershipQueryService memberships,RecommendationListQueryRepository repository,
        AnalysisQueryRepository analyses,AnalysisResponseAssembler assembler,JsonMapper json,RecommendationCursorCodec cursors,
        ObjectProvider<RecommendationInterestSource> interests,ObjectProvider<NoticeCardSource> notices,ObjectProvider<AnalysisEvidenceAccess> evidence,Clock clock) {
        this(memberships,repository,analyses,assembler,json,cursors,interests,notices,evidence,clock,null);
    }
    /** @param signals 정정 공고 관측 신호(카드 {@code pendingNoticeCorrection}). 없으면 신호를 내지 않는다 */
    public RecommendationListQueryService(MembershipQueryService memberships,RecommendationListQueryRepository repository,
        AnalysisQueryRepository analyses,AnalysisResponseAssembler assembler,JsonMapper json,RecommendationCursorCodec cursors,
        ObjectProvider<RecommendationInterestSource> interests,ObjectProvider<NoticeCardSource> notices,ObjectProvider<AnalysisEvidenceAccess> evidence,Clock clock,
        a509.sai42.analysis.repository.NoticeCorrectionSignalRepository signals) {
        this(memberships,repository,analyses,assembler,json,cursors,interests,notices,evidence,clock,signals,null);
    }
    /** @param profiles 고정 실적 스냅숏(유사 실적 건수에서 같은 NTIS 과제 묶기). 없으면 실적 ID 그대로 센다 */
    public RecommendationListQueryService(MembershipQueryService memberships,RecommendationListQueryRepository repository,
        AnalysisQueryRepository analyses,AnalysisResponseAssembler assembler,JsonMapper json,RecommendationCursorCodec cursors,
        ObjectProvider<RecommendationInterestSource> interests,ObjectProvider<NoticeCardSource> notices,ObjectProvider<AnalysisEvidenceAccess> evidence,Clock clock,
        a509.sai42.analysis.repository.NoticeCorrectionSignalRepository signals,ObjectProvider<a509.sai42.company.api.CompanyProfileQueryService> profiles) {
        this(memberships,repository,analyses,assembler,json,cursors,interests,notices,evidence,clock,signals,profiles,null);
    }
    /** @param notEvaluable 점수 옆 평가 불가 항목 수·배점(FE 11-12). 없으면(시험 조립) 0개·0점 */
    @org.springframework.beans.factory.annotation.Autowired
    public RecommendationListQueryService(MembershipQueryService memberships,RecommendationListQueryRepository repository,
        AnalysisQueryRepository analyses,AnalysisResponseAssembler assembler,JsonMapper json,RecommendationCursorCodec cursors,
        ObjectProvider<RecommendationInterestSource> interests,ObjectProvider<NoticeCardSource> notices,ObjectProvider<AnalysisEvidenceAccess> evidence,Clock clock,
        a509.sai42.analysis.repository.NoticeCorrectionSignalRepository signals,ObjectProvider<a509.sai42.company.api.CompanyProfileQueryService> profiles,
        a509.sai42.analysis.service.FixedCriterionPoints notEvaluable) {
        this.notEvaluable=notEvaluable;
        this.memberships=memberships;this.repository=repository;this.analyses=analyses;this.assembler=assembler;this.json=json;
        this.cursors=cursors;this.interests=interests;this.notices=notices;this.evidence=evidence;this.clock=clock;this.signals=signals;
        this.profiles=profiles;
    }
    private final a509.sai42.analysis.repository.NoticeCorrectionSignalRepository signals;
    private final ObjectProvider<a509.sai42.company.api.CompanyProfileQueryService> profiles;
    private final a509.sai42.analysis.service.FixedCriterionPoints notEvaluable;
    /**
     * 추천 목록과 회사 단위 진행 상태(8.1, FE 11-10 결정). 목록이 비어 있을 때 FE가 원인을 구분한다:
     * 관심 분야 미설정 → 입력 안내, 대기·실행 중 분석 있음 → 추천 준비 중, 둘 다 아님 → 추천 공고 없음.
     */
    @Transactional(readOnly=true)
    public a509.sai42.recommendation.dto.response.RecommendationPageResponse page(UUID user,UUID company,RecommendationFilters filters,String cursor,int size) {
        var cards=get(user,company,filters,cursor,size);
        var access=memberships.requirePublicViewer(user,company);
        var current=interests.getIfAvailable().current(company);
        boolean configured=current.fields().stream().anyMatch(f->f.kind()==RecommendationInterestSource.Kind.TECH);
        var pending=repository.pending(company,access.dataBasis());
        return new a509.sai42.recommendation.dto.response.RecommendationPageResponse(cards.items(),cards.nextCursor(),cards.hasNext(),
            new a509.sai42.recommendation.dto.response.RecommendationPageResponse.AnalysisState(pending.queued(),pending.processing(),configured));
    }
    @Transactional(readOnly=true)
    public CursorPage<RecommendationCardResponse> get(UUID user,UUID company,RecommendationFilters filters,String cursor,int size) {
        var access=memberships.requirePublicViewer(user,company);
        if(size<1 || size>100) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        var interestSource=interests.getIfAvailable(); var noticeSource=notices.getIfAvailable();
        if(interestSource==null || noticeSource==null) throw new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR);
        var current=interestSource.current(company);
        if(current==null || !current.companyId().equals(company)) throw new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR);
        var scope=new RecommendationCursorCodec.Scope(company,access.dataBasis(),current.version(),filters.key());
        var after=cursors.decode(cursor,scope);
        List<RecommendationCardResponse> result=new ArrayList<>();
        List<RecommendationRankingPolicy.Key> keys=new ArrayList<>();
        Set<UUID> seen=new HashSet<>(); Map<UUID,UUID> analysisOf=new HashMap<>();
        if(current.fields().stream().noneMatch(f->f.kind()==RecommendationInterestSource.Kind.TECH)) return new CursorPage<>(List.of(),null,false);
        var now=clock.instant();
        Map<UUID,Map<UUID,UUID>> projectGroups=new HashMap<>();
        boolean more=false;
        while(result.size()<=size) {
            var rows=repository.page(company,access.dataBasis(),filters,after,100);
            if(rows.isEmpty()) break;
            Set<NoticeCardSource.Key> needed=new HashSet<>(); rows.forEach(r->needed.add(new NoticeCardSource.Key(r.noticeId(),r.noticeVersionId())));
            var cards=noticeSource.cards(Set.copyOf(needed));
            if(cards==null || !cards.keySet().equals(needed)) throw new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR);
            var links=analyses.evidenceFor(rows.stream().map(RecommendationListQueryRepository.Row::analysisId).toList());
            Map<UUID,Set<UUID>> readable=readable(user,company,access.dataBasis(),rows,links);
            var facts=repository.cardFacts(rows.stream().map(RecommendationListQueryRepository.Row::analysisId).toList());
            var taskReasons=repository.taskReasons(rows.stream().map(RecommendationListQueryRepository.Row::analysisId).toList());
            var corrections=signals==null?Map.<UUID,a509.sai42.analysis.api.PendingNoticeCorrection>of()
                :signals.latest(rows.stream().map(RecommendationListQueryRepository.Row::analysisId).toList());
            for(var row:rows) {
                after=row.key(); var card=cards.get(new NoticeCardSource.Key(row.noticeId(),row.noticeVersionId()));
                if(card==null) throw new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR);
                if(card.cancelled() || (card.deadline()!=null && !card.deadline().at().isAfter(now))) continue;
                if(!seen.add(row.noticeId()) || !new RecommendationInterestFilter().matches(current.fields(),card.classifications())) continue;
                if(result.size()==size) { more=true; break; }
                String reason=null;
                if(card.noticeEvidenceReadable()) for(var phrase:assembler.phrases(row.summaryJson(),"reasons",readable.getOrDefault(row.analysisId(),Set.of())))
                    if(Objects.equals(row.primaryReason(),phrase.get("text"))) { reason=row.primaryReason();break; }
                if(reason==null && card.noticeEvidenceReadable())
                    reason=taskReason(taskReasons==null?null:taskReasons.get(row.analysisId()),readable.getOrDefault(row.analysisId(),Set.of()));
                var flags=json.readTree(row.summaryJson()).path("flags");
                if(!flags.path("needs_company_input").isBoolean() || !flags.path("needs_source_review").isBoolean())
                    throw new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR);
                result.add(new RecommendationCardResponse(row.recommendationId(),row.noticeId(),row.noticeVersionId(),card.title(),card.organization(),
                    row.group(),row.eligibility(),row.taskFit(),reason,flags.path("needs_company_input").asBoolean(),flags.path("needs_source_review").asBoolean(),
                    card.deadline(),"SUCCEEDED",row.validity(),access.dataBasis(),row.analysisVersion(),corrections.get(row.analysisId()),
                    row.key().officialScore()==null?null:new RecommendationCardResponse.Score(row.key().officialScore(),row.key().bonusScore()),card.amount(),
                    eligibility(facts.get(row.analysisId())),relatedProjectCount(facts.get(row.analysisId()),readable.getOrDefault(row.analysisId(),Set.of()),
                        projectGroups.computeIfAbsent(row.profileRevisionId(),revision->projectGroups(company,access.dataBasis(),revision))),
                    row.parentNoticeId(),card.bidClassificationNo()));
                keys.add(row.key()); analysisOf.put(row.recommendationId(),row.analysisId());
            }
            if(more || rows.size()<100) break;
        }
        return new CursorPage<>(withNotEvaluable(result,analysisOf),more?cursors.encode(scope,keys.getLast()):null,more);
    }
    /**
     * 점수 옆 평가 불가 항목 수·배점(FE 11-12). 내보낼 카드에만 구한다(배점은 고정 입력 포트를 불러서 찾으므로 후보 행 전체에는 하지 않는다).
     * 부품이 없으면(시험 조립) 0개·0점.
     */
    private List<RecommendationCardResponse> withNotEvaluable(List<RecommendationCardResponse> cards,Map<UUID,UUID> analysisOf) {
        if(notEvaluable==null || cards.isEmpty()) return cards;
        Map<UUID,UUID> analysisByCard=new LinkedHashMap<>();
        for(var card:cards) analysisByCard.put(card.recommendationId(),analysisOf.get(card.recommendationId()));
        var summaries=notEvaluable.summarize(analysisByCard.values().stream().filter(Objects::nonNull).toList());
        List<RecommendationCardResponse> result=new ArrayList<>();
        for(var card:cards) {
            var summary=summaries.get(analysisByCard.get(card.recommendationId()));
            result.add(summary==null || card.score()==null?card:card.withScore(new RecommendationCardResponse.Score(
                card.score().official(),card.score().bonus(),summary.count(),summary.points())));
        }
        return result;
    }
    private static RecommendationCardResponse.EligibilitySummary eligibility(RecommendationListQueryRepository.CardFacts facts) {
        if(facts==null) throw new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR);
        return new RecommendationCardResponse.EligibilitySummary(facts.eligibility().satisfied(),facts.eligibility().total());
    }
    /**
     * 직접·부분 관련 과업에 연결된 회사 실적 수(같은 실적은 한 번). 근거를 지금 읽을 수 없는 과업 결과가 하나라도 있으면
     * 0으로 오해하지 않게 null(상세에서도 그 과업의 기업 근거를 보여 주지 않는 경우와 같은 기준).
     */
    static Integer relatedProjectCount(RecommendationListQueryRepository.CardFacts facts,Set<UUID> readable) {
        return relatedProjectCount(facts,readable,Map.of());
    }
    /**
     * @param groups 실적 ID → 대표 실적 ID({@link RelatedProjectGroups}). NTIS {@code POSSIBLE_DUPLICATE}·{@code CONFLICT}로
     * 같은 과제인 실적은 대표 하나로 센다(BE1 권장). 지도에 없는 ID는 그대로 센다
     */
    static Integer relatedProjectCount(RecommendationListQueryRepository.CardFacts facts,Set<UUID> readable,Map<UUID,UUID> groups) {
        if(facts==null) throw new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR);
        Set<UUID> projects=new HashSet<>();
        for(var task:facts.relatedTasks()) {
            if(!readable.contains(task.resultId())) return null;
            for(UUID project:task.projectIds()) projects.add(groups.getOrDefault(project,project));
        }
        return projects.size();
    }
    /**
     * 분석이 고정한 프로필 버전의 실적 스냅숏으로 같은 과제 묶음을 만든다. 스냅숏을 읽을 수 없으면 묶지 않고(빈 지도)
     * 실적 ID 그대로 센다 — 카드 목록 전체를 실패시키지 않는다.
     */
    private Map<UUID,UUID> projectGroups(UUID company,DataBasis basis,UUID revision) {
        var source=profiles==null?null:profiles.getIfAvailable();
        if(source==null || revision==null) return Map.of();
        try {
            return source.findPerformanceSnapshot(company,basis,revision)
                .map(snapshot->RelatedProjectGroups.representatives(snapshot.records())).orElse(Map.of());
        } catch(RuntimeException failure) { return Map.of(); }
    }
    /**
     * 저장된 추천 이유가 없을 때 과업 비교 결과로 만든 정해진 문구. 모델이 쓴 문장은 쓰지 않는다.
     * 근거 과업 결과를 이 사용자가 열람할 수 있을 때만 준다(저장된 이유와 같은 규칙).
     */
    static String taskReason(RecommendationListQueryRepository.TaskReason fit,Set<UUID> readable) {
        if(fit==null || !readable.contains(fit.resultId())) return null;
        String phrase=a509.sai42.analysis.service.AnalysisReasonCatalog.taskPhrase(fit.relevance());
        if(phrase==null || fit.comparable()<=0) return null;
        return "과업 "+fit.comparable()+"개 중 "+fit.matched()+"개에서 "+phrase;
    }
    private Map<UUID,Set<UUID>> readable(UUID user,UUID company,DataBasis basis,List<RecommendationListQueryRepository.Row> rows,
        Map<UUID,Map<UUID,Set<UUID>>> links) {
        var provider=evidence.getIfAvailable(); if(provider==null) return Map.of();
        try {
            var scopes=rows.stream().map(r->new AnalysisEvidenceAccess.Scope(r.analysisId(),r.profileRevisionId(),links.getOrDefault(r.analysisId(),Map.of()))).toList();
            var found=provider.readableResults(user,company,basis,scopes); Map<UUID,Set<UUID>> safe=new HashMap<>();
            for(var scope:scopes) { var ids=new HashSet<>(found.getOrDefault(scope.analysisId(),Set.of())); ids.retainAll(scope.linkedProfileEvidenceIds().keySet()); safe.put(scope.analysisId(),Set.copyOf(ids)); }
            return safe;
        } catch(RuntimeException failure) { return Map.of(); }
    }
}
