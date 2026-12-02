package a509.sai42.conversation;
import java.util.*;

/** Adapter implemented by the owning module; the chat module never reads its tables. */
public interface ChatLookupProvider {
    enum Topic { RECOMMENDATIONS, SAVED_PREPARATION, SAVED_NOTICES, PREPARATIONS }
    enum Status { OK, EMPTY, FAILED, UNAVAILABLE }
    record Item(UUID id,String title,String preparationStatus) {
        public Item(UUID id,String title){this(id,title,null);}
        public Item {Objects.requireNonNull(id);ChatPolicy.content(title,200);
            if(preparationStatus!=null&&!Set.of("IN_PROGRESS","COMPLETED","STOPPED").contains(preparationStatus))throw new IllegalArgumentException("PREPARATION_STATUS");}
    }
    record Outcome(Status status,List<Item> items,boolean hasMore) {
        public Outcome(Status status,List<Item> items){this(status,items,false);}
        public Outcome {
            Objects.requireNonNull(status);items=List.copyOf(items);
            if(items.size()>5 || (status==Status.OK)==items.isEmpty())throw new IllegalArgumentException("LOOKUP_CONTRACT");
            if(status!=Status.OK&&(!items.isEmpty()||hasMore))throw new IllegalArgumentException("LOOKUP_CONTRACT");
        }
    }
    boolean supports(Topic topic);
    Outcome lookup(UUID user,UUID company,Topic topic);
}
