package a509.sai42.analysis.llm;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.function.Function;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.analysis.eligibility.JudgmentStatus;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.analysis.llm.application.*;
import a509.sai42.analysis.llm.config.*;
import a509.sai42.analysis.llm.persistence.*;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.idempotency.RequestHasher;
import static a509.sai42.analysis.llm.api.AssessmentExecutionManifest.*;
import static a509.sai42.analysis.llm.api.ClassificationInput.*;
/** Shared fixed input, manifest, scripted provider and in-memory ports for the LLM assessment tests. */
public final class AssessmentFixtures {
    public static final UUID ANALYSIS=UUID.randomUUID(),COMPANY=UUID.randomUUID(),RULE_A=UUID.randomUUID(),RULE_B=UUID.randomUUID(),
        CRIT_Q=UUID.randomUUID(),CRIT_P=UUID.randomUUID(),TASK=UUID.randomUUID(),REQUEST=UUID.randomUUID(),SCORING_REQUEST=UUID.randomUUID();
    public static final String CODE_FIT="PURPOSE_TASK_FIT",CODE_TECH="TECHNOLOGY_FIT",MODEL="test-model";
    public static final String INPUT_HASH=RequestHasher.sha256("fixed-input");
    private static final JsonMapper JSON=new JsonMapper();
    private AssessmentFixtures() {}
    public static AllowedEvidence company(String fragment,String text) {
        UUID id=UUID.nameUUIDFromBytes(fragment.getBytes(StandardCharsets.UTF_8));
        return new AllowedEvidence(AllowedEvidence.ref(EvidenceDomain.COMPANY,id,fragment,text),text,"G2B_AWARD",Map.of("projectId",fragment),"company_projects/"+fragment);
    }
    public static AllowedEvidence notice(String fragment,String text) {
        UUID id=UUID.nameUUIDFromBytes(("notice-"+fragment).getBytes(StandardCharsets.UTF_8));
        return new AllowedEvidence(AllowedEvidence.ref(EvidenceDomain.NOTICE,id,fragment,text),text,"NOTICE_DOCUMENT",Map.of(),"doc/1#"+fragment);
    }
    public static List<AllowedEvidence> evidence() {
        return List.of(company("c1","공공기관 문서 검색 시스템 구축 및 유지보수 수행 실적"),company("c2","클라우드 기반 데이터 분석 플랫폼 개발"),
            company("c3","ISO 27001 인증 보유, 정보보호 관리체계 운영"),notice("n1","최근 3년 이내 유사 사업 수행 실적 3억원 이상"));
    }
    public static ClassificationInput seed() { return seed(DataBasis.COMPANY_SHARED,evidence()); }
    public static ClassificationInput seed(DataBasis basis,List<AllowedEvidence> evidence) {
        EvidenceRef n1=notice("n1","최근 3년 이내 유사 사업 수행 실적 3억원 이상").ref();
        return new ClassificationInput(REQUEST,ANALYSIS,INPUT_HASH,COMPANY,basis,Map.of("applicationRole","SINGLE"),
            new FixedVersions(UUID.randomUUID(),3,"p".repeat(64),UUID.randomUUID(),2,null,"be2-input-fingerprint","notice-structure/v1","be2-canonical-fingerprint"),
            "criteria-catalog-v1","classification-policy-v1","classification-v1",
            List.of(new CatalogCriterion(CODE_FIT,"같은 목적·업무 수행 내용","OFFICIAL_OR_BONUS",List.of("도메인 유사성만으로 인정 금지")),
                new CatalogCriterion(CODE_TECH,"실제 기술·기능 수행 근거","OFFICIAL_OR_BONUS",List.of("기술명만으로 긍정 확정 금지"))),
            List.of(new EligibilityRule(RULE_A,null,"CONDITION",null,true,"최근 3년 유사 실적 1건 이상","PARTICIPATING_COMPANY",List.of(n1)),
                new EligibilityRule(RULE_B,null,"CONDITION",null,false,"지역 제한 없음","PARTICIPATING_COMPANY",List.of())),
            List.of(new OfficialCriterion(CRIT_Q,null,"유사 사업 수행 실적",new BigDecimal("20"),"점","QUALITATIVE",List.of(n1)),
                new OfficialCriterion(CRIT_P,null,"입찰 가격",new BigDecimal("10"),"점","PRICE",List.of())),
            List.of(new Task(TASK,"문서 검색 시스템 구축","Elasticsearch 검색 엔진","검색 포털·운영 매뉴얼","공공기관 전체 문서",List.of(n1))),
            List.of(new CompanyFact("fact-1","PROFILE_ITEM","certifications",Map.of("certType","ISO_27001"),"ISO 27001 보유","G2B_VENDOR","PUBLIC_SOURCE_CONFIRMED",
                List.of(company("c3","ISO 27001 인증 보유, 정보보호 관리체계 운영").ref()))),
            evidence,new ClassificationInput.EvidenceSelection(SelectionMethod.RULES,RuleBasedEvidenceSelector.VERSION,20),List.of());
    }
    /** 공식 항목·과업이 없는 seed(기준 0건, AI 합의 11-13): 자격 규칙·회사 근거·카탈로그는 {@link #seed()}와 같다. */
    public static ClassificationInput noCriteriaSeed() {
        var s=seed();
        return new ClassificationInput(s.classificationRequestId(),s.analysisId(),s.inputHash(),s.companyId(),s.dataBasis(),s.applicationContext(),s.fixedVersions(),
            s.criteriaCatalogVersion(),s.classificationPolicyVersion(),s.promptVersion(),s.criteriaCatalog(),s.eligibilityRules(),List.of(),List.of(),s.company(),
            s.allowedEvidence(),s.evidenceSelection(),s.inputCoverage());
    }
    public static AssessmentExecutionManifest manifest() { return manifest(MODEL); }
    public static AssessmentExecutionManifest manifest(String model) {
        return new AssessmentExecutionManifest(new AssessmentExecutionManifest.EvidenceSelection(SelectionMethod.RULES,RuleBasedEvidenceSelector.VERSION,null),
            new ProviderStage("GMS",model,"classification-v1",new a509.sai42.analysis.llm.config.AssessmentPromptRegistry().require("classification-v1").checksum(),"classification-response-v1"),
            new ProviderStage("GMS",model,"scoring-v1",new a509.sai42.analysis.llm.config.AssessmentPromptRegistry().require("scoring-v1").checksum(),"scoring-response-v1"),
            "criteria-catalog-v1","classification-policy-v1","assessment-rubric-v1",new Budget(120_000,20,20,4096),"NONE_V1")
            .withConfiguration(new a509.sai42.analysis.llm.config.AssessmentRubricRegistry(new org.springframework.core.env.StandardEnvironment()).require("assessment-rubric-v1").checksum(),new AssessmentExecutionManifest.ExecutionOptions(null,"json_object"));
    }
    /** RULE_A satisfied, RULE_B not applicable (null value). */
    public static Map<UUID,JudgmentStatus> judgments() { Map<UUID,JudgmentStatus> map=new LinkedHashMap<>(); map.put(RULE_A,JudgmentStatus.SATISFIED); map.put(RULE_B,null); return map; }
    public static Map<String,Object> ref(EvidenceRef ref) {
        Map<String,Object> map=new LinkedHashMap<>(); map.put("domain",ref.domain().name()); map.put("evidenceId",ref.evidenceId().toString());
        map.put("fragmentId",ref.fragmentId()); map.put("textSha256",ref.textSha256()); return map;
    }
    public static String json(Object value) { return JSON.writeValueAsString(value); }
    public static JsonNode data(String userPrompt) { return JSON.readTree(userPrompt.substring(userPrompt.indexOf('\n')+1)); }
    /** Builds a well-formed classification answer from the prompt data, mirroring the given server judgments. */
    public static String classificationAnswer(JsonNode input,Map<UUID,JudgmentStatus> judgments) {
        List<Object> gates=new ArrayList<>(),officials=new ArrayList<>(),bonus=new ArrayList<>(),overlap=new ArrayList<>();
        List<Object> companyRefs=new ArrayList<>(); List<String> codes=new ArrayList<>();
        for(JsonNode e:input.path("allowedEvidence")) if("COMPANY".equals(e.path("ref").path("domain").asString())) companyRefs.add(JSON.convertValue(e.path("ref"),Map.class));
        for(JsonNode c:input.path("criteriaCatalog")) codes.add(c.path("code").asString());
        for(JsonNode rule:input.path("eligibilityRules")) {
            UUID id=UUID.fromString(rule.path("ruleId").asString()); JudgmentStatus status=judgments.containsKey(id)?judgments.get(id):JudgmentStatus.SATISFIED;
            Map<String,Object> gate=new LinkedHashMap<>(); gate.put("ruleId",id.toString()); gate.put("candidate",status==null?null:status.name());
            gate.put("notApplicable",status==null); gate.put("reason","fixture"); gate.put("evidence",status==null?List.of():companyRefs.subList(0,Math.min(1,companyRefs.size()))); gates.add(gate);
        }
        for(JsonNode criterion:input.path("officialCriteria")) {
            String id=criterion.path("criterionId").asString();
            officials.add(Map.of("criterionId",id,"criteriaCodes",List.of(codes.get(0)),"evaluable",true,"reason","fixture","companyEvidence",companyRefs.subList(0,Math.min(1,companyRefs.size()))));
            overlap.add(Map.of("criterionCode",codes.get(0),"targetId",id,"targetKind","OFFICIAL","relation","DUPLICATE","overlappingScope","전체","reason","공식 항목과 같음"));
            if(codes.size()>1) overlap.add(Map.of("criterionCode",codes.get(1),"targetId",id,"targetKind","OFFICIAL","relation","DISTINCT","reason","공식 항목에 없음"));
        }
        if(codes.size()>1) bonus.add(Map.of("criterionCode",codes.get(1),"targetScope","운영 교육 범위","distinctReason","공식 평가표에 없는 범위",
            "companyEvidence",companyRefs.subList(0,Math.min(1,companyRefs.size())),"noticeEvidence",List.of()));
        Map<String,Object> answer=new LinkedHashMap<>();
        answer.put("classificationRequestId",input.path("classificationRequestId").asString()); answer.put("inputHash",input.path("inputHash").asString());
        answer.put("classificationPolicyVersion",input.path("classificationPolicyVersion").asString()); answer.put("promptVersion",input.path("promptVersion").asString());
        answer.put("gateCandidates",gates); answer.put("officialMappings",officials); answer.put("bonusCandidates",bonus); answer.put("overlapMap",overlap); answer.put("unresolved",List.of());
        return json(answer);
    }
    /** Scores every planned item with its first allowed evidence; nothing outside the plan. */
    public static String scoringAnswer(JsonNode plan) {
        List<Object> official=new ArrayList<>(),bonus=new ArrayList<>();
        for(JsonNode item:plan.path("officialItems")) official.add(score(item,item.path("maxScore").decimalValue()));
        for(JsonNode item:plan.path("bonusItems")) bonus.add(score(item,item.path("cap").decimalValue()));
        Map<String,Object> answer=new LinkedHashMap<>();
        answer.put("scoringRequestId",plan.path("scoringRequestId").asString()); answer.put("planHash",plan.path("planHash").asString());
        answer.put("officialScores",official); answer.put("bonusScores",bonus); answer.put("inputLimitations",List.of("fixture"));
        return json(answer);
    }
    private static Map<String,Object> score(JsonNode item,BigDecimal upper) {
        Map<String,Object> score=new LinkedHashMap<>(); score.put("itemRef",item.path("itemRef").asString()); score.put("status","EVALUATED");
        score.put("score",upper.min(new BigDecimal("3.5"))); score.put("reason","fixture");
        List<Object> refs=new ArrayList<>(); JsonNode first=item.path("allowedEvidence").path(0).path("ref"); if(!first.isMissingNode()) refs.add(JSON.convertValue(first,Map.class));
        score.put("evidence",refs); return score;
    }
    /** Replies per stage; by default derives a valid answer from the prompt, optionally overridden per stage. */
    public static final class ScriptedGateway implements ChatCompletionGateway {
        public final List<ChatRequest> calls=new ArrayList<>(); private final Map<UUID,JudgmentStatus> judgments; private final String model;
        public final Map<AssessmentFailure.Stage,Function<ChatRequest,Completion>> overrides=new EnumMap<>(AssessmentFailure.Stage.class);
        public ScriptedGateway(Map<UUID,JudgmentStatus> judgments) { this(judgments,MODEL); }
        public ScriptedGateway(Map<UUID,JudgmentStatus> judgments,String model) { this.judgments=judgments; this.model=model; }
        @Override public Completion complete(ChatRequest request) {
            calls.add(request);
            var override=overrides.get(request.stage()); if(override!=null) return override.apply(request);
            JsonNode data=data(request.userPrompt());
            String text=request.stage()==AssessmentFailure.Stage.CLASSIFICATION?classificationAnswer(data,judgments):scoringAnswer(data);
            return completion(request,text,model);
        }
        public static Completion completion(ChatRequest request,String text,String model) {
            return new Completion(text,"stop",model,100,50,RequestHasher.sha256(request.userPrompt()),"req-"+request.requestId());
        }
    }
    public static final class InMemoryPlans implements ScoringPlanRepository {
        public final List<ScoringPlan> saved=new ArrayList<>();
        @Override public void save(ScoringPlan plan) { saved.add(plan); }
        @Override public Optional<ScoringPlan> findReusable(UUID analysisId,String inputHash,String manifestChecksum) {
            return saved.stream().filter(p->p.analysisId().equals(analysisId) && p.inputHash().equals(inputHash) && p.manifestChecksum().equals(manifestChecksum)).findFirst();
        }
    }
    public static final class InMemoryExecutions implements AssessmentExecutionRepository {
        public final List<ExecutionRecord> records=new ArrayList<>();
        @Override public void record(ExecutionRecord record) { records.add(record); }
        public List<Status> statuses(AssessmentFailure.Stage stage) { return records.stream().filter(r->r.stage()==stage).map(ExecutionRecord::status).toList(); }
    }
    public static final class InMemoryArtifacts implements AssessmentArtifactStore {
        public final List<Artifact> stored=new ArrayList<>();
        @Override public ArtifactRef store(Artifact artifact) { stored.add(artifact); return new ArtifactRef("artifact-"+stored.size()); }
    }
    public static AssessmentRubricRegistry rubrics() { return new AssessmentRubricRegistry(new MockEnvironment()); }
    public static LlmAssessmentService service(ChatCompletionGateway gateway,InMemoryPlans plans,InMemoryExecutions executions,InMemoryArtifacts artifacts) {
        var prompts=new AssessmentPromptRegistry(); var rubrics=rubrics(); var settings=new LlmProviderSettings("GMS",MODEL,4096,120_000);
        return new LlmAssessmentService(new RuleBasedEvidenceSelector(),
            new LlmClassificationProvider(gateway,new ClassificationPromptFactory(prompts),new ClassificationResponseParser(),settings),
            new ClassificationResponseValidator(),new ScoringPlanFactory(rubrics),new ScoringPlanValidator(),
            new LlmScoringProvider(gateway,new AssessmentPromptFactory(prompts,rubrics),new AssessmentResponseParser(),settings),
            new AssessmentResponseValidator(),rubrics,plans,executions,artifacts,Clock.fixed(Instant.parse("2026-11-02T09:00:00Z"),ZoneOffset.UTC));
    }
    // ---- 정성 비율 채점(scoring-qualitative-ratio-v1, 11-12) ----

