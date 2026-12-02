package a509.sai42.analysis.llm.config;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import a509.sai42.common.idempotency.RequestHasher;
/** Versioned prompt instructions with golden checksums. Editing a prompt requires a new version, like analysis rules. */
@Component
public class AssessmentPromptRegistry {
    public static final String THREE_STAGE_EXTRACTION="extraction-v4";
    public static final String COMPACT_EXTRACTION="extraction-v5";
    public static final String SCOPED_EXTRACTION="extraction-v6";
    private final boolean compactExtraction;
    private final boolean scopedExtraction;
    public static final String THREE_STAGE_CLASSIFICATION="classification-v4";
    public static final String THREE_STAGE_SCORING="scoring-v6";
    /** 원문 추출 모드(스위치 false) 분류 프롬프트. BE2 채택 모드는 계속 classification-v5를 쓴다. */
    public static final String SOURCE_EXTRACTION_CLASSIFICATION="classification-v6";
    public record PromptTemplate(String name,String responseSchemaVersion,String text,String checksum) {}
    private static final Map<String,String> EXPECTED_CHECKSUMS=Map.ofEntries(
        // 원문 추출 모드(11-17): 공고 버전마다 한 번, 첨부 원문에서 평가 항목·자격 규칙·과업·인용을 뽑는다
        Map.entry("notice-extraction-v1","b89c5ed8e803196dfaeca41be21a43e58705e98ddd35c0db777f6e5f0073f244"),
        Map.entry("extraction-v6","b12d6bcd53b6a8afd6031369945ae86145aaffe38fb817a45c89f476ba5621be"),
        // 원문 추출 모드(11-17): v5와 같고 규칙 5만 바꿨다(정성 항목은 관련 회사 근거가 있으면 평가 가능, 채점 방식 문구·묶음 행은 판단에서 뺌)
        Map.entry("classification-v6","30edf1cb7faf4400ddfd7f01280696d5ec081ba0c8ad3984a84011dd3cc299e4"),
        Map.entry("classification-v5","3d7c19418b62a03d5b299e0529665203628873df7ad52d06048593d6391e795b"),
        Map.entry("notice-methods-v3","a2b1cd8c3b6fdd9949d5cd1bc5c1caa43192e95467095f52e9252dbe2bd9ea16"),
        Map.entry("notice-methods-v2","d617aed0cfa22acbbffa13751c3ee0a51ed2dfd18c534c168128482315b2a7c1"),
        Map.entry("notice-methods-v1","45e16bfedb9b50874ca2ed3d3aa7670b8e5b7be2cd47008077d98818314e616e"),
        Map.entry("extraction-v5","83979160f3ef793af9a5231b9658f13ab6dd5cdc984f511542abe80526b0d837"),
        Map.entry("scoring-qualitative-ratio-v1","7c94ecca4ca2640f3ccd1e371ee29d4160f64b344da12117a8f39ab6168870d1"),
        Map.entry("extraction-v4","baa3348a287eed6c8d431ed42a699ed8c6f9f1bc01729b83c53d736bb1445f2e"),
        Map.entry("extraction-v3","5dba5d0b9c7f41a83ffa50444e8585e0878521e00276b222f7d8c6bea782a842"),
        Map.entry("classification-v4","aa392767f21426ced55ce8f6dacfc9cfb271b687ee92cab6ace672cc20820dfe"),
        Map.entry("scoring-v6","ac212491689aa3f3c82b0250459ea225b3f4a824658b3da0fea981fc6aeb0261"),
        Map.entry("scoring-v5","dc9f92cb8fe4ba5a026a9fe88bb71da7cddfd4da482590295f4df4d362632e01"),
        Map.entry("scoring-v4","15b345ed64a94b0faf99b581984c23bcbc903c7af9694e64b5d1fcaaf71645a3"),
        Map.entry("extraction-v2","05f379075f7855e0a539dd42d464fe21113972356c4eaab3b716f2b81645617d"),
        Map.entry("classification-v3","8a82966d3e09e34ad96f251e00a6f041230ee7d059241b8db80d0e8f14bf6067"),
        Map.entry("scoring-v3","876813577cf027315c42456ec27ab75aba405c87ced972ac334b5989ccc929b2"),
        Map.entry("classification-v2","5002c363015979dfc3c3550f6042e4299d27b1a6f3acafb40a1fdb14b6bca1bc"),
        Map.entry("scoring-v2","34372a059a1105278723b8660cec3f9be253a6c2f0b4ae241006c92dc3d4c25a"),
        Map.entry("extraction-v1","54248d49428e244caa1f1d0e8fbba6d127d490497941fbc9144236a08e3c7faf"),
        Map.entry("classification-v1","6715fda5019aaf5168a9bff5e3d0298f34347a8ae91a42811819c311058d270a"),
        Map.entry("scoring-v1","1d9cfc189c2a8b5be945ad45662adbdcd798517108565b67cbca6d248d4c58f7"));
    private static final Map<String,String> SCHEMAS=Map.ofEntries(
        Map.entry("notice-extraction-v1","notice-extraction-response-v1"),
        Map.entry("extraction-v6","extraction-response-v4-scoped"),
        Map.entry("classification-v6","classification-response-v1"),
        Map.entry("classification-v5","classification-response-v1"),
        Map.entry("notice-methods-v3","notice-methods-response-v2-scoped"),
        Map.entry("notice-methods-v2","notice-methods-response-v2-scoped"),
        Map.entry("notice-methods-v1","notice-methods-response-v1"),
        Map.entry("extraction-v5","extraction-response-v3-compact"),
        Map.entry("scoring-qualitative-ratio-v1","scoring-qualitative-ratio-response-v1"),
        Map.entry("extraction-v4","extraction-response-v2"),
        Map.entry("extraction-v3","extraction-response-v1"),
        Map.entry("classification-v4","classification-response-v1"),
        Map.entry("scoring-v6","scoring-response-v2"),
        Map.entry("scoring-v5","scoring-response-v2"),
        Map.entry("scoring-v4","scoring-response-v1"),
        Map.entry("extraction-v2","extraction-response-v1"),
        Map.entry("classification-v3","classification-response-v1"),
        Map.entry("scoring-v3","scoring-response-v1"),
        Map.entry("classification-v2","classification-response-v1"),
        Map.entry("scoring-v2","scoring-response-v1"),
        Map.entry("extraction-v1","extraction-response-v1"),
        Map.entry("classification-v1","classification-response-v1"),
        Map.entry("scoring-v1","scoring-response-v1"));
    private final Map<String,PromptTemplate> templates;
    public AssessmentPromptRegistry() { this(new org.springframework.core.env.StandardEnvironment()); }
    @org.springframework.beans.factory.annotation.Autowired
    public AssessmentPromptRegistry(org.springframework.core.env.Environment environment) {
        scopedExtraction=environment.getProperty("sai42.analysis.llm.extraction.scoped-review-enabled",Boolean.class,false);
        compactExtraction=environment.getProperty("sai42.analysis.llm.extraction.compact-output-enabled",Boolean.class,false);
        var loaded=new LinkedHashMap<String,PromptTemplate>();
        EXPECTED_CHECKSUMS.forEach((name,expected)->{
            try {
                byte[] bytes=new ClassPathResource("analysis-prompts/"+name+".md").getContentAsByteArray();
                loaded.put(name,decode(name,expected,bytes));
            } catch(Exception ex) { throw new IllegalStateException("Cannot load assessment prompt: "+name,ex); }
        });
        templates=Map.copyOf(loaded);
    }
    static PromptTemplate decode(String name,String expected,byte[] bytes) {
        String actual=RequestHasher.sha256(bytes);
        if(!actual.equals(expected)) throw new IllegalStateException("Assessment prompt checksum mismatch: "+name);
        String text=new String(bytes,StandardCharsets.UTF_8);
        if(text.isBlank()) throw new IllegalStateException("Empty prompt: "+name);
        return new PromptTemplate(name,SCHEMAS.get(name),text,actual);
    }
    public PromptTemplate require(String name) {
        PromptTemplate template=name==null?null:templates.get(name);
        if(template==null) throw new IllegalArgumentException("Unknown assessment prompt: "+name);
        return template;
    }
    public PromptTemplate extraction() { return require(scopedExtraction?SCOPED_EXTRACTION:compactExtraction?COMPACT_EXTRACTION:THREE_STAGE_EXTRACTION); }
}
