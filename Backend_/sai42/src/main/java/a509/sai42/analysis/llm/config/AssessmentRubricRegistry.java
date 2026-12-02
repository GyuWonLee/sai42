package a509.sai42.analysis.llm.config;
import java.math.BigDecimal;
import java.util.*;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.common.idempotency.RequestHasher;
/**
 * Immutable rubric policy (official method rubrics, methods that need absent inputs, bonus approval state).
 * Bonus caps and rubrics come only from here, never from a model. v1 approves no bonus criterion.
 */
@Component
public class AssessmentRubricRegistry {
    public record OfficialRubric(String rubricId,String instruction) {}
    public record BonusRubric(boolean approved,BigDecimal cap,String rubricId,String instruction) {}
    public record Rubric(String version,String checksum,boolean includeEligibilityContext,Map<String,OfficialRubric> officialMethods,
                         Set<String> notEvaluableMethods,Map<String,BonusRubric> bonusCriteria) {
        public Rubric { officialMethods=Map.copyOf(officialMethods); notEvaluableMethods=Set.copyOf(notEvaluableMethods); bonusCriteria=Map.copyOf(bonusCriteria); }
        public Optional<OfficialRubric> officialRubric(String method) { return Optional.ofNullable(officialMethods.get(method)); }
        public boolean requiresAbsentInput(String method) { return notEvaluableMethods.contains(method); }
        /** Present only when policy approved the criterion with a cap and a rubric. */
        public Optional<BonusRubric> approvedBonus(String code) {
            BonusRubric rubric=bonusCriteria.get(code);
            return rubric!=null && rubric.approved() && rubric.cap()!=null && rubric.rubricId()!=null?Optional.of(rubric):Optional.empty();
        }
    }
    private static final Map<String,String> EXPECTED_CHECKSUMS=Map.of(
        "assessment-qualitative-ratio-v1","667016de03097bbde9ad55b2fd7967020d6dbaf0355cfbe6e078cecf0290004f",
        "assessment-rubric-v1","5605b823fa78fc71a00624041e00e141d256d646542b94d0035d5ff68cfdae7d");
    private final Map<String,Rubric> versions; private final String activeVersion;
    public AssessmentRubricRegistry(Environment environment) {
        var loaded=new LinkedHashMap<String,Rubric>();
        EXPECTED_CHECKSUMS.forEach((version,expected)->{
            try {
                byte[] bytes=new ClassPathResource("analysis-rubrics/"+version+".json").getContentAsByteArray();
                loaded.put(version,decode(version,expected,bytes));
            } catch(Exception ex) { throw new IllegalStateException("Cannot load assessment rubric: "+version,ex); }
        });
        versions=Map.copyOf(loaded);
        activeVersion=environment.getProperty("be3.analysis.rubric-version","assessment-rubric-v1");
        require(activeVersion);
    }
    static Rubric decode(String version,String expected,byte[] bytes) {
        String actual=RequestHasher.sha256(bytes);
        if(!actual.equals(expected)) throw new IllegalStateException("Assessment rubric checksum mismatch: "+version);
        JsonNode node=new JsonMapper().readTree(bytes);
        if(!version.equals(node.path("version").asString())) throw new IllegalStateException("Rubric version mismatch");
        Map<String,OfficialRubric> official=new LinkedHashMap<>();
        JsonNode methods=node.path("officialMethods");
        for(String method:methods.propertyNames()) {
            JsonNode rubric=methods.get(method);
            String id=rubric.path("rubricId").asString(null),instruction=rubric.path("instruction").asString(null);
            if(id==null || id.isBlank() || instruction==null || instruction.isBlank()) throw new IllegalStateException("Invalid official rubric: "+method);
            official.put(method,new OfficialRubric(id,instruction));
        }
        Set<String> absent=new LinkedHashSet<>();
        for(JsonNode method:node.path("notEvaluableMethods")) absent.add(method.asString());
        for(String method:absent) if(official.containsKey(method)) throw new IllegalStateException("Method cannot be both evaluable and not evaluable: "+method);
        Map<String,BonusRubric> bonus=new LinkedHashMap<>();
        JsonNode criteria=node.path("bonusCriteria");
        for(String code:criteria.propertyNames()) {
            JsonNode rubric=criteria.get(code);
            boolean approved=rubric.path("approved").asBoolean(false);
            BigDecimal cap=rubric.path("cap").isNumber()?rubric.path("cap").decimalValue():null;
            String id=rubric.path("rubricId").asString(null);
            if(approved && (cap==null || cap.signum()<=0 || id==null || id.isBlank())) throw new IllegalStateException("Approved bonus needs cap and rubric: "+code);
            bonus.put(code,new BonusRubric(approved,cap,id,rubric.path("instruction").asString("")));
        }
        return new Rubric(version,actual,node.path("includeEligibilityContext").asBoolean(false),official,absent,bonus);
    }
    public Rubric active() { return require(activeVersion); }
    public Rubric require(String version) {
        Rubric rubric=version==null?null:versions.get(version);
        if(rubric==null) throw new IllegalArgumentException("Unknown assessment rubric version: "+version);
        return rubric;
    }
}
