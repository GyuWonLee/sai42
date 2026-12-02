package a509.sai42.conversation;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class ConversationDeliveryQueueTest {
    @Test void admission_is_immutable_one_shot_and_discardable() {
        var q=new ConversationDeliveryQueue();var result=new HashMap<String,Object>(Map.of("text","admitted"));
        q.admit(UUID.randomUUID(),result,List.of());result.put("text","later mutation");
        var batch=q.takeBatch();assertEquals(3,batch.size());assertTrue(batch.getFirst().json().contains("admitted"));assertFalse(batch.getFirst().json().contains("mutation"));
        assertTrue(q.takeBatch().isEmpty());assertThrows(IllegalStateException.class,()->q.admit(UUID.randomUUID(),result,List.of()));
        var discarded=new ConversationDeliveryQueue();discarded.admit(UUID.randomUUID(),result,List.of());discarded.discard();assertTrue(discarded.takeBatch().isEmpty());
    }
    @Test void oversized_or_excessive_batch_is_rejected_without_partial_events() {
        var q=new ConversationDeliveryQueue();
        assertThrows(IllegalStateException.class,()->q.admit(UUID.randomUUID(),Map.of("text","x".repeat(262145)),List.of()));assertTrue(q.takeBatch().isEmpty());
        assertThrows(IllegalStateException.class,()->q.admit(UUID.randomUUID(),Map.of("text","ok"),Collections.nCopies(257,Map.of("reason","fixture"))));assertTrue(q.takeBatch().isEmpty());
    }
}
