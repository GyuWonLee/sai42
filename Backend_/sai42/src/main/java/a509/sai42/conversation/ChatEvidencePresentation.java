package a509.sai42.conversation;

import java.util.*;
import tools.jackson.databind.json.JsonMapper;

/** Client-only projection. Model inputs and source snapshots stay byte-for-byte unchanged. */
final class ChatEvidencePresentation {
    private static final String FALLBACK="기업 자료를 참고했습니다. 상세 내용은 회사 정보 또는 공고 분석에서 확인해 주세요.";
    private static final Map<String,String> LABELS=Map.ofEntries(
        Map.entry("companyName","기업명"),Map.entry("companySize","기업 규모"),
        Map.entry("annualRevenue","연 매출"),Map.entry("employeeCount","직원 수"),
        Map.entry("licenses","면허"),Map.entry("certifications","인증"),
        Map.entry("procurementRegistration","조달 등록"),Map.entry("industryCodes","업종 코드"),
        Map.entry("NTIS_PROJECT","NTIS 연구과제"),Map.entry("G2B_AWARD","나라장터 낙찰"),
        Map.entry("G2B_CONTRACT","나라장터 계약"),Map.entry("USER_SUPPLEMENT","사용자 보완자료"),
        Map.entry("NOT_COLLECTED","미수집"),Map.entry("FAILED","실패"),
        Map.entry("PARTIAL","부분 처리"),Map.entry("QUEUED","대기 중"),
        Map.entry("RUNNING","진행 중"),Map.entry("PROCESSING","진행 중"),
        Map.entry("CURRENT","현재 유효"),Map.entry("REVIEW_REQUIRED","재확인 필요"),
        Map.entry("NO_RESULT","게시된 분석 결과 없음"),Map.entry("INVALIDATED","분석 결과 무효화"),
        Map.entry("SATISFIED","충족"),Map.entry("NOT_SATISFIED","미충족"),
        Map.entry("COMPANY_INFO_REQUIRED","회사 정보 보완 필요"),Map.entry("SOURCE_REVIEW_REQUIRED","원문 확인 필요"),
        Map.entry("ACTION_REQUIRED","조치 필요"),Map.entry("PARTICIPATION_RESTRICTED","참여 제한"),
        Map.entry("DIRECT","직접 관련"),Map.entry("PARTIAL_MATCH","일부 관련"),
        Map.entry("INDIRECT","간접 관련"),Map.entry("NO_EVIDENCE","비교 근거 없음"));
    private static final Map<String,String> ANALYSIS_JOB_STATES=Map.of(
        "SUCCEEDED","완료","FAILED","실패","QUEUED","대기 중","NOT_REQUESTED","요청 전",
        "RUNNING","진행 중","PROCESSING","진행 중","CANCELLED","취소");
    private static final Map<String,String> COMPLETION_STATES=Map.of(
        "IN_PROGRESS","진행 중","COMPLETED","완료","STOPPED","중단");

    private ChatEvidencePresentation() {}

    @SuppressWarnings("unchecked")
    static Map<String,Object> result(Map<String,Object> original,JsonMapper json) {
        if(!(original.get("evidence") instanceof List<?> items))return original;
        var result=new LinkedHashMap<>(original);
        result.put("evidence",items.stream().filter(item->!internalSummary(item,json)).map(item->item instanceof Map<?,?> map
            ? evidence((Map<String,Object>)map,json):item).toList());
        return result;
    }

    private static boolean internalSummary(Object item,JsonMapper json) {
        if(!(item instanceof Map<?,?> map) || !"COMPANY_PROFILE".equals(map.get("sourceType")))return false;
        if(Objects.toString(map.get("evidenceId"),"").startsWith("performance-summary:"))return true;
        try {
            return json.readValue(Objects.toString(map.get("text"),""),Object.class) instanceof Map<?,?> data
                && "PERFORMANCE_SUMMARY".equals(data.get("kind"));
        } catch(RuntimeException invalid) {return false;}
    }

    static Map<String,Object> evidence(Map<String,Object> original,JsonMapper json) {
        if(!"COMPANY_PROFILE".equals(original.get("sourceType")))return original;
        String raw=Objects.toString(original.get("text"),"").strip();
        // Legacy plain-text company citations are already readable.
        if(!raw.startsWith("{") && !raw.startsWith("["))return original;
        String quote=FALLBACK;
        try {
            Object parsed=json.readValue(raw,Object.class);
            if(parsed instanceof Map<?,?> data)quote=render(data);
        } catch(RuntimeException invalid) { /* Do not expose malformed internal JSON. */ }
        ChatPolicy.content(quote,6000);
        var display=new LinkedHashMap<>(original);
        display.put("text",quote);display.put("quote",quote);
        if(original.get("title") instanceof String title && LABELS.containsKey(title))display.put("title",LABELS.get(title));
        return display;
    }