    /** 정성 비율 시험 공고의 정성 잎 세 개(AI 표본 scenario.json과 같은 배점 20·10·10)와 가격 잎(60). */
    public static final UUID RATIO_A=UUID.randomUUID(),RATIO_B=UUID.randomUUID(),RATIO_C=UUID.randomUUID(),RATIO_PRICE=UUID.randomUUID();
    /** 전체 잎이 정성 + PRICE인 공고(합계 100). method 인자로 한 잎의 방식을 바꿔 혼합 공고를 만든다. */
    public static ClassificationInput ratioSeed(String methodOfA) {
        var base=seed(); EvidenceRef n1=notice("n1","최근 3년 이내 유사 사업 수행 실적 3억원 이상").ref();
        var official=List.of(new OfficialCriterion(RATIO_A,null,"운영 대응 경험",new BigDecimal("20"),null,methodOfA,List.of(n1)),
            new OfficialCriterion(RATIO_B,null,"접근성 대응 경험",new BigDecimal("10"),null,"QUALITATIVE",List.of(n1)),
            new OfficialCriterion(RATIO_C,null,"다국어 운영 경험",new BigDecimal("10"),null,"QUALITATIVE",List.of(n1)),
            new OfficialCriterion(RATIO_PRICE,null,"입찰 가격",new BigDecimal("60"),"점","PRICE",List.of()));
        return new ClassificationInput(base.classificationRequestId(),base.analysisId(),base.inputHash(),base.companyId(),base.dataBasis(),base.applicationContext(),
            base.fixedVersions(),base.criteriaCatalogVersion(),base.classificationPolicyVersion(),base.promptVersion(),base.criteriaCatalog(),base.eligibilityRules(),
            official,base.tasks(),base.company(),base.allowedEvidence(),base.evidenceSelection(),base.inputCoverage());
    }
    /** 운영 조립기와 같은 정책: QUANTITATIVE·PRICE → 정량, 그 밖 → 정성(최저점 없음). */
    public static OfficialScoringPolicy policy(ClassificationInput seed) {
        Map<UUID,OfficialScoringPolicy.Criterion> criteria=new LinkedHashMap<>();
        for(var c:seed.officialCriteria()) criteria.put(c.criterionId(),new OfficialScoringPolicy.Criterion(
            "QUANTITATIVE".equals(c.method()) || "PRICE".equals(c.method())?OfficialScoringPolicy.Kind.QUANTITATIVE:OfficialScoringPolicy.Kind.QUALITATIVE,null));
        return new OfficialScoringPolicy(criteria);
    }
    /** 비율 단계까지 고정한 실행 구성(운영 ThreeStageManifestFactory와 같은 모양). */
    public static AssessmentExecutionManifest ratioManifest() {
        var prompt=new AssessmentPromptRegistry().require(QualitativeRatioContract.PROMPT_VERSION);
        return manifest().withQualitativeRatio(new QualitativeRatio(new ProviderStage("GMS",MODEL,prompt.name(),prompt.checksum(),prompt.responseSchemaVersion()),
            QualitativeRatioContract.RUBRIC_VERSION,rubrics().require(QualitativeRatioContract.RUBRIC_VERSION).checksum()));
    }
    public static LlmAssessmentService ratioService(ChatCompletionGateway gateway,InMemoryPlans plans,InMemoryExecutions executions,InMemoryArtifacts artifacts) {
        var prompts=new AssessmentPromptRegistry(); var rubrics=rubrics(); var settings=new LlmProviderSettings("GMS",MODEL,4096,120_000);
        return new LlmAssessmentService(new RuleBasedEvidenceSelector(),
            new LlmClassificationProvider(gateway,new ClassificationPromptFactory(prompts),new ClassificationResponseParser(),settings),
            new ClassificationResponseValidator(),new ScoringPlanFactory(rubrics),new ScoringPlanValidator(),
            new LlmScoringProvider(gateway,new AssessmentPromptFactory(prompts,rubrics),new AssessmentResponseParser(),settings),
            new QualitativeRatioScoringProvider(gateway,prompts,settings),
            new AssessmentResponseValidator(),rubrics,plans,executions,artifacts,Clock.fixed(Instant.parse("2026-11-02T09:00:00Z"),ZoneOffset.UTC));
    }
    /**
     * 비율 응답(scoring-qualitative-ratio-response-v1). 항목마다 비율을 정한다: 값이 있으면 첫 허용 회사 근거로 EVALUATED,
     * null(또는 지정 없음)이면 NOT_EVALUABLE(근거 부족). 추천 이유는 null.
     */
    public static String ratioAnswer(JsonNode data,Map<String,Integer> ratios) {
        List<Object> official=new ArrayList<>();
        for(JsonNode item:data.path("officialItems")) {
            Integer ratio=ratios.get(item.path("itemRef").asString());
            Map<String,Object> score=new LinkedHashMap<>(); score.put("itemRef",item.path("itemRef").asString());
            score.put("status",ratio==null?"NOT_EVALUABLE":"EVALUATED"); score.put("ratioPercent",ratio);
            score.put("reasonCode",ratio==null?"COMPANY_EVIDENCE_INSUFFICIENT":"RUBRIC_MATCH");
            score.put("reason",ratio==null?"회사 근거가 부족해 평가할 수 없습니다.":"루브릭 단계에 맞는 근거가 있습니다.");
            score.put("evidence",ratio==null?List.of():List.of(JSON.convertValue(item.path("allowedEvidence").path(0).path("ref"),Map.class)));
            official.add(score);
        }
        Map<String,Object> answer=new LinkedHashMap<>();
        answer.put("schemaVersion",QualitativeRatioContract.RESPONSE_SCHEMA_VERSION); answer.put("promptVersion",QualitativeRatioContract.PROMPT_VERSION);
        answer.put("rubricVersion",QualitativeRatioContract.RUBRIC_VERSION); answer.put("scoringRequestId",data.path("scoringRequestId").asString());
        answer.put("planHash",data.path("planHash").asString()); answer.put("officialScores",official); answer.put("bonusScores",List.of());
        answer.put("inputLimitations",List.of("시험 합성 응답")); answer.put("recommendationSummary",null);
        return json(answer);
    }
    public static LlmAssessmentService.Request request(ClassificationInput seed,AssessmentExecutionManifest manifest) {
        return new LlmAssessmentService.Request(seed,manifest,JudgmentStatus.SATISFIED,judgments(),SCORING_REQUEST);
    }
}
