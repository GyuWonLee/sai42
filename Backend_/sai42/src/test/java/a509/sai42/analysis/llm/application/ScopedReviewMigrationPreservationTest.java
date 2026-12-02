package a509.sai42.analysis.llm.application;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ScopedReviewMigrationPreservationTest {
    String resource(String name)throws Exception {
        try(var in=getClass().getResourceAsStream("/db/migration/"+name)){return new String(java.util.Objects.requireNonNull(in).readAllBytes(),StandardCharsets.UTF_8).replace("\r\n","\n");}
    }
    @Test void existingFinalizerBodyIsUnchangedExceptForTheScopedSourceFlag()throws Exception {
        String old=resource("V202611121600_03__store_be3_noncomparable_and_restricted_task_fit.sql");
        old=old.substring(old.indexOf("CREATE OR REPLACE FUNCTION sp_finalize_analysis("));
        String revised=resource("V202611141100_03__allow_scoped_extraction_review_result.sql");
        revised=revised.substring(revised.indexOf("CREATE OR REPLACE FUNCTION sp_finalize_analysis("));
        int start=revised.indexOf("\n    -- New scoped contract only:");int end=revised.indexOf("    IF a.result_summary_json",start);
        assertTrue(start>0&&end>start);revised=revised.substring(0,start)+"\n"+revised.substring(end);
        assertEquals(old,revised);
    }
    @Test void existingAnalysisGuardChecksRemainIntactAndNewResultKindIsNotAdded()throws Exception {
        String old=resource("V202611140130_03__allow_adopted_input_source_review_result.sql");
        old=old.substring(old.indexOf("CREATE OR REPLACE FUNCTION fn_be3_llm_analysis_guard()"));
        String revised=resource("V202611141100_03__allow_scoped_extraction_review_result.sql");
        revised=revised.substring(revised.indexOf("CREATE OR REPLACE FUNCTION fn_be3_llm_analysis_guard()"));
        revised=revised.substring(0,revised.indexOf("\n-- Preserve all existing finalizer checks"));
        revised=revised.replace("scoped_source_review boolean := false; ","");
        int start=revised.indexOf("            scoped_source_review := COALESCE(");
        int end=revised.indexOf("        IF NEW.model_output_json->>'result_kind'='ELIGIBILITY_ONLY' THEN",start);
        assertTrue(start>0&&end>start);revised=revised.substring(0,start)+revised.substring(end);
        revised=revised.replace(" AND NOT scoped_source_review","");
        assertEquals(old.strip(),revised.strip());
    }
    @Test void adoptedScopedMigrationOnlyAddsTheV2VersionPairs()throws Exception {
        String old=resource("V202611141100_03__allow_scoped_extraction_review_result.sql");
        String revised=resource("V202611141500_03__allow_adopted_scoped_review_result.sql");
        old=old.substring(old.indexOf("CREATE OR REPLACE FUNCTION fn_be3_llm_analysis_guard()"));
        revised=revised.substring(revised.indexOf("CREATE OR REPLACE FUNCTION fn_be3_llm_analysis_guard()"));
        String v6="AND e.manifest_json#>>'{extraction,promptVersion}'='extraction-v6'\n%sAND e.manifest_json#>>'{extraction,responseSchemaVersion}'='extraction-response-v4-scoped'\n";
        String v6New="AND (e.manifest_json#>>'{extraction,promptVersion}',e.manifest_json#>>'{extraction,responseSchemaVersion}') IN\n%s    (('extraction-v6','extraction-response-v4-scoped'),('notice-methods-v2','notice-methods-response-v2-scoped'))\n";
        String v1="AND m.manifest_json#>>'{extraction,promptVersion}'='notice-methods-v1'\n%sAND m.manifest_json#>>'{extraction,responseSchemaVersion}'='notice-methods-response-v1'\n";
        // v1 pair unchanged; v2 additionally requires a fully read call with no source issue (BE3 review P2).
        String v1New=String.join("\n",
            "AND ((m.manifest_json#>>'{extraction,promptVersion}',m.manifest_json#>>'{extraction,responseSchemaVersion}')",
            "%1$s        =('notice-methods-v1','notice-methods-response-v1')",
            "%1$s    -- v2: only a fully read call with no source issue may publish the server-only source review here.",
            "%1$s    OR ((m.manifest_json#>>'{extraction,promptVersion}',m.manifest_json#>>'{extraction,responseSchemaVersion}')",
            "%1$s        =('notice-methods-v2','notice-methods-response-v2-scoped')",
            "%1$s        AND m.validated_result_json->'unresolved'='[]'::jsonb",
            "%1$s        AND jsonb_typeof(m.validated_result_json->'documents')='array'",
            "%1$s        AND jsonb_array_length(m.validated_result_json->'documents')>0",
            "%1$s        AND NOT EXISTS(SELECT FROM jsonb_array_elements(m.validated_result_json->'documents') doc",
            "%1$s            WHERE doc->>'status' IS DISTINCT FROM 'COMPLETE')",
            "%1$s        AND m.validated_result_json#>'{review,issues}'='[]'::jsonb))","");
        String guard=" ".repeat(20),finalizer=" ".repeat(8);
        assertEquals(1,count(revised,v6New.formatted(guard)));assertEquals(1,count(revised,v1New.formatted(guard)));assertEquals(1,count(revised,v6New.formatted(finalizer)));
        revised=revised.replace(v6New.formatted(guard),v6.formatted(guard)).replace(v1New.formatted(guard),v1.formatted(guard)).replace(v6New.formatted(finalizer),v6.formatted(finalizer));
        assertEquals(old,revised);
    }
    @Test void noticeMethodsV3MigrationOnlyAddsTheV3VersionPairs()throws Exception {
        String old=resource("V202611141500_03__allow_adopted_scoped_review_result.sql");
        String revised=resource("V202611161900_03__allow_notice_methods_v3_scoped_review.sql");
        old=old.substring(old.indexOf("CREATE OR REPLACE FUNCTION fn_be3_llm_analysis_guard()"));
        revised=revised.substring(revised.indexOf("CREATE OR REPLACE FUNCTION fn_be3_llm_analysis_guard()"));
        String v2="('notice-methods-v2','notice-methods-response-v2-scoped')",v3="('notice-methods-v3','notice-methods-response-v2-scoped')";
        String inList="(('extraction-v6','extraction-response-v4-scoped'),"+v2+")",inListNew="(('extraction-v6','extraction-response-v4-scoped'),"+v2+","+v3+")";
        String eq="="+v2,eqNew="IN ("+v2+","+v3+")";
        assertEquals(2,count(revised,inListNew));assertEquals(1,count(revised,eqNew));
        assertEquals(old,revised.replace(inListNew,inList).replace(eqNew,eq));
    }
    static int count(String text,String part){int n=0,i=0;while((i=text.indexOf(part,i))>=0){n++;i+=part.length();}return n;}
}
