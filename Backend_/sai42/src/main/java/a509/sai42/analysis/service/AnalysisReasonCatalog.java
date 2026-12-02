package a509.sai42.analysis.service;

import java.util.Map;

/** API 3.15 approved generic templates. No free-form company facts or action payloads. */
public final class AnalysisReasonCatalog {
    private AnalysisReasonCatalog() {}
    private static final Map<String,String> TEMPLATES=Map.of(
        "ELIGIBILITY_ZERO_CONDITIONS_UNVERIFIED", "참여 자격을 확인하지 못했습니다. 공고 원문에서 자격 조건을 확인해 주십시오.",
        "COMPANY_INFORMATION_INSUFFICIENT", "등록된 실적만으로는 과업과 비교하기 어렵습니다. 관련 실적을 추가하면 다시 확인합니다.",
        "NOTICE_CORE_TASKS_EMPTY", "공고에서 비교할 과업을 찾지 못했습니다. 공고 원문을 확인해 주십시오.",
        "NOTICE_TEXT_AMBIGUOUS", "과업 범위가 분명하지 않아 비교하기 어렵습니다. 공고 원문에서 과업 내용을 확인해 주십시오.",
        "NOTICE_TASK_WEIGHT_UNDETERMINED", "과업별 비중을 알 수 없어 적합도를 계산하지 못했습니다. 공고 원문을 확인해 주십시오.",
        "ANALYSIS_INPUT_REVIEW_REQUIRED", "현재 정보만으로는 결과를 확인하기 어렵습니다.");

    /**
     * 항목별 판정 문구(FE 11-10: 모델이 쓴 문장은 내보내지 않고 정해진 문구만 보여 준다). 판정 상태마다 한 문장이다.
     * 상태 값 자체는 이미 응답에 있으므로 근거 열람 권한과 무관하게 준다.
     */
    private static final Map<String,String> TASK_PHRASES=Map.of(
        "DIRECT", "같은 종류의 수행 실적을 확인했습니다.",
        "PARTIAL", "일부가 겹치는 수행 실적을 확인했습니다.",
        "INDIRECT", "간접적으로 관련된 수행 실적을 확인했습니다.",
        "NO_EVIDENCE", "관련된 수행 실적을 확인하지 못했습니다.");
    private static final Map<String,String> EVALUATION_PHRASES=Map.of(
        "READY", "회사 근거를 확인했습니다.",
        "PREPARATION_REQUIRED", "제안서에서 준비가 필요한 항목입니다.",
        "COMPANY_INFO_REQUIRED", "회사 정보를 보완하면 확인할 수 있습니다.",
        "SOURCE_REVIEW_REQUIRED", "공고 원문 확인이 필요합니다.",
        "NOT_APPLICABLE", "회사 이력과 무관한 항목입니다.",
        "NOT_EVALUATED", "이번 분석에서는 평가하지 않았습니다.");
    /** 승인된 사유 코드의 정해진 문구(정상 비교 불가 사유 등). 모르는 코드는 null. */
    public static String phrase(String code) { return code==null?null:TEMPLATES.get(code); }
    public static String taskPhrase(String relevance) { return relevance==null?null:TASK_PHRASES.get(relevance); }
    public static String evaluationPhrase(String preparationStatus) { return preparationStatus==null?null:EVALUATION_PHRASES.get(preparationStatus); }
    public static boolean allows(String code,String text) {
        return code!=null && text!=null && text.equals(TEMPLATES.get(code));
    }
}
