package a509.sai42.conversation;

import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;
import java.nio.charset.StandardCharsets;
import tools.jackson.databind.json.JsonMapper;

/** One immutable, bounded final batch per connection. Admission never performs socket I/O. */
final class ConversationDeliveryQueue {
    record Event(String name,String json) {}
    private static final int MAX_EVENTS=256,MAX_BYTES=262144;
    private final ArrayBlockingQueue<List<Event>> batches=new ArrayBlockingQueue<>(1);
    private final JsonMapper json=new JsonMapper();
    private boolean admitted;
    @SuppressWarnings("unchecked")
    void admit(UUID assistant,Map<String,Object> current,List<Map<String,Object>> requests) {
        if(admitted)throw new IllegalStateException("delivery already admitted");
        var events=new ArrayList<Event>();
        for(var evidence:(List<Map<String,Object>>)current.getOrDefault("evidence",List.of())) {
            var citation=new LinkedHashMap<String,Object>();
            for(String field:List.of("evidenceId","sourceType","title","documentId","version","location"))citation.put(field,evidence.get(field));
            citation.put("quote",evidence.get("text"));add(events,"evidence",citation);
        }
        add(events,"delta",Map.of("text",current.get("text")));
        add(events,"references",Map.of("items",current.getOrDefault("references",List.of())));
        for(var request:requests)add(events,"info.requested",request);
        add(events,"message.completed",Map.of("messageId",assistant,"finishReason","STOP","grounded",Boolean.TRUE.equals(current.get("grounded"))));
        if(events.stream().mapToLong(e->e.json().getBytes(StandardCharsets.UTF_8).length).sum()>MAX_BYTES)throw new IllegalStateException("delivery too large");
        if(!batches.offer(List.copyOf(events)))throw new IllegalStateException("delivery queue full");
        admitted=true;
    }
    private void add(List<Event> events,String name,Object data) {
        if(events.size()>=MAX_EVENTS)throw new IllegalStateException("too many delivery events");
        events.add(new Event(name,json.writeValueAsString(data)));
    }
    List<Event> takeBatch() {var batch=batches.poll();return batch==null?List.of():batch;}
    void discard() {batches.clear();}
}
