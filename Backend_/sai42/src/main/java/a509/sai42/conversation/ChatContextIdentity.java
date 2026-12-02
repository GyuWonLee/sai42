package a509.sai42.conversation;

import java.util.*;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** Stable identity for generated JSON context; original document quotes remain byte-exact. */
final class ChatContextIdentity {
    private static final JsonMapper EXACT=JsonMapper.builder()
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS).build();
    private static final Map<String,String> KINDS=Map.of(
        "performance-summary:","PERFORMANCE_SUMMARY", "performance-record:","PERFORMANCE_RECORD",
        "analysis-summary:","ANALYSIS_SUMMARY", "analysis-condition:","ANALYSIS_CONDITION", "analysis-task:","ANALYSIS_TASK");
    private ChatContextIdentity() {}

    static String text(Object value,JsonMapper json) {
        return json.writeValueAsString(sorted(EXACT.readValue(json.writeValueAsString(value),Object.class)));
    }
    private static Object sorted(Object value) {
        if(value instanceof Map<?,?> map) {
            var result=new TreeMap<String,Object>();
            map.forEach((key,item)->result.put((String)key,sorted(item)));return result;
        }
        if(value instanceof List<?> list)return list.stream().map(ChatContextIdentity::sorted).toList();
        return value;
    }

    static boolean same(Map<String,Object> previous,Map<String,Object> current,JsonMapper json) {
        if(previous.equals(current))return true;
        if(!"COMPANY_PROFILE".equals(previous.get("sourceType")))return false;
        String id=Objects.toString(previous.get("evidenceId"),"");
        String kind=KINDS.entrySet().stream().filter(e->id.startsWith(e.getKey())).map(Map.Entry::getValue).findFirst().orElse(null);
        if(kind==null)return false;
        var before=new LinkedHashMap<>(previous);var now=new LinkedHashMap<>(current);
        Object oldText=before.remove("text"),newText=now.remove("text");
        Object oldVersion=before.remove("version"),newVersion=now.remove("version");
        if(!before.equals(now) || !(oldText instanceof String oldJson) || !(newText instanceof String newJson)
            || !ChatPolicy.hash(oldJson).equals(oldVersion) || !ChatPolicy.hash(newJson).equals(newVersion))return false;
        try {
            Object oldValue=EXACT.readValue(oldJson,Object.class),newValue=EXACT.readValue(newJson,Object.class);
            return oldValue instanceof Map<?,?> map && kind.equals(map.get("kind")) && oldValue.equals(newValue);
        } catch(RuntimeException invalid) {return false;}
    }
}
