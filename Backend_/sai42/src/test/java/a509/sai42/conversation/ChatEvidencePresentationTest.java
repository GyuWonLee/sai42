package a509.sai42.conversation;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import tools.jackson.databind.json.JsonMapper;

class ChatEvidencePresentationTest {
    final JsonMapper json=new JsonMapper();
    Map<String,Object> source(String text,String type) {
        return Map.of("evidenceId","performance-summary:synthetic","documentId","same-document","version","same-version",
            "text",text,"sourceType",type,"title","기업 근거","location",Map.of("section","조회 상태"));
    }
    String quote(String raw) {return (String)ChatEvidencePresentation.evidence(source(raw,"COMPANY_PROFILE"),json).get("text");}
    @Test void summary_hides_internal_collection_details_and_preserves_completion_caution() {
        String raw="{\"kind\":\"PERFORMANCE_SUMMARY\",\"status\":\"AVAILABLE\",\"readableRecordCounts\":{\"NTIS_PROJECT\":5},\"hasOmittedRecords\":true,\"sourceCoverage\":[{\"source\":\"NTIS_PROJECT\",\"state\":\"FAILED\"}]}";
        var original=source(raw,"COMPANY_PROFILE");var display=ChatEvidencePresentation.evidence(original,json);
        String text=(String)display.get("text");assertFalse(text.contains("조회 가능한 실적"));
        assertFalse(text.contains("실패"));assertFalse(text.contains("NTIS_PROJECT"));assertTrue(text.contains("수행 완료나 공고별 자격 충족을 뜻하지 않습니다"));
        assertFalse(text.contains("PERFORMANCE_SUMMARY"));assertFalse(text.contains("{"));assertEquals(text,display.get("quote"));
        for(String field:List.of("evidenceId","documentId","version","sourceType","location"))assertEquals(original.get(field),display.get(field));
        assertEquals(raw,original.get("text"));
    }
    @Test void unavailable_is_not_zero() {
        assertTrue(quote("{\"kind\":\"PERFORMANCE_SUMMARY\",\"status\":\"NOT_READY\"}").contains("0건이라는 뜻은 아닙니다"));
        String empty=quote("{\"kind\":\"PERFORMANCE_SUMMARY\",\"status\":\"AVAILABLE\",\"readableRecordCounts\":{}}");
        assertFalse(empty.contains("0건"));assertFalse(empty.contains("미수집·조회 실패"));
    }
    @Test void record_does_not_invent_completion_or_acceptance() {
        String text=quote("{\"kind\":\"PERFORMANCE_RECORD\",\"title\":\"합성 연구과제\",\"endDate\":\"2025-12-31\",\"completionStatus\":null}");
        assertTrue(text.contains("합성 연구과제"));assertTrue(text.contains("2025-12-31"));assertTrue(text.contains("실제 수행 완료나 공고별 실적 인정을 판단하지 않습니다"));
        assertFalse(text.contains("완료 상태:"));
    }
    @Test void analysis_distinguishes_failure_absence_validity_and_null_score() {
        assertTrue(quote("{\"kind\":\"ANALYSIS_SUMMARY\",\"lookupStatus\":\"UNAVAILABLE\"}").contains("분석 실패로 단정할 수 없습니다"));
        String text=quote("{\"kind\":\"ANALYSIS_SUMMARY\",\"currentValidity\":\"REVIEW_REQUIRED\",\"jobStatus\":\"FAILED\",\"recommendation\":{\"score\":null,\"eligibilityStatus\":\"PARTICIPATION_RESTRICTED\"},\"omittedTaskCount\":2}");
        for(String expected:List.of("재확인 필요","실패","참여 제한","0점을 뜻하지 않습니다","상세가 생략"))assertTrue(text.contains(expected),text);
    }
    @Test void conditions_and_tasks_remain_distinct() {
        String condition=quote("{\"kind\":\"ANALYSIS_CONDITION\",\"currentValidity\":\"CURRENT\",\"condition\":{\"requirement\":\"합성 조건\",\"status\":\"SOURCE_REVIEW_REQUIRED\"}}");
        assertTrue(condition.contains("원문 확인 필요"));assertTrue(condition.contains("합성 조건"));
        String task=quote("{\"kind\":\"ANALYSIS_TASK\",\"taskMatch\":{\"title\":\"합성 과업\",\"relevance\":\"PARTIAL\"}}");
        assertTrue(task.contains("일부 관련"));assertTrue(task.contains("참여 자격 충족과 별개"));
    }
    @Test void base_profile_is_readable_and_unknown_or_nested_json_does_not_leak() {
        assertEquals("직원 수: 65",quote("{\"field\":\"employeeCount\",\"value\":65}"));
        for(String raw:List.of("{broken","[1,2]","{\"kind\":\"UNKNOWN_KIND\",\"internal\":\"opaque\"}","{\"field\":\"licenses\",\"value\":{\"internal\":1}}")) {
            String text=quote(raw);assertFalse(text.contains("{"));assertFalse(text.contains("internal"));assertFalse(text.contains("opaque"));
        }
    }
    @Test void document_json_and_legacy_plain_company_quotes_are_preserved() {
        var document=source("{\"원문\":\"그대로 보존\"}","NOTICE_DOCUMENT");
        assertSame(document,ChatEvidencePresentation.evidence(document,json));
        var company=source("조회 상태 확인","COMPANY_PROFILE");assertSame(company,ChatEvidencePresentation.evidence(company,json));
    }
    @Test void fiscal_scope_is_preserved_and_internal_observation_date_hidden() {
        String revenue=quote("{\"field\":\"annualRevenue\",\"value\":1000,\"scope\":{\"fiscalYear\":2025,\"consolidation\":\"OFS\"}}");
        assertTrue(revenue.contains("회계연도: 2025"));assertTrue(revenue.contains("별도 재무제표"));
        String summary=quote("{\"kind\":\"PERFORMANCE_SUMMARY\",\"status\":\"AVAILABLE\",\"basisAt\":\"2026-11-13T00:50:14Z\"}");
        assertFalse(summary.contains("2026-11-13T00:50:14Z"));
    }
    @Test void projection_is_repeatable_and_does_not_mutate_persisted_result() {
        var original=Map.<String,Object>of("text","답변","evidence",List.of(source("{\"field\":\"employeeCount\",\"value\":65}","COMPANY_PROFILE")));
        var display=ChatEvidencePresentation.result(original,json);
        assertEquals(display,ChatEvidencePresentation.result(display,json));assertTrue(original.toString().contains("employeeCount"));
    }
    @Test void successful_analysis_and_collection_use_different_labels() {
        String analysis=quote("{\"kind\":\"ANALYSIS_SUMMARY\",\"jobStatus\":\"SUCCEEDED\"}");
        assertTrue(analysis.contains("분석 작업: 완료"));assertFalse(analysis.contains("수집 성공"));
        String collection=quote("{\"kind\":\"PERFORMANCE_SUMMARY\",\"status\":\"AVAILABLE\",\"sourceCoverage\":[{\"source\":\"NTIS_PROJECT\",\"state\":\"SUCCEEDED\"}]}");
        assertFalse(collection.contains("수집 성공"));
    }
    @Test void known_sources_collection_completion_and_cancellation_are_readable() {
        String collection=quote("{\"kind\":\"PERFORMANCE_SUMMARY\",\"status\":\"AVAILABLE\",\"sourceCoverage\":[{\"source\":\"G2B_AWARD\",\"state\":\"NOT_APPLICABLE\"}]}");
        assertFalse(collection.contains("나라장터 낙찰"));
        for(var source:Map.of("G2B_AWARD","나라장터 낙찰","G2B_CONTRACT","나라장터 계약","USER_SUPPLEMENT","사용자 보완자료").entrySet())
            for(var status:Map.of("IN_PROGRESS","진행 중","COMPLETED","완료","STOPPED","중단").entrySet()) {
                String text=quote(json.writeValueAsString(Map.of("kind","PERFORMANCE_RECORD","sourceType",source.getKey(),"completionStatus",status.getKey())));
                assertTrue(text.contains("출처: "+source.getValue()));assertTrue(text.contains("완료 상태: "+status.getValue()));
            }
        assertTrue(quote("{\"kind\":\"ANALYSIS_SUMMARY\",\"jobStatus\":\"CANCELLED\"}").contains("분석 작업: 취소"));
    }
    @Test void license_and_certificate_objects_show_names_without_dumping_details() {
        for(String field:List.of("licenses","certifications")) {
            String text=quote(json.writeValueAsString(Map.of("field",field,"value",List.of(
                Map.of("name","합성 이름","internal","must-stay-hidden","validUntil","2030-01-01"),
                Map.of("certificationName","ISO 9001"),Map.of("licenseName","합성 면허")))));
            for(String name:List.of("합성 이름","ISO 9001","합성 면허"))assertTrue(text.contains(name));
            assertFalse(text.contains("must-stay-hidden"));assertFalse(text.contains("2030-01-01"));assertFalse(text.contains("{"));
            assertTrue(text.contains("이름만"));
        }
        assertTrue(quote("{\"field\":\"certifications\",\"value\":{\"name\":\"벤처기업 확인\"}}").contains("벤처기업 확인"));
    }
    @Test void unnamed_or_nested_objects_do_not_become_names_and_other_fields_keep_their_policy() {
        String text=quote("{\"field\":\"licenses\",\"value\":[{\"name\":{\"private\":\"hidden\"}},{\"internal\":\"hidden\"}]}");
        assertFalse(text.contains("hidden"));assertTrue(text.contains("상세 내용은"));
        String unrelated=quote("{\"field\":\"annualRevenue\",\"value\":{\"name\":\"must-not-render\"}}");
        assertFalse(unrelated.contains("must-not-render"));
    }
    @Test void result_hides_summary_card_but_preserves_record_ids_and_original() {
        var summary=source(json.writeValueAsString(Map.of("kind","PERFORMANCE_SUMMARY","status","AVAILABLE","basisAt","2026-11-13T00:50:14Z")),"COMPANY_PROFILE");
        var record=new LinkedHashMap<String,Object>(source(json.writeValueAsString(Map.of("kind","PERFORMANCE_RECORD","title","합성 AI 영상분석","research",Map.of("summary","합성 영상 판독 연구","keywords",List.of("영상분석")))),"COMPANY_PROFILE"));
        record.put("evidenceId","performance-record:synthetic");
        var original=Map.<String,Object>of("text","답변","evidence",List.of(summary,record));
        var display=ChatEvidencePresentation.result(original,json);
        var rows=(List<?>)display.get("evidence");assertEquals(1,rows.size());
        var shown=(Map<?,?>)rows.getFirst();
        assertEquals("performance-record:synthetic",shown.get("evidenceId"));
        assertTrue(shown.get("text").toString().contains("합성 영상 판독 연구"));
        assertTrue(shown.get("text").toString().contains("영상분석"));
        assertEquals(2,((List<?>)original.get("evidence")).size());
        assertEquals(display,ChatEvidencePresentation.result(display,json));
    }

}
