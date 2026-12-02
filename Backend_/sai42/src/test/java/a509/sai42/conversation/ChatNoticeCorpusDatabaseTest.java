package a509.sai42.conversation;
import java.util.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import a509.sai42.notice.query.*;
import tools.jackson.databind.json.JsonMapper;

class ChatNoticeCorpusDatabaseTest {
    static NoticeEvidenceService evidence;
    static NoticeQueryService notices;
    static UUID user,notice,revision,document;
    @BeforeAll static void database() throws Exception {
        ConversationPersistenceTest.database();var db=ConversationPersistenceTest.db;
        user=UUID.randomUUID();notice=ConversationPersistenceTest.insertNotice();revision=ConversationPersistenceTest.insertRevision(notice);document=UUID.randomUUID();
        db.sql("INSERT INTO document(id,opportunity_revision_id,source_document_key,document_role,original_name,source_refs_json,download_status,extraction_status,document_status) VALUES(:id,:revision,'test','STANDARD_NOTICE','공고서.pdf','[]','PENDING','NOT_STARTED','ACTIVE')")
            .param("id",document).param("revision",revision).update();
        for(int i=0;i<120;i++) {
            String text=i==110?"6. 제출서류":"합성 원문 "+i;
            db.sql("INSERT INTO evidence_span(id,document_id,span_key,quote_text,location_json,content_hash,availability_status,start_offset) VALUES(:id,:document,:key,:text,'{}',encode(sha256(convert_to(:text,'UTF8')),'hex'),'AVAILABLE',:offset)")
                .param("id",UUID.randomUUID()).param("document",document).param("key","block-"+i).param("text",text).param("offset",i).update();
        }
        notices=mock(NoticeQueryService.class);var detail=mock(NoticeViews.Detail.class);when(detail.currentVersionId()).thenReturn(revision);when(notices.get(user,notice)).thenReturn(detail);
        evidence=new NoticeEvidenceService(notices,new NamedParameterJdbcTemplate(ConversationPersistenceTest.data),new JsonMapper());
    }
    @Test void public_contract_keeps_eighty_while_chat_reads_later_sections() {
        assertEquals(80,evidence.publicEvidence(user,notice).items().size());
        var all=evidence.chatEvidence(user,notice);assertEquals(120,all.items().size());
        assertEquals("6. 제출서류",all.items().get(110).quoteText());
    }
    @Test void blocked_revision_never_exposes_source_text_in_full_chat_corpus() {
        var db=ConversationPersistenceTest.db;
        try {
            db.sql("UPDATE opportunity_revision SET overall_status='BLOCKED' WHERE id=:id").param("id",revision).update();
            assertTrue(evidence.chatEvidence(user,notice).items().stream().allMatch(e->e.quoteText()==null && e.status()==NoticeEvidenceService.Status.BLOCKED));
        }finally{db.sql("UPDATE opportunity_revision SET overall_status='NOT_READY' WHERE id=:id").param("id",revision).update();}
    }
}
