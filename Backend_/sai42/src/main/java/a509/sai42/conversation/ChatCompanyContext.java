package a509.sai42.conversation;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import a509.sai42.analysis.api.AnalysisQueryApi;
import a509.sai42.analysis.api.AnalysisDetailResult;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.company.api.*;
import a509.sai42.common.domain.DataBasis;
import tools.jackson.databind.json.JsonMapper;

/** Read-only, current-authorized context. No analysis submission or direct project SQL. */
@Service
public class ChatCompanyContext {
    private final CompanyProfileQueryService profiles;
    private final MembershipQueryService members;
    private final AnalysisQueryApi analyses;
    private final JsonMapper json;
    private TransactionTemplate analysisRead;
    public ChatCompanyContext(CompanyProfileQueryService profiles, MembershipQueryService members,
            AnalysisQueryApi analyses, JsonMapper json) {
        this.profiles=profiles;this.members=members;this.analyses=analyses;this.json=json;
    }
    @Autowired
    public ChatCompanyContext(CompanyProfileQueryService profiles, MembershipQueryService members,
            AnalysisQueryApi analyses, JsonMapper json, PlatformTransactionManager transactionManager) {
        this(profiles,members,analyses,json);
        analysisRead=new TransactionTemplate(transactionManager);
        analysisRead.setReadOnly(true);
        analysisRead.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }
    private a509.sai42.notice.query.NoticeQueryRepository notices;
    /** 공고 본건(ANNOUNCEMENT) 화면에서 연 대화도 그 공고의 신청 단위 분석을 읽게 한다(11-17). 없으면 본건 id 그대로. */
    @Autowired(required=false)
    void setNotices(a509.sai42.notice.query.NoticeQueryRepository notices) { this.notices=notices; }
    /** 분석은 신청 단위(APPLICATION_UNIT) 기준이다. 취소되지 않은 신청 단위가 정확히 하나인 공고 본건이면 그 단위로 읽고, 아니면 받은 id 그대로. */
    UUID analysisTarget(UUID notice) {
        if(notices==null)return notice;
        var units=notices.findApplicationUnits(notice).stream().filter(u->!"CANCELLED".equals(u.recordStatus())).toList();
        return units.size()==1?units.getFirst().id():notice;
    }
    private AnalysisDetailResult detail(UUID user,UUID company,UUID notice) {
        UUID target=analysisTarget(notice);
        // A caught REQUIRED API exception must not mark chat's enclosing save transaction rollback-only.
        return analysisRead==null?analyses.detail(user,company,target):
            analysisRead.execute(status->analyses.detail(user,company,target));
    }
    public List<Map<String,Object>> load(UUID user, Map<String,Object> room) {
        ChatAccess.require(members,user,room);
        if(ChatAccess.trial(room))return List.of();
        UUID company=(UUID)room.get("company_id");
        List<Map<String,Object>> result=new ArrayList<>();
        var profile=profiles.findLatestProfile(company,DataBasis.COMPANY_SHARED);
        var snapshot=profile.flatMap(p->profiles.findPerformanceSnapshot(company,DataBasis.COMPANY_SHARED,p.revisionId()));
        Map<String,Object> summary=new LinkedHashMap<>();
        summary.put("kind","PERFORMANCE_SUMMARY");
        summary.put("meaning","NTIS 연구과제 등 실적 보유 정보. 완료·자격 충족 판정이 아님. 목록은 일부만 답변에 제공될 수 있음.");
        summary.put("status",snapshot.isPresent()?"AVAILABLE":"NOT_READY");
        if(snapshot.isPresent()) {
            var s=snapshot.get();
            Map<String,Long> counts=new TreeMap<>();int omitted=0;
            for(var record:s.records()) {
                var ids=record.evidenceIds();
                if(ids.isEmpty() || ids.size()>CompanyProfileQueryService.MAX_REVISION_EVIDENCE) {omitted++;continue;}
                var available=profiles.findEvidenceAvailability(company,DataBasis.COMPANY_SHARED,s.revisionId(),ids);
                if(available.size()!=ids.size() || !new HashSet<>(available.stream().map(EvidenceAvailability::revisionEvidenceId).toList()).equals(new HashSet<>(ids))
                        || available.stream().anyMatch(e->e.status()!=EvidenceAvailability.Status.AVAILABLE)) {omitted++;continue;}
                Map<String,Object> row=new LinkedHashMap<>();
                row.put("kind","PERFORMANCE_RECORD");row.put("title",record.title());row.put("sourceType",record.sourceType());
                row.put("type",record.type());row.put("verificationStatus",record.verificationStatus());
                row.put("startDate",record.startDate());row.put("endDate",record.endDate());
                row.put("completionStatus",record.completionStatus());row.put("completedDate",record.completedDate());
                row.put("periodStatus",record.periodStatus());row.put("completeness",record.completeness());
                if(record.research()!=null) {
                    var research=record.research();Map<String,Object> details=new LinkedHashMap<>();
                    details.put("goal",excerpt(research.goal(),400));details.put("summary",excerpt(research.summary(),500));
                    details.put("goalTruncated",research.goalTruncated() || length(research.goal())>400);
                    details.put("summaryTruncated",research.summaryTruncated() || length(research.summary())>500);
                    details.put("keywords",research.keywords().stream().limit(10).map(k->excerpt(k,60)).toList());
                    details.put("keywordsTruncated",research.keywords().size()>10 || research.keywords().stream().anyMatch(k->length(k)>60));
                    row.put("research",details);
                }
                row.put("amount",record.amount());row.put("amountScope",record.amountScope());row.put("amountBasis",record.amountBasis());
                row.put("meaning","NTIS 실적·연구과제 보유 사실. 기간 종료는 실제 수행 완료가 아니며 공고 조건 인정 여부는 별도 분석으로 확인.");
                if(add(result,"performance-record:"+record.recordId(),s.revisionId().toString(),"기업 실적 · "+record.sourceType(),row)) {
                    var source=new LinkedHashMap<>(result.removeLast());
                    source.put("revisionEvidenceIds",ids.stream().map(UUID::toString).toList());result.add(source);
                    counts.merge(record.sourceType(),1L,Long::sum);
                }
                else omitted++;
            }
            summary.put("basisAt",s.basisAt());summary.put("readableRecordCounts",counts);
            summary.put("hasOmittedRecords",omitted>0);
            summary.put("sourceCoverage",s.sourceCoverage().stream().map(c->Map.of("source",c.source(),"state",c.state().name())).toList());
            summary.put("emptyMeaning","조회 가능한 실적 0건과 미수집·실패는 다름. sourceCoverage의 SUCCEEDED 출처만 정상 수집 상태.");
        }
        add(result,"performance-summary:"+company,profile.map(p->p.revisionId().toString()).orElse(company.toString()),"기업 NTIS 실적 조회 상태",summary);
        if(room.get("opportunity_id") instanceof UUID notice) {
            AnalysisDetailResult a;
            try {
                a=detail(user,company,notice); // API enforces permissions and masks unavailable evidence.
            } catch(RuntimeException failure) {
                // Authentication/authorization failures must never turn into permission to use company data.
                if(failure instanceof BusinessException business &&
                        Set.of(401,403).contains(business.getErrorCode().status().value()))throw failure;
                ChatAccess.require(members,user,room);
                add(result,"analysis-summary:"+notice,notice.toString(),"공고별 기업 분석 상태",
                    Map.of("kind","ANALYSIS_SUMMARY","lookupStatus","UNAVAILABLE",
                        "meaning","분석 상태 확인 불가. 결과 없음·분석 실패·자격 미충족으로 추정하지 않는다."));
                return result;
            }
            Map<String,Object> state=new LinkedHashMap<>();
            state.put("kind","ANALYSIS_SUMMARY");state.put("lookupStatus","AVAILABLE");state.put("reason",a.reason());state.put("dataBasis",a.dataBasis());
            state.put("currentValidity",a.currentValidity());state.put("jobStatus",a.jobStatus());
            state.put("analysisRequestable",a.analysisRequestable());state.put("pendingNoticeCorrection",a.pendingNoticeCorrection());
            state.put("invalidation",a.invalidation());state.put("analyzedAt",a.analyzedAt());
            boolean usable=Set.of("CURRENT","REVIEW_REQUIRED").contains(Objects.toString(a.currentValidity(),""));
            if(usable && a.recommendation()!=null) {
                Map<String,Object> recommendation=new LinkedHashMap<>();
                for(String key:List.of("score","group","eligibilityStatus","taskFit","reason","taskFitCoverage"))
                    if(a.recommendation().containsKey(key))recommendation.put(key,a.recommendation().get(key));
                state.put("recommendation",recommendation);
            }
            state.put("meaning","공고별 분석. NO_RESULT는 결과 없음, INVALIDATED는 무효화, REVIEW_REQUIRED는 정보 변경으로 재확인 필요. score null은 0점이 아님. PROJECTS_EXCLUDED는 일부 실적만 비교함.");
            String doc=Objects.toString(a.analysisId(),notice.toString());
            int omittedConditions=0,omittedTasks=0;
            if(usable) {
                if(a.eligibilityConditions()!=null)for(var condition:a.eligibilityConditions()) {
                    Map<String,Object> row=new LinkedHashMap<>();row.put("kind","ANALYSIS_CONDITION");row.put("currentValidity",a.currentValidity());
                    row.put("condition",condition);row.put("meaning","이 조건의 status SATISFIED만 해당 조건 충족. 특정 실적이 인정됐다고 연결할 근거 ID는 제공되지 않음.");
                    if(!add(result,"analysis-condition:"+notice+":"+condition.conditionId(),doc,"공고 자격 조건 판정",row))omittedConditions++;
                }
                if(a.taskMatches()!=null)for(int i=0;i<a.taskMatches().size();i++) {
                    Map<String,Object> row=new LinkedHashMap<>();row.put("kind","ANALYSIS_TASK");row.put("currentValidity",a.currentValidity());
                    row.put("taskMatch",a.taskMatches().get(i));row.put("meaning","과업 관련성은 자격 요건 충족·특정 실적 인정과 다름.");
                    if(!add(result,"analysis-task:"+notice+":"+i,doc,"공고 과업 관련성",row))omittedTasks++;
                }
            }
            state.put("omittedConditionCount",omittedConditions);state.put("omittedTaskCount",omittedTasks);
            state.put("detailSelection","입력 크기·내용 제한으로 빠진 상세 수. 이후 검색 선택으로 추가 생략될 수 있으므로 0이어도 전체 상세 제공을 뜻하지 않음.");
            if(!add(result,"analysis-summary:"+notice,doc,"공고별 기업 분석 상태",state)) {
                // Even an oversized recommendation reason must not erase the validity/omission envelope.
                state.remove("recommendation");state.remove("pendingNoticeCorrection");state.remove("invalidation");
                state.put("summaryDetailsOmitted",true);
                if(!add(result,"analysis-summary:"+notice,doc,"공고별 기업 분석 상태",state))
                    throw new IllegalStateException("ANALYSIS_CONTEXT_RESTRICTED");
            }
        }
        return result;
    }
    private static int length(String text) {return text==null?0:text.length();}
    private static String excerpt(String text,int limit) {return text==null?null:text.substring(0,Math.min(text.length(),limit));}
    private boolean add(List<Map<String,Object>> result,String id,String document,String title,Object value) {
        String text=ChatContextIdentity.text(value,json);
        // Keep each context small enough to coexist with notice quotations in the existing 21KB budget.
        if(text.getBytes(StandardCharsets.UTF_8).length>5000 || ChatPolicy.SECRET.matcher(text).find())return false;
        try {
            String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
            result.add(Map.of("evidenceId",id,"documentId",document,"version",hash,"text",text,
                "sourceType","COMPANY_PROFILE","title",title,"location",Map.of()));return true;
        } catch(java.security.NoSuchAlgorithmException impossible) {throw new IllegalStateException(impossible);}
    }
}
