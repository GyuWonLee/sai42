package a509.sai42.conversation;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ChatNoticeSectionsTest {
    Map<String,Object> span(String id,String text) {return Map.of("evidenceId",id,"documentId","document-1","version",ChatPolicy.hash(text),"text",text,"sourceType","NOTICE_DOCUMENT","title","입찰공고문.pdf","location",Map.of("page",1));}
    @Test void submission_section_keeps_thirteen_items_children_and_cross_page_continuation() {
        var spans=new ArrayList<Map<String,Object>>();spans.add(span("before","5. 제안서 제출"));spans.add(span("heading","6. 제출서류"));
        for(int i=1;i<=13;i++)spans.add(span("item"+i,i+"번 합성 서류 각 1부"));
        spans.add(span("child","※ 대리인 제출시 위임장 및 재직증명서 각 1부"));spans.add(span("included","[제안서 포함사항]"));spans.add(span("detail","- 신용평가등급확인서 1부"));
        spans.add(span("next","7. 입찰참가등록 및 입찰보증금"));
        var groups=ChatNoticeSections.group(spans);var section=groups.stream().filter(s->s.get("text").toString().startsWith("6. 제출서류")).findFirst().orElseThrow();
        var ids=(List<?>)section.get("noticeEvidenceIds");assertEquals(17,ids.size());
        for(int i=1;i<=13;i++)assertTrue(section.get("text").toString().contains(i+"번 합성 서류"));
        assertTrue(section.get("text").toString().contains("신용평가등급확인서"));assertFalse(section.get("text").toString().contains("7. 입찰참가등록"));
        assertEquals("6. 제출서류",((Map<?,?>)section.get("location")).get("sectionTitle"));
        assertEquals(groups,ChatNoticeSections.group(spans));
        var changed=new ArrayList<>(spans);changed.remove(8);assertFalse(ChatNoticeSections.group(changed).contains(section));
    }
    @Test void large_sections_split_without_dropping_text_and_keep_original_ids() {
        String longText="합성내용".repeat(3000);var groups=ChatNoticeSections.group(List.of(span("long",longText)));
        assertTrue(groups.size()>1);assertEquals(longText,groups.stream().map(s->s.get("text").toString()).reduce("",String::concat));
        for(var group:groups){assertTrue(group.get("text").toString().length()<=6000);assertEquals(List.of("long"),group.get("noticeEvidenceIds"));}
    }
    @Test void changing_any_original_hash_invalidates_section_and_separate_documents_do_not_merge() {
        var a=span("a","6. 제출서류");var b=new LinkedHashMap<>(span("b","합성 증명서 1부"));
        var before=ChatNoticeSections.group(List.of(a,b));b.put("version","changed");assertNotEquals(before,ChatNoticeSections.group(List.of(a,b)));
        b.put("documentId","other-document");assertEquals(2,ChatNoticeSections.group(List.of(a,b)).size());
    }
}
