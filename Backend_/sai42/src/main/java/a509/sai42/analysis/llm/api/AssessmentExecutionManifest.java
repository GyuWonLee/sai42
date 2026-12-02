package a509.sai42.analysis.llm.api;
import java.util.Objects;
/**
 * Per-stage provider, model, prompt and selector configuration fixed at input-fixing time (6.1). The 101 pair
 * model_version/prompt_version cannot hold several stages, so this manifest is kept whole and referenced by checksum.
 * Fixing the configuration does not guarantee identical model output.
 */
public record AssessmentExecutionManifest(EvidenceSelection evidenceSelection,ProviderStage classification,ProviderStage scoring,
                                          String criteriaCatalogVersion,String classificationPolicyVersion,String rubricVersion,
                                          Budget budget,String splitPolicy,String upstreamChecksum,String rubricChecksum,ExecutionOptions options,
                                          @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                                          QualitativeRatio qualitativeRatio) {
    /**
     * 정성 비율 채점 구성(AI 계약 scoring-qualitative-ratio-v1, 11-12). 입력 고정 때 점수 방식 단계와 함께 고정한다. 분기 선택(PRICE 외 정량 잎 없음)은
     * 추출 뒤 봉인된 공식 기준으로 하므로, 분석이 어느 쪽으로 가든 쓸 수 있는 프롬프트·루브릭이 고정 때 이미 정해져 있어야 한다.
     * 없으면(이전 구성) 비율 분기를 쓰지 않는다. null이면 정규 JSON에 칸이 생기지 않아 이전 구성의 체크섬은 그대로다.
     * @param scoring        비율 채점 프롬프트 단계(프롬프트 이름·체크섬·응답 스키마 버전, 공급자·모델은 점수 방식 단계와 같음)
     * @param rubricVersion  비율 루브릭 버전(모델 요청의 rubricVersion)
     * @param rubricChecksum 그 루브릭 파일의 체크섬
     */
    public record QualitativeRatio(ProviderStage scoring,String rubricVersion,String rubricChecksum) {
        public QualitativeRatio { Objects.requireNonNull(scoring); requireText(rubricVersion,"ratio rubricVersion");
            if(!CanonicalHashing.isSha256Hex(rubricChecksum)) throw new IllegalArgumentException("ratio rubricChecksum"); }
    }
    public AssessmentExecutionManifest(EvidenceSelection evidenceSelection,ProviderStage classification,ProviderStage scoring,
        String criteriaCatalogVersion,String classificationPolicyVersion,String rubricVersion,Budget budget,String splitPolicy,String upstreamChecksum,
        String rubricChecksum,ExecutionOptions options) {
        this(evidenceSelection,classification,scoring,criteriaCatalogVersion,classificationPolicyVersion,rubricVersion,budget,splitPolicy,upstreamChecksum,
            rubricChecksum,options,null);
    }
    /** 정성 비율 채점 구성을 함께 고정한 구성. */
    public AssessmentExecutionManifest withQualitativeRatio(QualitativeRatio ratio) {
        return new AssessmentExecutionManifest(evidenceSelection,classification,scoring,criteriaCatalogVersion,classificationPolicyVersion,
            rubricVersion,budget,splitPolicy,upstreamChecksum,rubricChecksum,options,Objects.requireNonNull(ratio));
    }
    /** Legacy manifests remain readable, but cannot execute until the full configuration is fixed. */
    public AssessmentExecutionManifest(EvidenceSelection evidenceSelection,ProviderStage classification,ProviderStage scoring,
        String criteriaCatalogVersion,String classificationPolicyVersion,String rubricVersion,Budget budget,String splitPolicy,String upstreamChecksum) {
        this(evidenceSelection,classification,scoring,criteriaCatalogVersion,classificationPolicyVersion,rubricVersion,budget,splitPolicy,upstreamChecksum,null,null);
    }
    /**
     * @param temperature 보내는 temperature. 실 GMS(gpt-6.1-sol)가 {@code temperature:0}을 HTTP 400으로 거절해(11-10 AI 실측)
     *                    보내지 않고 공급자 기본값을 쓴다. 그래서 null(보내지 않음)만 허용한다.
     */
    public record ExecutionOptions(Integer temperature,String responseFormat) {
        public ExecutionOptions {
            if(temperature!=null || !"json_object".equals(responseFormat)) throw new IllegalArgumentException("Unsupported execution options");
        }
    }
    public AssessmentExecutionManifest withConfiguration(String rubricChecksum,ExecutionOptions options) {
        if(!CanonicalHashing.isSha256Hex(rubricChecksum)) throw new IllegalArgumentException("rubricChecksum");
        return new AssessmentExecutionManifest(evidenceSelection,classification,scoring,criteriaCatalogVersion,classificationPolicyVersion,
            rubricVersion,budget,splitPolicy,upstreamChecksum,rubricChecksum,Objects.requireNonNull(options),qualitativeRatio);
    }
    public AssessmentExecutionManifest(EvidenceSelection evidenceSelection,ProviderStage classification,ProviderStage scoring,
        String criteriaCatalogVersion,String classificationPolicyVersion,String rubricVersion,Budget budget,String splitPolicy) {
        this(evidenceSelection,classification,scoring,criteriaCatalogVersion,classificationPolicyVersion,rubricVersion,budget,splitPolicy,null);
    }
    public AssessmentExecutionManifest withUpstream(String checksum) {
        if(!CanonicalHashing.isSha256Hex(checksum)) throw new IllegalArgumentException("Upstream checksum");
        return new AssessmentExecutionManifest(evidenceSelection,classification,scoring,criteriaCatalogVersion,classificationPolicyVersion,rubricVersion,budget,splitPolicy,checksum,rubricChecksum,options,qualitativeRatio);
    }
    public enum SelectionMethod { RULES, RERANK }
    public record EvidenceSelection(SelectionMethod method,String selectorVersion,String scorer) {
        public EvidenceSelection { Objects.requireNonNull(method); requireText(selectorVersion,"selectorVersion");
            if((method==SelectionMethod.RERANK)!=(scorer!=null)) throw new IllegalArgumentException("scorer is required exactly for RERANK"); }
    }
    public record ProviderStage(String provider,String modelVersion,String promptVersion,String promptChecksum,String responseSchemaVersion) {
        public ProviderStage { requireText(provider,"provider"); requireText(modelVersion,"modelVersion"); requireText(promptVersion,"promptVersion");
            requireText(responseSchemaVersion,"responseSchemaVersion");
            if(!CanonicalHashing.isSha256Hex(promptChecksum)) throw new IllegalArgumentException("promptChecksum must be sha256 hex"); }
    }
    public record Budget(int maxRequestChars,int maxQueries,int maxCandidatesPerQuery,int maxOutputTokens) {
        public Budget { if(maxRequestChars<=0 || maxQueries<=0 || maxCandidatesPerQuery<=0 || maxOutputTokens<=0) throw new IllegalArgumentException("Budget values must be positive"); }
    }
    public AssessmentExecutionManifest {
        Objects.requireNonNull(evidenceSelection); Objects.requireNonNull(classification); Objects.requireNonNull(scoring); Objects.requireNonNull(budget);
        if(upstreamChecksum!=null && !CanonicalHashing.isSha256Hex(upstreamChecksum)) throw new IllegalArgumentException("upstreamChecksum");
        requireText(criteriaCatalogVersion,"criteriaCatalogVersion"); requireText(classificationPolicyVersion,"classificationPolicyVersion");
        requireText(rubricVersion,"rubricVersion"); requireText(splitPolicy,"splitPolicy");
    }
    public String checksum() { return CanonicalHashing.sha256(this); }
    static void requireText(String value,String name) { if(value==null || value.isBlank()) throw new IllegalArgumentException(name+" required"); }
}
