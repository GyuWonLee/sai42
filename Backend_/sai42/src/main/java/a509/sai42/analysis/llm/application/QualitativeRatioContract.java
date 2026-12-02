package a509.sai42.analysis.llm.application;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import java.util.regex.Pattern;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.common.idempotency.RequestHasher;
import static a509.sai42.analysis.llm.api.ScoringResponse.*;
/**
 * 정성 비율 채점 계약 v1(AI 11-12, {@code ai-lab/notice_ai/qualitative_ratio}). AI 참조 구현 {@code contract.py}의
 * 요청 검사(validate_request)와 응답 해석(parse_response)을 BE3 쪽에서 그대로 따른다.
 * <ul>
 *   <li>요청: 봉인된 계획의 정성 항목만(방식 QUALITATIVE). 항목 루브릭은 {@value #ITEM_RUBRIC_ID}, 가산 항목은 빈 배열.
 *       {@code policy}는 BE3가 전체 잎을 보고 정한 분기 표시다({@link OfficialScoringPolicy#noNonPriceQuantitativeLeaves}).</li>
 *   <li>근거: 공고 근거(NOTICE)와 그 항목의 허용 회사 근거(COMPANY). {@code textSha256}은 보내는 text의 UTF-8 SHA-256이다.
 *       회사 근거의 {@code evidenceStatus}는 BE3 가용성 정보로만 정한다({@link #evidenceStatus}).</li>
 *   <li>응답: 점수 없이 {@code ratioPercent}만 받는다. 배점 × 비율 ÷ 100을 BE3가 계산한다({@link #points}).</li>
 *   <li>JSON·스키마 위반은 MALFORMED, 식별자·항목·근거 대응 위반은 VALIDATION 실패다. 어느 쪽도 평가 불가나 0점으로 바꾸지 않는다.</li>
 * </ul>
 * JSON Schema 원문은 소비자 검증 기준이며 공급자 옵션으로 보내지 않는다(응답 형식은 실행 구성의 json_object 그대로).
 */
