package a509.sai42.analysis.llm.application;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import a509.sai42.analysis.llm.api.ClassificationInput;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 3단계 회사 근거에 붙이는 실적 요약(scoring-v6, 11-16). 2단계 고정 회사 투영(assessmentCompany)의 실적 기록에서
 * 근거 ID(056) → 그 근거가 속한 실적의 제목·기관·기간·금액·연구 목표/요약/키워드를 만든다.
 * <ul>
 *   <li>근거 문구(해시로 고정된 canonicalText)는 바꾸지 않고, 채점 요청의 근거 항목 옆 칸(record)으로만 싣는다.</li>
 *   <li>한 근거가 여러 실적에 걸리면(같은 근거 ID) 처음 나온 실적을 쓴다. 투영을 읽을 수 없으면 빈 색인이다.</li>
 *   <li>연구 정보(research)는 NTIS 과제만 있다(원천에서 약 200자 뒤 잘림, 잘림 여부 칸 포함).</li>
 * </ul>
 */
public final class EvidenceRecordIndex {

    static final String PROJECTION_FIELD = "assessmentCompany";
    private static final JsonMapper JSON = new JsonMapper();
    private static final List<String> RECORD_KEYS = List.of("type", "title", "agencyName", "startDate", "endDate",
        "amount", "amountScope", "verificationStatus", "completionStatus", "completedDate");

    private EvidenceRecordIndex() {}

    /** @return 근거 ID → 실적 요약(정렬된 키). 실적이 없거나 투영을 읽을 수 없으면 빈 지도 */
    public static Map<UUID, Map<String, Object>> from(ClassificationInput input) {
        Map<UUID, Map<String, Object>> index = new TreeMap<>();
        for (var fact : input.company()) {
            if (!PROJECTION_FIELD.equals(fact.field()) || fact.valueText() == null) continue;
            JsonNode root;
            try { root = JSON.readTree(fact.valueText()); } catch (RuntimeException e) { continue; }
            for (JsonNode record : root.path("records")) {
                Map<String, Object> summary = summary(record);
                for (JsonNode id : record.path("evidenceIds")) {
                    try { index.putIfAbsent(UUID.fromString(id.asString()), summary); } catch (IllegalArgumentException ignored) { }
                }
            }
        }
        return Collections.unmodifiableMap(index);
    }

    private static Map<String, Object> summary(JsonNode record) {
        Map<String, Object> summary = new TreeMap<>();
        for (String key : RECORD_KEYS) {
            JsonNode value = record.path(key);
            if (value.isMissingNode() || value.isNull()) continue;
            summary.put(key, value.isNumber() ? value.numberValue() : value.asString());
        }
        JsonNode research = record.path("research");
        if (research.isObject()) {
            Map<String, Object> details = new TreeMap<>();
            putText(details, "goal", research.path("goal"));
            details.put("goalTruncated", research.path("goalTruncated").asBoolean(false));
            putText(details, "summary", research.path("summary"));
            details.put("summaryTruncated", research.path("summaryTruncated").asBoolean(false));
            List<String> keywords = new ArrayList<>();
            research.path("keywords").forEach(k -> { if (k.isString()) keywords.add(k.asString()); });
            details.put("keywords", keywords);
            summary.put("research", details);
        }
        return Collections.unmodifiableMap(summary);
    }

    private static void putText(Map<String, Object> target, String key, JsonNode value) {
        if (value.isString() && !value.asString().isBlank()) target.put(key, value.asString());
    }
}