    private static String render(Map<?,?> data) {
        List<String> lines=new ArrayList<>();
        switch(Objects.toString(data.get("kind"),"")) {
            case "PERFORMANCE_SUMMARY" -> {
                if(!"AVAILABLE".equals(data.get("status")))return "기업 실적 정보가 아직 준비되지 않았습니다. 실적 0건이라는 뜻은 아닙니다.";
                lines.add("실적 보유 정보이며 수행 완료나 공고별 자격 충족을 뜻하지 않습니다.");
            }
            case "PERFORMANCE_RECORD" -> {
                add(lines,"실적",data.get("title"));add(lines,"출처",data.get("sourceType"));
                if(data.get("research") instanceof Map<?,?> research) {
                    add(lines,"연구 목표",research.get("goal"));add(lines,"연구 요약",research.get("summary"));
                    if(research.get("keywords") instanceof List<?> keywords)
                        add(lines,"키워드",String.join(", ",keywords.stream().filter(String.class::isInstance).map(String.class::cast).toList()));
                }
                add(lines,"시작일",data.get("startDate"));add(lines,"기간 종료일",data.get("endDate"));
                add(lines,"완료 상태",state(COMPLETION_STATES,data.get("completionStatus")));add(lines,"확인된 완료일",data.get("completedDate"));
                lines.add("기간 종료만으로 실제 수행 완료나 공고별 실적 인정을 판단하지 않습니다.");
            }
            case "ANALYSIS_SUMMARY" -> {
                if("UNAVAILABLE".equals(data.get("lookupStatus")))return "공고별 분석 상태를 조회하지 못했습니다. 결과 없음이나 분석 실패로 단정할 수 없습니다.";
                add(lines,"분석 결과 상태",data.get("currentValidity"));add(lines,"분석 작업",state(ANALYSIS_JOB_STATES,data.get("jobStatus")));
                add(lines,"분석 시각",data.get("analyzedAt"));
                if("PUBLIC_ONLY".equals(data.get("dataBasis")))lines.add("공공 출처 기준이며 회사 공유 자료를 반영한 분석이 아닙니다.");
                if(data.get("recommendation") instanceof Map<?,?> recommendation) {
                    add(lines,"참여 자격",recommendation.get("eligibilityStatus"));add(lines,"판정 이유",recommendation.get("reason"));
                    if(recommendation.containsKey("score") && recommendation.get("score")==null)lines.add("평가 점수가 제공되지 않았습니다. 0점을 뜻하지 않습니다.");
                }
                for(String field:List.of("omittedConditionCount","omittedTaskCount"))
                    if(data.get(field) instanceof Number n && n.longValue()>0)lines.add("입력 제한으로 일부 분석 상세가 생략됐습니다.");
            }
            case "ANALYSIS_CONDITION" -> {
                add(lines,"분석 결과 상태",data.get("currentValidity"));
                if(data.get("condition") instanceof Map<?,?> condition) {
                    add(lines,"자격 조건",condition.get("requirement"));
                    if(Boolean.TRUE.equals(condition.get("notApplicable")))lines.add("이 공고에 해당하지 않는 조건입니다.");
                    else add(lines,"판정",condition.get("status"));
                    add(lines,"판정 이유",condition.get("reason"));
                }
            }
            case "ANALYSIS_TASK" -> {
                add(lines,"분석 결과 상태",data.get("currentValidity"));
                if(data.get("taskMatch") instanceof Map<?,?> task) {
                    add(lines,"과업",task.get("title"));
                    if("PARTIAL".equals(task.get("relevance")))lines.add("과업 관련성: 일부 관련");
                    else add(lines,"과업 관련성",task.get("relevance"));
                    add(lines,"비교 이유",task.get("reason"));
                }
                lines.add("과업 관련성은 참여 자격 충족과 별개입니다.");
            }
            default -> {
                String field=Objects.toString(data.get("field"),"");
                if(!LABELS.containsKey(field))return FALLBACK;
                if(Set.of("licenses","certifications").contains(field)) {
                    String names=names(data.get("value"));add(lines,LABELS.get(field),names);
                    if(!names.isBlank() && (data.get("value") instanceof Map<?,?> || data.get("value") instanceof List<?> list && list.stream().anyMatch(v->v instanceof Map<?,?>)))
                        lines.add("확인 가능한 이름만 표시했습니다. 유효기간과 적용 범위는 회사 정보에서 확인해 주세요.");
                } else add(lines,LABELS.get(field),data.get("value"));
                if(data.get("scope") instanceof Map<?,?> scope && !scope.isEmpty()) {
                    add(lines,"회계연도",scope.get("fiscalYear"));
                    if("OFS".equals(scope.get("consolidation")))lines.add("재무 범위: 별도 재무제표");
                    if("CFS".equals(scope.get("consolidation")))lines.add("재무 범위: 연결 재무제표");
                    add(lines,"인증 종류",scope.get("certType"));
                    lines.add("적용 범위가 지정된 항목입니다. 상세 범위는 회사 정보에서 확인해 주세요.");
                }
            }
        }
        String text=String.join("\n",lines);
        return text.isBlank()?FALLBACK:text.substring(0,Math.min(5800,text.length()));
    }

    private static String label(Object value) {return LABELS.getOrDefault(Objects.toString(value,""),scalar(value));}
    private static String state(Map<String,String> labels,Object value) {
        return labels.getOrDefault(Objects.toString(value,""),scalar(value));
    }
    private static String names(Object value) {
        List<?> items=value instanceof List<?> list?list:value==null?List.of():List.of(value);
        return String.join(", ",items.stream().map(item->{
            if(item instanceof Map<?,?> map) {
                for(String key:List.of("name","licenseName","certificationName")) {
                    String name=scalar(map.get(key));if(!name.isBlank())return name;
                }
                return "";
            }
            return scalar(item);
        }).filter(name->!name.isBlank()).distinct().limit(20).toList());
    }
    private static void add(List<String> lines,String name,Object value) {
        String text=value instanceof List<?> list?String.join(", ",list.stream().map(ChatEvidencePresentation::scalar).filter(s->!s.isBlank()).limit(20).toList()):label(value);
        if(!text.isBlank())lines.add(name+": "+text);
    }
    private static String scalar(Object value) {
        if(!(value instanceof String || value instanceof Number || value instanceof Boolean))return "";
        String text=value.toString().strip();
        if(text.startsWith("{")||text.startsWith("["))return "";
        return text.substring(0,Math.min(600,text.length()));
    }
}