public final class QualitativeRatioContract {
    public static final String PROMPT_VERSION="scoring-qualitative-ratio-v1";
    public static final String RUBRIC_VERSION="assessment-qualitative-ratio-v1";
    public static final String ITEM_RUBRIC_ID="official-qualitative-ratio-v1";
    public static final String REQUEST_SCHEMA_VERSION="scoring-qualitative-ratio-request-v1";
    public static final String RESPONSE_SCHEMA_VERSION="scoring-qualitative-ratio-response-v1";
    public static final String POLICY="NO_NON_PRICE_QUANTITATIVE_LEAVES";
    static final String DATA_PREFIX="### DATA\n";
    /** 요청·응답 스키마의 문자열·배열 상한. */
    static final int MAX_TEXT=4000, MAX_EVIDENCE=100, MAX_ITEMS=500, MAX_SUMMARY_TEXT=80, MAX_SUMMARY_EVIDENCE=3;
    static final Set<Integer> RATIOS=Set.of(0,25,50,75,100);
    public enum EvidenceStatus { USABLE, INSUFFICIENT, AMBIGUOUS, CONFLICT }
    public enum ReasonCode { RUBRIC_MATCH, COMPANY_EVIDENCE_INSUFFICIENT, NOTICE_CRITERION_AMBIGUOUS, EVIDENCE_AMBIGUOUS, EVIDENCE_CONFLICT }
    private static final Pattern NON_SPACE=Pattern.compile("\\S",Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern SHA256=Pattern.compile("^[0-9a-f]{64}$");
    private static final Pattern UUID_TEXT=Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    /** 중복 키·뒤따르는 토큰·NaN을 거절하고, 소수는 정확한 값으로 읽는다(75.0은 정수 비율로 받지 않는다). */
    private static final JsonMapper STRICT=JsonMapper.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .build();
    private QualitativeRatioContract() {}

    // ---- 요청 ----

    /**
     * 모델 요청 DATA(scoring-qualitative-ratio-request-v1). 계약을 어기는 요청(공고 근거 없음, 글자 수·개수 초과, 회사 외 허용 근거 등)은
     * 보내기 전에 VALIDATION으로 끝낸다. 잘라 보내거나 항목을 빼지 않는다.
     */
    public static Map<String,Object> request(ScoringProvider.ScoringRequest request) {
        if(!request.qualitativeRatio()) throw invalid("Not a qualitative ratio scoring request");
        var plan=request.plan();
        Map<UUID,ClassificationInput.OfficialCriterion> context=new HashMap<>(); request.officialContext().forEach(c->context.put(c.criterionId(),c));
        List<Map<String,Object>> official=new ArrayList<>();
        for(var item:request.modelOfficialItems()) {
            var fixed=context.get(item.criterionId());
            if(fixed==null) throw invalid("RATIO_REQUEST_CONTRACT: official context missing for "+item.criterionId());
            List<Map<String,Object>> notice=new ArrayList<>(),allowed=new ArrayList<>();
            for(var ref:fixed.noticeEvidence()) {
                if(ref.domain()!=EvidenceDomain.NOTICE) throw invalid("RATIO_REQUEST_CONTRACT: notice evidence outside the notice domain");
                notice.add(evidence(ref,request,null));
            }
            for(var ref:item.allowedEvidence()) {
                if(ref.domain()!=EvidenceDomain.COMPANY) throw invalid("RATIO_REQUEST_CONTRACT: allowed evidence must be company evidence");
                allowed.add(evidence(ref,request,evidenceStatus(request.evidenceTexts().get(ref))));
            }
            Map<String,Object> entry=new LinkedHashMap<>();
            entry.put("itemRef",item.criterionId().toString()); entry.put("maxScore",item.maxScore()); entry.put("method","QUALITATIVE");
            entry.put("rubricId",ITEM_RUBRIC_ID); entry.put("title",fixed.title()); entry.put("unit",fixed.unit());
            entry.put("noticeEvidence",notice); entry.put("allowedEvidence",allowed);
            official.add(entry);
        }
        Map<String,Object> data=new LinkedHashMap<>();
        data.put("schemaVersion",REQUEST_SCHEMA_VERSION); data.put("promptVersion",PROMPT_VERSION); data.put("rubricVersion",RUBRIC_VERSION);
        data.put("policy",POLICY); data.put("scoringRequestId",request.scoringRequestId().toString()); data.put("planId",plan.planId().toString());
        data.put("planHash",plan.planHash()); data.put("officialItems",official); data.put("bonusItems",List.of());
        validateRequest(STRICT.valueToTree(data));
        return data;
    }

    /**
     * 회사 근거 가용성(서버 값). 요청에 실리는 회사 근거는 BE1 가용성 조회({@code findEvidenceAvailability})가 사용 가능이라 했고
     * 고정 본문 해시까지 확인한 056 근거뿐이다({@code CompanyAnalysisInputAssembler}). 그 집합에 있으면 USABLE이다.
     * BE3에는 아직 근거별 부족·모호·충돌 판정 출처가 없어 다른 값을 만들지 않는다. 집합에 없는 근거는 USABLE로 채우지 않고 요청을 거절한다.
     */
    static EvidenceStatus evidenceStatus(AllowedEvidence allowed) {
        if(allowed==null || allowed.ref().domain()!=EvidenceDomain.COMPANY) throw invalid("RATIO_REQUEST_CONTRACT: company evidence availability unknown");
        return EvidenceStatus.USABLE;
    }

    private static Map<String,Object> evidence(EvidenceRef ref,ScoringProvider.ScoringRequest request,EvidenceStatus status) {
        var allowed=request.evidenceTexts().get(ref);
        if(allowed==null) throw invalid("Plan evidence has no transmitted text");
        Map<String,Object> refNode=new LinkedHashMap<>();
        refNode.put("domain",ref.domain().name()); refNode.put("evidenceId",ref.evidenceId().toString());
        refNode.put("fragmentId",ref.fragmentId()); refNode.put("textSha256",ref.textSha256());
        Map<String,Object> out=new LinkedHashMap<>();
        out.put("ref",refNode); out.put("text",allowed.text()); out.put("sourceType",allowed.sourceType());
        out.put("scope",CanonicalHashing.canonicalJson(allowed.scope()));
        if(status!=null) out.put("evidenceStatus",status.name());
        return out;
    }

    /** contract.py validate_request: 스키마 모양, 항목 중복, 근거 text 해시, 항목 안 근거 중복. */
    static void validateRequest(JsonNode data) {
        try {
            keys(data,"schemaVersion","promptVersion","rubricVersion","policy","scoringRequestId","planId","planHash","officialItems","bonusItems");
            constant(data,"schemaVersion",REQUEST_SCHEMA_VERSION); constant(data,"promptVersion",PROMPT_VERSION);
            constant(data,"rubricVersion",RUBRIC_VERSION); constant(data,"policy",POLICY);
            uuid(data.get("scoringRequestId")); uuid(data.get("planId")); sha(data.get("planHash"));
            var items=array(data.get("officialItems"),1,MAX_ITEMS); array(data.get("bonusItems"),0,0);
            Set<String> ids=new HashSet<>();
            for(JsonNode item:items) {
                keys(item,"itemRef","maxScore","method","rubricId","title","unit","noticeEvidence","allowedEvidence");
                if(!ids.add(uuid(item.get("itemRef")))) throw new IllegalArgumentException("DUPLICATE_ITEM");
                if(!item.get("maxScore").isNumber() || item.get("maxScore").decimalValue().signum()<=0) throw new IllegalArgumentException("maxScore");
                constant(item,"method","QUALITATIVE"); constant(item,"rubricId",ITEM_RUBRIC_ID); text(item.get("title"),MAX_TEXT);
                if(!item.get("unit").isNull() && !item.get("unit").isString()) throw new IllegalArgumentException("unit");
                Set<String> refs=new HashSet<>();
                for(JsonNode e:array(item.get("noticeEvidence"),1,MAX_EVIDENCE)) refs.add(requestEvidence(e,"NOTICE",false));
                var allowed=array(item.get("allowedEvidence"),0,MAX_EVIDENCE);
                for(JsonNode e:allowed) refs.add(requestEvidence(e,"COMPANY",true));
                if(refs.size()!=item.get("noticeEvidence").size()+allowed.size()) throw new IllegalArgumentException("DUPLICATE_EVIDENCE");
            }
        } catch(IllegalArgumentException ex) { throw invalid("RATIO_REQUEST_CONTRACT: "+ex.getMessage()); }
    }

    private static String requestEvidence(JsonNode e,String domain,boolean company) {
        if(company) keys(e,"ref","text","sourceType","scope","evidenceStatus"); else keys(e,"ref","text","sourceType","scope");
        String key=ref(e.get("ref"),domain);
        String body=text(e.get("text"),MAX_TEXT); text(e.get("sourceType"),MAX_TEXT); text(e.get("scope"),MAX_TEXT);
        if(company) EvidenceStatus.valueOf(text(e.get("evidenceStatus"),MAX_TEXT));
        if(!RequestHasher.sha256(body).equals(e.get("ref").get("textSha256").asString())) throw new IllegalArgumentException("EVIDENCE_TEXT_HASH_MISMATCH");
        return key;
    }

    // ---- 응답 ----

    /**
     * contract.py parse_response: 보관된 모델 본문을 이 요청 DATA와 대조해 검증하고, BE3가 배점 × 비율로 점수를 계산한 공통 채점 응답으로 바꾼다.
     * 비율·사유 코드는 원장에 보관된 원문 응답에 남는다. 계산한 점수는 기존 검증기(배점 범위·소수 둘째 자리)와 원장 함수가 다시 확인한다.
     */
    public static ScoringResponse parse(JsonNode request,String raw) {
        validateRequest(request);
        JsonNode root;
        try { root=STRICT.readTree(raw); }
        catch(RuntimeException ex) { throw malformed("Ratio scoring response is not valid JSON"); }
        if(root==null || !root.isObject()) throw malformed("Ratio scoring response must be a JSON object");
        try { checkSchema(root); }
        catch(IllegalArgumentException ex) { throw malformed("Ratio scoring response violates the schema: "+ex.getMessage()); }
        for(String key:List.of("scoringRequestId","planHash"))
            if(!root.get(key).asString().equals(request.get(key).asString())) throw invalid("IDENTITY_MISMATCH");
        Map<String,JsonNode> items=new LinkedHashMap<>();
        for(JsonNode item:request.get("officialItems")) items.put(item.get("itemRef").asString(),item);
        var scores=root.get("officialScores");
        Set<String> scored=new HashSet<>();
        for(JsonNode score:scores) scored.add(score.get("itemRef").asString());
        if(scores.size()!=items.size() || !scored.equals(items.keySet())) throw invalid("ITEM_SET_MISMATCH");
        Set<String> positive=new HashSet<>();
        List<ItemScore> official=new ArrayList<>();
        for(JsonNode score:scores) {
            var item=items.get(score.get("itemRef").asString());
            Map<String,JsonNode> allowed=new HashMap<>();
            for(JsonNode e:item.get("allowedEvidence")) allowed.put(refKey(e.get("ref")),e);
            List<String> cited=new ArrayList<>();
            for(JsonNode ref:score.get("evidence")) cited.add(refKey(ref));
            if(new HashSet<>(cited).size()!=cited.size() || !allowed.keySet().containsAll(cited)) throw invalid("EVIDENCE_OUT_OF_SCOPE_OR_DUPLICATE");
            boolean evaluated="EVALUATED".equals(score.get("status").asString());
            BigDecimal points=null;
            if(evaluated) {
                // 0을 포함한 평가 결과는 그 항목의 사용 가능한 회사 근거를 하나 이상 인용한다(자료 없음은 미충족이 아니다)
                if(cited.isEmpty() || cited.stream().anyMatch(k->!EvidenceStatus.USABLE.name().equals(allowed.get(k).get("evidenceStatus").asString())))
                    throw invalid("EVALUATED_REQUIRES_USABLE_COMPANY_EVIDENCE");
                int ratio=score.get("ratioPercent").intValue();
                if(ratio>0) positive.addAll(cited);
                points=points(item.get("maxScore").decimalValue(),ratio);
            }
            official.add(new ItemScore(score.get("itemRef").asString(),evaluated?EvaluationStatus.EVALUATED:EvaluationStatus.NOT_EVALUABLE,points,
                score.get("reason").asString(),refs(score.get("evidence"))));
        }
        RecommendationSummary summary=null;
        JsonNode node=root.get("recommendationSummary");
        if(!node.isNull()) {
            List<String> refs=new ArrayList<>();
            for(JsonNode ref:node.get("evidence")) refs.add(refKey(ref));
            if(new HashSet<>(refs).size()!=refs.size() || !positive.containsAll(refs)) throw invalid("SUMMARY_REQUIRES_POSITIVE_ITEM_EVIDENCE");
            summary=new RecommendationSummary(node.get("text").asString(),refs(node.get("evidence")));
        }
        List<String> limitations=new ArrayList<>();
        root.get("inputLimitations").forEach(n->limitations.add(n.asString()));
        return new ScoringResponse(UUID.fromString(root.get("scoringRequestId").asString()),root.get("planHash").asString(),official,List.of(),limitations,summary);
    }

    /** 원장에 보관된 요청 본문(user 메시지)에서 DATA를 다시 읽는다. 보낸 그대로를 응답 검증의 기준으로 쓴다. */
    public static JsonNode requestData(String userPrompt) {
        if(userPrompt==null || !userPrompt.startsWith(DATA_PREFIX)) throw invalid("Ratio scoring request has no DATA block");
        try { return STRICT.readTree(userPrompt.substring(DATA_PREFIX.length())); }
        catch(RuntimeException ex) { throw invalid("Ratio scoring request DATA is not valid JSON"); }
    }

    /**
     * 비율 점수(BE3 계산): 봉인된 배점 × ratioPercent ÷ 100. 서버 고정 소수 규칙(점수는 소수 둘째 자리까지, {@link AssessmentResponseValidator})에
     * 맞춰 둘째 자리에서 반올림(HALF_UP, BE3 집계와 같은 방식)하고 뒤의 0은 떼어 낸다(지수 표기 없음).
     */
    public static BigDecimal points(BigDecimal maxScore,int ratioPercent) {
        if(!RATIOS.contains(ratioPercent)) throw new IllegalArgumentException("ratioPercent");
        BigDecimal value=maxScore.multiply(BigDecimal.valueOf(ratioPercent)).divide(BigDecimal.valueOf(100),2,RoundingMode.HALF_UP).stripTrailingZeros();
        return value.scale()<0?value.setScale(0):value;
    }

    private static void checkSchema(JsonNode root) {
        keys(root,"schemaVersion","promptVersion","rubricVersion","scoringRequestId","planHash","officialScores","bonusScores","inputLimitations","recommendationSummary");
        constant(root,"schemaVersion",RESPONSE_SCHEMA_VERSION); constant(root,"promptVersion",PROMPT_VERSION); constant(root,"rubricVersion",RUBRIC_VERSION);
        uuid(root.get("scoringRequestId")); sha(root.get("planHash"));
        for(JsonNode score:array(root.get("officialScores"),1,MAX_ITEMS)) {
            keys(score,"itemRef","status","ratioPercent","reasonCode","reason","evidence");
            uuid(score.get("itemRef"));
            String status=text(score.get("status"),MAX_TEXT);
            var reason=ReasonCode.valueOf(text(score.get("reasonCode"),MAX_TEXT));
            text(score.get("reason"),MAX_TEXT);
            var evidence=array(score.get("evidence"),0,MAX_EVIDENCE);
            for(JsonNode ref:evidence) ref(ref,"COMPANY");
            JsonNode ratio=score.get("ratioPercent");
            if("EVALUATED".equals(status)) {
                // 정수 토큰만(75.0·불리언 거절): contract.py의 type(x) is int와 같다
                if(!ratio.isIntegralNumber() || !ratio.canConvertToInt() || !RATIOS.contains(ratio.intValue())) throw new IllegalArgumentException("ratioPercent");
                if(reason!=ReasonCode.RUBRIC_MATCH || evidence.isEmpty()) throw new IllegalArgumentException("EVALUATED needs RUBRIC_MATCH and evidence");
            } else if("NOT_EVALUABLE".equals(status)) {
                if(!ratio.isNull() || reason==ReasonCode.RUBRIC_MATCH) throw new IllegalArgumentException("NOT_EVALUABLE needs a null ratio and a limitation reason");
            } else throw new IllegalArgumentException("status");
        }
        array(root.get("bonusScores"),0,0);
        for(JsonNode text:array(root.get("inputLimitations"),0,MAX_EVIDENCE)) text(text,MAX_TEXT);
        JsonNode summary=root.get("recommendationSummary");
        if(!summary.isNull()) {
            keys(summary,"text","evidence");
            text(summary.get("text"),MAX_SUMMARY_TEXT);
            for(JsonNode ref:array(summary.get("evidence"),1,MAX_SUMMARY_EVIDENCE)) ref(ref,"COMPANY");
        }
    }

    /** 닫힌 객체: 정확히 이 키들(추가·누락 모두 거절). */
    private static void keys(JsonNode node,String... expected) {
        if(node==null || !node.isObject()) throw new IllegalArgumentException("object expected");
        Set<String> actual=new HashSet<>(node.propertyNames());
        if(!actual.equals(Set.of(expected))) throw new IllegalArgumentException("keys "+new TreeSet<>(actual));
    }
    private static void constant(JsonNode node,String field,String value) {
        if(!node.get(field).isString() || !value.equals(node.get(field).asString())) throw new IllegalArgumentException(field);
    }
    private static String text(JsonNode node,int max) {
        if(node==null || !node.isString()) throw new IllegalArgumentException("string expected");
        String value=node.asString();
        int length=value.codePointCount(0,value.length());
        if(length<1 || length>max || !NON_SPACE.matcher(value).find()) throw new IllegalArgumentException("string length/content");
        return value;
    }
    private static String uuid(JsonNode node) {
        if(node==null || !node.isString() || !UUID_TEXT.matcher(node.asString()).matches()) throw new IllegalArgumentException("uuid");
        return node.asString();
    }
    private static void sha(JsonNode node) {
        if(node==null || !node.isString() || !SHA256.matcher(node.asString()).matches()) throw new IllegalArgumentException("sha256");
    }
    private static JsonNode array(JsonNode node,int min,int max) {
        if(node==null || !node.isArray() || node.size()<min || node.size()>max) throw new IllegalArgumentException("array size");
        return node;
    }
    /** 근거 참조 모양 검사 후 대조 키(네 칸 그대로). */
    private static String ref(JsonNode ref,String domain) {
        keys(ref,"domain","evidenceId","fragmentId","textSha256");
        constant(ref,"domain",domain); uuid(ref.get("evidenceId")); text(ref.get("fragmentId"),MAX_TEXT); sha(ref.get("textSha256"));
        return refKey(ref);
    }
    private static String refKey(JsonNode ref) {
        return CanonicalHashing.canonicalJson(List.of(ref.get("domain").asString(),ref.get("evidenceId").asString(),
            ref.get("fragmentId").asString(),ref.get("textSha256").asString()));
    }
    private static List<EvidenceRef> refs(JsonNode array) {
        List<EvidenceRef> refs=new ArrayList<>();
        for(JsonNode ref:array) refs.add(new EvidenceRef(EvidenceDomain.valueOf(ref.get("domain").asString()),UUID.fromString(ref.get("evidenceId").asString()),
            ref.get("fragmentId").asString(),ref.get("textSha256").asString()));
        return refs;
    }
    private static AssessmentFailure malformed(String message) { return new AssessmentFailure(AssessmentFailure.Stage.SCORING,AssessmentFailure.Kind.MALFORMED,message); }
    private static AssessmentFailure invalid(String message) { return new AssessmentFailure(AssessmentFailure.Stage.SCORING,AssessmentFailure.Kind.VALIDATION,message); }
}
