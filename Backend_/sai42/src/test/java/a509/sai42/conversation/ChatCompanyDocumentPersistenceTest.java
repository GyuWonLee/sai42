package a509.sai42.conversation;

import java.util.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import a509.sai42.company.api.*;
import a509.sai42.company.document.CompanyDocumentSearchQueryService;
import a509.sai42.integration.ai.index.DocumentSearchApiClient;
import a509.sai42.notice.basic.NoticeChatQueryService;
import a509.sai42.common.exception.BusinessException;
import tools.jackson.databind.json.JsonMapper;

/** Real migrated PostgreSQL, allowlist SQL, chat generation/JSON/citation/reload/withdrawal. AI search/provider are synthetic. */
class ChatCompanyDocumentPersistenceTest {
    ConversationPersistenceTest fixture;
    UUID document,notice,revision,room;
    ConversationService service;
    CompanyDocumentSearchQueryService queries;
    DocumentSearchApiClient search;
    ApplicationEventPublisher events;
    @BeforeAll static void database() throws Exception {ConversationPersistenceTest.database();}
    @BeforeEach void setup() {
        fixture=new ConversationPersistenceTest();fixture.setup();
        var db=fixture.db;var json=new JsonMapper();document=UUID.randomUUID();UUID file=UUID.randomUUID();
        db.sql("INSERT INTO company_file_objects(id,storage_uri,content_hash,hash_algorithm,byte_size,storage_status,retention_policy_version,file_format) VALUES(:id,'company-documents/synthetic',:hash,'SHA-256',10,'STORED','v1','PDF')")
            .param("id",file).param("hash","a".repeat(64)).update();
        db.sql("INSERT INTO company_documents(id,company_id,uploaded_by_user_id,company_file_object_id,document_type,original_name,uploaded_at,document_status,index_status,index_version) VALUES(:id,:company,:user,:file,'PORTFOLIO','합성 자료.pdf',CURRENT_TIMESTAMP,'PROCESSED','READY','index-1')")
            .param("id",document).param("company",fixture.company).param("user",fixture.user).param("file",file).update();
        notice=fixture.insertNotice();revision=fixture.insertRevision(notice);
        var notices=mock(NoticeChatQueryService.class);
        when(notices.latest(fixture.user,notice)).thenReturn(Map.of("id",revision));
        when(notices.evidence(fixture.user,notice)).thenReturn(List.of(Map.of("id",UUID.randomUUID(),"document_id",UUID.randomUUID(),
            "quote_text","공고 인증 근거","content_hash","notice-hash","original_name","합성공고.pdf","location","{}")));
        var profiles=mock(CompanyProfileQueryService.class);when(profiles.findLatestProfile(any(),any())).thenReturn(Optional.empty());
        queries=new CompanyDocumentSearchQueryService(db,fixture.members);search=mock(DocumentSearchApiClient.class);events=mock(ApplicationEventPublisher.class);
        var beans=new StaticListableBeanFactory();beans.addBean("search",search);
        var retrieval=new ChatDocumentRetrieval(true,queries,beans.getBeanProvider(DocumentSearchApiClient.class),events,json);
        var sources=new ChatSources(notices,profiles,fixture.members,json,retrieval);
        var tools=mock(ChatTools.class);
        service=new ConversationService(db,fixture.members,sources,fixture.provider,json,new DataSourceTransactionManager(fixture.data),tools,100000,500000);
        room=(UUID)service.create(fixture.user,fixture.company,"NOTICE",notice).get("conversationId");
        Map<String,Object> row=new LinkedHashMap<>(Map.of("sourceType","COMPANY_DOCUMENT","resourceId",document.toString(),"contentVersion",1,
            "evidenceId","idx-"+"b".repeat(64),"text","인증 자료","blockId","b1","startOffset",0,"endOffset",5,"location",Map.of("page",1)));
        when(search.search(any(),any(),any(),anyString(),anyList())).thenReturn(List.of(row));
        doAnswer(i->{List<Map<String,Object>> selected=i.getArgument(2);return Map.of("text","기업 자료 근거를 확인해 주세요.",
            "model",ChatPolicy.MODEL,"references",List.of(),"evidence",selected.stream().filter(e->"COMPANY_DOCUMENT".equals(e.get("sourceType"))).toList());
        }).when(fixture.provider).answer(anyString(),anyString(),anyList(),anyList(),anyList());
    }
    @Test void company_citation_saves_and_reloads_then_disappears_after_document_deletion() {
        var claim=service.claim(fixture.user,room,"인증 자료",UUID.randomUUID());
        var result=service.generate(fixture.user,room,"인증 자료",claim);assertEquals(true,result.get("grounded"));
        assertEquals(document,fixture.db.sql("SELECT company_document_id FROM ai_message_evidence_links WHERE ai_message_id=:id")
            .param("id",claim.assistant()).query(UUID.class).single());
        assertFalse(service.delivery(fixture.user,room,claim.assistant()).isEmpty());
        assertEquals(2,((List<?>)service.detail(fixture.user,room).get("messages")).size());
        fixture.db.sql("UPDATE company_documents SET document_status='DELETED',deleted_at=CURRENT_TIMESTAMP,deletion_reason='USER_DELETED' WHERE id=:id").param("id",document).update();
        assertTrue(service.delivery(fixture.user,room,claim.assistant()).isEmpty());
        var messages=(List<Map<String,Object>>)service.detail(fixture.user,room).get("messages");
        assertEquals("근거가 변경되거나 사용 권한이 없어 답변을 표시할 수 없습니다.",messages.getLast().get("content"));
        assertEquals(Map.of(),messages.getLast().get("result"));
    }
    @Test void expired_search_requests_be1_recovery_and_releases_budget_without_model_call() {
        when(search.search(any(),any(),any(),anyString(),anyList())).thenThrow(new DocumentSearchApiClient.Failure(410,"RESULT_EXPIRED"));
        clearInvocations(fixture.provider);
        var claim=service.claim(fixture.user,room,"인증 자료",UUID.randomUUID());
        assertThrows(BusinessException.class,()->service.generate(fixture.user,room,"인증 자료",claim));
        verifyNoInteractions(fixture.provider);
        verify(events).publishEvent(new CompanyDocumentIndexRecoveryRequested(fixture.company,List.of(
            new CompanyDocumentIndexRecoveryRequested.Target(document,1,"index-1")),"RESULT_EXPIRED"));
        assertEquals("FAILED",service.executionStatus(fixture.user,room,claim.assistant()));
        assertEquals(0L,fixture.db.sql("SELECT reserved_units FROM ai_chat_budgets WHERE budget_key=:key")
            .param("key","user:"+fixture.user).query(Long.class).single());
    }
    @Test void document_under_index_only_reparse_stays_searchable_as_ready() {
        // 색인 전용 재파싱 중에도 기존 색인은 만료 전까지 쓰인다
        fixture.db.sql("UPDATE company_documents SET index_status='REFRESHING',index_refresh_service_job_id=:job,index_refresh_attempt_no=2,"
            + "index_refresh_started_at=CURRENT_TIMESTAMP WHERE id=:id").param("job",UUID.randomUUID()).param("id",document).update();
        var allowed=queries.allowed(fixture.user,fixture.company);
        assertEquals(1,allowed.size());
        assertEquals("READY",allowed.getFirst().indexStatus());
        var claim=service.claim(fixture.user,room,"인증 자료",UUID.randomUUID());
        assertEquals(true,service.generate(fixture.user,room,"인증 자료",claim).get("grounded"));
    }
    @Test void actual_allowlist_is_scoped_and_excludes_withdrawn_or_unstored_documents() {
        assertEquals(1,queries.allowed(fixture.user,fixture.company).size());
        assertTrue(queries.allowed(fixture.user,UUID.randomUUID()).isEmpty());
        fixture.db.sql("UPDATE company_file_objects SET storage_status='DELETE_PENDING' WHERE id=(SELECT company_file_object_id FROM company_documents WHERE id=:id)")
            .param("id",document).update();
        assertTrue(queries.allowed(fixture.user,fixture.company).isEmpty());
    }
}
