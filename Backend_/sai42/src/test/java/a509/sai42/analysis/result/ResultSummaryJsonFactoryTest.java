package a509.sai42.analysis.result;
import java.util.*;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
class ResultSummaryJsonFactoryTest {
    @Test void closedSchemaAndReferenceOwnershipAreEnforced() {
        var factory=new ResultSummaryJsonFactory();var id=UUID.randomUUID();
        var phrase=new ResultSummaryJsonFactory.Phrase("EXPERIENCE_MATCH","evidence-backed text",new ResultSummaryJsonFactory.Ref(ResultSummaryJsonFactory.RefType.REQUIREMENT_RESULT,id));
        Map<String,Object> sorting=new LinkedHashMap<>();sorting.put("task_fit_score",new BigDecimal("0.9000"));sorting.put("eligibility_confirmation_ratio",null);sorting.put("effective_deadline_at",null);
        var text=factory.create(List.of(phrase),List.of(),List.of(),sorting,false,false,Map.of(id,ResultSummaryJsonFactory.RefType.REQUIREMENT_RESULT));
        var node=new JsonMapper().readTree(text);assertEquals(1,node.path("schema_version").asInt());assertEquals(6,node.size());assertTrue(node.path("company_strengths").isArray());
        assertThrows(IllegalArgumentException.class,()->factory.create(List.of(phrase),List.of(),List.of(),sorting,false,false,Map.of()));
        assertThrows(IllegalArgumentException.class,()->new ResultSummaryJsonFactory.Phrase("GENERIC_CODE","not approved for publication",null));
        assertThrows(IllegalArgumentException.class,()->factory.create(List.of(),List.of(),List.of(),Map.of("arbitrary",1),false,false,Map.of()));
    }
}
