package a509.sai42.analysis.service;

import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import a509.sai42.analysis.api.*;
import a509.sai42.analysis.model.AnalysisReadModel;
import a509.sai42.analysis.repository.AnalysisQueryRepository;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.api.MembershipQueryService;

@Service
public class AnalysisQueryService implements AnalysisQueryApi {
    private final MembershipQueryService memberships;
    private final AnalysisQueryRepository repository;
    private final AnalysisResponseAssembler assembler;
    private final ObjectProvider<AnalysisNoticeSource> sources;
    private final ObjectProvider<AnalysisEvidenceAccess> evidence;
    public AnalysisQueryService(MembershipQueryService memberships,AnalysisQueryRepository repository,
        AnalysisResponseAssembler assembler,ObjectProvider<AnalysisNoticeSource> sources,ObjectProvider<AnalysisEvidenceAccess> evidence) {
        this(memberships,repository,assembler,sources,evidence,null);
    }
    public AnalysisQueryService(MembershipQueryService memberships,AnalysisQueryRepository repository,
        AnalysisResponseAssembler assembler,ObjectProvider<AnalysisNoticeSource> sources,ObjectProvider<AnalysisEvidenceAccess> evidence,
        a509.sai42.analysis.repository.NoticeCorrectionSignalRepository signals) {
        this(memberships,repository,assembler,sources,evidence,signals,null);
    }
    /**
     * @param signals     정정 공고 관측 신호(8.2 {@code pendingNoticeCorrection}). 없으면 신호를 내지 않는다
     * @param fixedInputs BE2 채택 항목 포트(과업·평가 항목의 이름과 배점). 없으면 이름 없이 내보낸다
     */
    public AnalysisQueryService(MembershipQueryService memberships,AnalysisQueryRepository repository,
        AnalysisResponseAssembler assembler,ObjectProvider<AnalysisNoticeSource> sources,ObjectProvider<AnalysisEvidenceAccess> evidence,
        a509.sai42.analysis.repository.NoticeCorrectionSignalRepository signals,
        ObjectProvider<a509.sai42.analysis.input.NoticeFixedInputSource> fixedInputs) {
        this(memberships,repository,assembler,sources,evidence,signals,fixedInputs,null);
    }
    /** @param extracted 원문 추출 모드(11-17) 입력. 분석이 고정한 묶음이 공고 추출이면 이름·배점·조건 정보를 추출 행에서 읽는다 */
    @org.springframework.beans.factory.annotation.Autowired
    public AnalysisQueryService(MembershipQueryService memberships,AnalysisQueryRepository repository,
        AnalysisResponseAssembler assembler,ObjectProvider<AnalysisNoticeSource> sources,ObjectProvider<AnalysisEvidenceAccess> evidence,
        a509.sai42.analysis.repository.NoticeCorrectionSignalRepository signals,
        ObjectProvider<a509.sai42.analysis.input.NoticeFixedInputSource> fixedInputs,
        ObjectProvider<a509.sai42.analysis.notice.ExtractedNoticeInputs> extracted) {
        this.memberships=memberships; this.repository=repository; this.assembler=assembler; this.sources=sources; this.evidence=evidence;
        this.signals=signals; this.fixedInputs=fixedInputs; this.extracted=extracted;
    }
    private final ObjectProvider<a509.sai42.analysis.input.NoticeFixedInputSource> fixedInputs;
    private final ObjectProvider<a509.sai42.analysis.notice.ExtractedNoticeInputs> extracted;
    /**
     * 원문 추출 모드(11-17)로 만든 분석의 조건 줄 정보. 규칙 ID가 BE3 공고 추출 ID라 BE2 상세 어댑터에 없으므로, 분석이 고정한
     * 추출 행에서 분류·조건 내용·인용·쪽·파일 이름을 채운다. BE2 묶음 분석이면 BE2 값 그대로다.
     */
    private AnalysisNoticeSource.DetailMetadata withExtractedConditions(AnalysisReadModel a,AnalysisNoticeSource.DetailMetadata metadata) {
        var inputs=extracted==null?null:extracted.getIfAvailable();
        if(inputs==null) return metadata;
        var adoption=repository.fixedAdoption(a.analysisId()).orElse(null);
        if(adoption==null) return metadata;
        var row=inputs.extraction(adoption.bundleId()).orElse(null);
        if(row==null || !row.itemsChecksum().equals(adoption.contentHash())) return metadata;
        Map<UUID,AnalysisNoticeSource.Condition> conditions=new LinkedHashMap<>(inputs.conditions(row));
        metadata.conditions().forEach(conditions::putIfAbsent);
        return new AnalysisNoticeSource.DetailMetadata(conditions,metadata.submissionItems(),metadata.representativeReferenceDate());
    }
    /**
     * 과업·평가 항목의 이름과 배점(FE 11-10 요청 1·3번). 표시용 부가 정보라 조회 장애는 이름 없음으로 처리한다.
     * 현재 채택 묶음이 아니라 <b>분석이 고정한 묶음</b>에서 찾는다: 재채택 뒤 재분석이 끝나기 전에도
     * 예전 분석 옆에는 분석 당시의 이름이 나온다. 받은 묶음의 내용 해시가 분석에 남긴 값과 다르면 쓰지 않는다.
     */
    private AnalysisResponseAssembler.ItemLabels labels(AnalysisReadModel a) {
        var port=FixedCriterionPoints.port(fixedInputs,extracted);
        if(port==null) return AnalysisResponseAssembler.ItemLabels.NONE;
        try {
            var fixed=FixedCriterionPoints.fixedInput(repository,port,a.analysisId()).orElse(null);
            if(fixed==null) return AnalysisResponseAssembler.ItemLabels.NONE;
            Map<UUID,String> tasks=new HashMap<>();
            // 표시용 과업 이름: 원문 제어문자(U+0001 등)는 공백으로, 맨 앞 글머리 기호·끝 마침표·끝에 붙은 요구사항 표 항목 이름은 떼서 보인다(BE2 공용 규칙).
            // 정리 결과가 없으면 원래 값을 쓴다(표에서 뺄지는 아래 NoticeDisplayText.placeholder로 본다). 분석 입력·해시는 그대로다
            fixed.tasks().forEach(t->{
                String name=a509.sai42.notice.query.NoticeDisplayText.name(t.purpose());
                tasks.put(t.taskId(),name==null?t.purpose():name);
            });
            Map<UUID,AnalysisResponseAssembler.ItemLabels.Criterion> criteria=new HashMap<>();
            fixed.criteria().forEach(c->criteria.put(c.criterionId(),new AnalysisResponseAssembler.ItemLabels.Criterion(
                c.title(),c.officialPoints(),c.unit(),c.parentId(),c.leaf())));
            return new AnalysisResponseAssembler.ItemLabels(tasks,criteria);
        } catch(RuntimeException ex) { return AnalysisResponseAssembler.ItemLabels.NONE; }
    }
    /** 읽을 수 있는 결과에 연결된 회사 근거의 출처와 기준일(FE 11-10 요청 3·4번). 같은 출처·기준일은 한 번만 준다. */
    private Map<UUID,List<Object>> companyEvidence(UUID company,DataBasis basis,AnalysisReadModel a,Map<UUID,Set<UUID>> links,Set<UUID> readable) {
        var provider=evidence.getIfAvailable();
        if(provider==null || readable.isEmpty()) return Map.of();
        Set<UUID> ids=new HashSet<>();
        for(UUID result:readable) ids.addAll(links.getOrDefault(result,Set.of()));
        if(ids.isEmpty()) return Map.of();
        Map<UUID,AnalysisEvidenceAccess.EvidenceSource> found;
        try { found=provider.evidenceSources(company,basis,a.profileRevisionId(),ids); }
        catch(RuntimeException ex) { return Map.of(); }
        Map<UUID,List<Object>> byResult=new HashMap<>();
        for(UUID result:readable) {
            Set<AnalysisEvidenceAccess.EvidenceSource> unique=new LinkedHashSet<>();
            links.getOrDefault(result,Set.of()).stream().sorted().forEach(id->{ var s=found.get(id); if(s!=null) unique.add(s); });
            List<Object> items=new ArrayList<>();
            for(var s:unique) {
                Map<String,Object> item=new LinkedHashMap<>();
                item.put("sourceKind",s.kind()); item.put("sourceCode",s.sourceCode()); item.put("basisDate",s.basisDate());
                if(s.name()!=null) item.put("name",s.name());
                items.add(item);
            }
            byResult.put(result,List.copyOf(items));
        }
        return byResult;
    }
    private final a509.sai42.analysis.repository.NoticeCorrectionSignalRepository signals;
    private AnalysisNoticeSource source() {
        var source=sources.getIfAvailable();
        if(source==null) throw new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR);
        return source;
    }
    @Override @Transactional(readOnly=true)
    public AnalysisDetailResult detail(UUID user,UUID company,UUID notice) {
        var access=memberships.requirePublicViewer(user,company); var source=source();
        var n=source.findNotices(Set.of(notice)).get(notice);
        if(n==null) throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);
        var a=repository.find(company,access.dataBasis(),List.of(notice)).get(notice);
        if(a.analysisId()==null) return new AnalysisDetailResult(notice,null,a.jobStatus(),"NO_RESULT",
            null,access.dataBasis()==DataBasis.COMPANY_SHARED && !"CANCELLED".equals(n.recordStatus()),
            null,null,null,null,null,null,null,null,null,null,null,null,null,null);
        if("INVALIDATED".equals(a.validity())) return new AnalysisDetailResult(notice,a.analysisId(),a.jobStatus(),a.validity(),
            null,null,access.dataBasis(),null,List.of(),List.of(),List.of(),List.of(),List.of(),List.of(),List.of(),
            a.noticeVersionId(),a.profileVersion(),a.analysisVersion(),a.analyzedAt(),
            new AnalysisDetailResult.Invalidation(a.invalidationReason(),a.invalidatedAt()));
        var metadata=withExtractedConditions(a,source.detail(notice,a.noticeVersionId()));
        var links=repository.evidence(a.analysisId());
        var scopes=List.of(new AnalysisEvidenceAccess.Scope(a.analysisId(),a.profileRevisionId(),links));
        Set<UUID> readable=new HashSet<>(readable(user,company,access.dataBasis(),scopes).getOrDefault(a.analysisId(),Set.of()));
        // BE2's public rule text does not prove that a company's derived result text is public.
        // Missing 105 links stay hidden until an explicit provenance contract can attest them.
        var labels=labels(a);
        // 이름에 글자·숫자가 없거나("-----"), 요구사항 표 항목 이름뿐이거나("요구사항 ID"), 목차 번호로 시작하는("VII. 별첨") 과업은
        // 조립기가 과업 적합성 표의 행에서만 뺀다(표시만). taskFitCoverage 숫자는 분석 결과 그대로라 표의 행 수와 다를 수 있다
        var tasks=repository.tasks(a.analysisId());
        return assembler.assemble(a,access.dataBasis(),metadata,repository.conditions(a.analysisId()),
            tasks,repository.evaluations(a.analysisId()),readable,labels,
            companyEvidence(company,access.dataBasis(),a,links,readable))
            .withPendingNoticeCorrection(signals==null?null:signals.latest(a.analysisId()));
    }
    @Override @Transactional(readOnly=true)
    public List<AnalysisSummaryResult> summaries(UUID user,UUID company,List<UUID> notices) {
        var access=memberships.requirePublicViewer(user,company);
        if(notices==null || notices.size()>100 || notices.stream().anyMatch(Objects::isNull)) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        Set<UUID> unique=new LinkedHashSet<>(notices);
        if(unique.isEmpty()) return List.of();
        var known=source().findNotices(unique);
        if(!known.keySet().containsAll(unique)) throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);
        var rows=repository.find(company,access.dataBasis(),unique);
        var valid=rows.values().stream().filter(a->a.analysisId()!=null && !"INVALIDATED".equals(a.validity())).toList();
        var links=repository.evidenceFor(valid.stream().map(AnalysisReadModel::analysisId).toList());
        var readable=readable(user,company,access.dataBasis(),valid.stream().map(a->new AnalysisEvidenceAccess.Scope(
            a.analysisId(),a.profileRevisionId(),links.getOrDefault(a.analysisId(),Map.of()))).toList());
        return notices.stream().map(id->{
            var a=rows.get(id); boolean expose=a.analysisId()!=null && !"INVALIDATED".equals(a.validity());
            var reasons=expose?assembler.phrases(a.summaryJson(),"reasons",readable.getOrDefault(a.analysisId(),Set.of())):List.<Map<String,Object>>of();
            return new AnalysisSummaryResult(id,a.jobStatus(),a.validity(),expose?a.group():null,expose?a.eligibility():null,
                expose?a.taskFit():null,reasons.isEmpty()?null:(String)reasons.getFirst().get("text"));
        }).toList();
    }
    private Map<UUID,Set<UUID>> readable(UUID user,UUID company,DataBasis basis,List<AnalysisEvidenceAccess.Scope> scopes) {
        if(scopes.isEmpty()) return Map.of();
        var provider=evidence.getIfAvailable(); if(provider==null) return Map.of();
        try {
            var reported=provider.readableResults(user,company,basis,scopes);
            Map<UUID,Set<UUID>> safe=new HashMap<>();
            for(var scope:scopes) {
                Set<UUID> ids=new HashSet<>(reported.getOrDefault(scope.analysisId(),Set.of()));
                ids.retainAll(scope.linkedProfileEvidenceIds().keySet()); safe.put(scope.analysisId(),Set.copyOf(ids));
            }
            return safe;
        } catch(RuntimeException ex) { return Map.of(); }
    }
}
