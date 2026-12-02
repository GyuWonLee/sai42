package a509.sai42.conversation;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import tools.jackson.databind.json.JsonMapper;

class ChatContextIdentityTest {
    final JsonMapper json=new JsonMapper();
    final String a="{\"kind\":\"PERFORMANCE_SUMMARY\",\"counts\":{\"A\":1,\"B\":2},\"states\":[\"AVAILABLE\",\"FAILED\"]}";
    final String b="{\"states\":[\"AVAILABLE\",\"FAILED\"],\"counts\":{\"B\":2,\"A\":1},\"kind\":\"PERFORMANCE_SUMMARY\"}";
    Map<String,Object> source(String text) {
        return new LinkedHashMap<>(Map.of("evidenceId","performance-summary:company","documentId","revision",
            "version",ChatPolicy.hash(text),"text",text,"sourceType","COMPANY_PROFILE","title","summary","location",Map.of()));
    }
    @Test void generatedContextIsStableAcrossNestedMapInsertionOrders() {
        assertEquals(ChatContextIdentity.text(json.readValue(a,Object.class),json),ChatContextIdentity.text(json.readValue(b,Object.class),json));
        assertNotEquals(ChatPolicy.hash(a),ChatPolicy.hash(b));
        assertTrue(ChatContextIdentity.same(source(a),source(b),json));
    }
    @Test void changedFactsArrayOrderAndRevisionStillInvalidate() {
        assertFalse(ChatContextIdentity.same(source(a),source(b.replace("\"A\":1","\"A\":3")),json));
        assertFalse(ChatContextIdentity.same(source(a),source(b.replace("[\"AVAILABLE\",\"FAILED\"]","[\"FAILED\",\"AVAILABLE\"]")),json));
        var revised=source(b);revised.put("documentId","new-revision");
        assertFalse(ChatContextIdentity.same(source(a),revised,json));
    }
    @Test void corruptHashesInvalidJsonAndUnknownKindsAreNotEquivalent() {
        var corrupt=source(a);corrupt.put("version","incorrect");
        assertFalse(ChatContextIdentity.same(corrupt,source(b),json));
        assertFalse(ChatContextIdentity.same(source("{"),source(" {"),json));
        assertFalse(ChatContextIdentity.same(source(a.replace("PERFORMANCE_SUMMARY","UNKNOWN")),source(b.replace("PERFORMANCE_SUMMARY","UNKNOWN")),json));
    }
    @Test void ordinaryProfilesAndDocumentQuotesKeepExactVersionAndTextChecks() {
        for(String id:List.of("profile:item","span-id","notice-section:section")) {
            var before=source(a);var now=source(b);before.put("evidenceId",id);now.put("evidenceId",id);
            assertFalse(ChatContextIdentity.same(before,now,json));
            before.put("sourceType","NOTICE_DOCUMENT");now.put("sourceType","NOTICE_DOCUMENT");
            assertFalse(ChatContextIdentity.same(before,now,json));
        }
    }
    @Test void decimalDifferencesBelowDoublePrecisionStillInvalidate() {
        String first="{\"kind\":\"PERFORMANCE_SUMMARY\",\"value\":9007199254740992.0}";
        String different="{\"value\":9007199254740992.1,\"kind\":\"PERFORMANCE_SUMMARY\"}";
        assertFalse(ChatContextIdentity.same(source(first),source(different),json));
    }
    @Test void canonicalTextPreservesExactDecimalValue() {
        var amount=new java.math.BigDecimal("0.12345678901234567890123456789");
        assertTrue(ChatContextIdentity.text(Map.of("amount",amount),json).contains(amount.toPlainString()));
    }
}
