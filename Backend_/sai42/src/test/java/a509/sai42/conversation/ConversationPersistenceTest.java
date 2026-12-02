package a509.sai42.conversation;

import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.sql.DriverManager;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.flywaydb.core.Flyway;
import a509.sai42.company.api.*;
import a509.sai42.common.exception.*;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.notice.basic.NoticeChatQueryService;
import a509.sai42.company.profile.DbCompanyProfileQueryService;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/** Real PostgreSQL + all actual Flyway migrations. Membership/provider boundaries are mocked. */
class ConversationPersistenceTest {
    static DriverManagerDataSource data;
    static JdbcClient db;
    static String schema;
    MembershipQueryService members;
    ChatSources sources;
    ChatProvider provider;
    ConversationService service;
    UUID user,company,conversation;
    AtomicInteger calls;
    @BeforeAll static void database() throws Exception {
        data=ChatTestDatabase.newSchema("chat_persistence_");
        schema=data.getUrl().split("currentSchema=")[1];
        Flyway.configure().dataSource(data).schemas(schema).defaultSchema(schema).locations("classpath:db/migration").outOfOrder(false).load().migrate();
        db=JdbcClient.create(data);
    }
    @BeforeEach void setup() {
        user=UUID.randomUUID();company=UUID.randomUUID();
        db.sql("INSERT INTO companies(id,business_registration_no,company_status) VALUES(:id,:brn,'ACTIVE')").param("id",company).param("brn",String.format("%010d",Math.floorMod(company.getLeastSignificantBits(),10000000000L))).update();
        db.sql("INSERT INTO users(id,email_normalized,email_domain,display_name,password_hash,service_role,account_status,email_verified_at) VALUES(:id,:email,'example.invalid','chat test','test-only','USER','ACTIVE',CURRENT_TIMESTAMP)")
            .param("id",user).param("email",user+"@example.invalid").update();
        members=mock(MembershipQueryService.class);sources=mock(ChatSources.class);provider=mock(ChatProvider.class);calls=new AtomicInteger();
        when(members.requireConnectedMember(user,company)).thenReturn(new CompanyAccess(user,company,CompanyRole.MEMBER));
        when(sources.load(any(),any())).thenReturn(List.of());when(sources.stillAllowed(any(),any(),any())).thenReturn(true);
        when(provider.answer(anyString(),anyString(),anyList(),anyList())).thenAnswer(invocation->{calls.incrementAndGet();return Map.of("text","확인이 필요합니다.","evidence",List.of(),"references",List.of(),"model",ChatPolicy.MODEL,"grounded",false);});
        service=newService(100000,500000);conversation=(UUID)service.create(user,company,"GENERAL",null).get("conversationId");
    }
    ConversationService newService(long userLimit,long companyLimit) {
        var tools=mock(ChatTools.class);when(tools.lookup(any(),any(),anyString())).thenReturn(List.of());
        // Interface default routes this to the existing mock's four-argument response.
        doAnswer(i->provider.answer(i.getArgument(0),i.getArgument(1),i.getArgument(2),i.getArgument(3))).when(provider).answer(anyString(),anyString(),anyList(),anyList(),anyList());
        return new ConversationService(db,members,sources,provider,new JsonMapper(),new DataSourceTransactionManager(data),tools,userLimit,companyLimit);
    }
    @Test void derived_context_does_not_store_analysis_or_company_id_as_profile_revision() {
        // Analysis IDs and NOT_READY summary company IDs are not 053 profile revision IDs.
        for(String prefix:List.of("analysis-summary:","performance-summary:")) {
            var context=Map.<String,Object>of("evidenceId",prefix+company,"documentId",company.toString(),"version","hash",
                "text","조회 상태 확인", "sourceType","COMPANY_PROFILE","title","조회 상태","location",Map.of());
            when(sources.load(any(),any())).thenReturn(List.of(context));
            when(provider.answer(anyString(),anyString(),anyList(),anyList())).thenReturn(Map.of(
                "text","아직 결과가 없습니다.","evidence",List.of(context),"references",List.of(),"model",ChatPolicy.MODEL));
            var claim=service.claim(user,conversation,"조회 상태",UUID.randomUUID());
            service.generate(user,conversation,"조회 상태",claim);
            assertEquals(1L,db.sql("SELECT count(*) FROM ai_messages WHERE id=:id AND company_profile_revision_id IS NULL AND generation_status='COMPLETED'")
                .param("id",claim.assistant()).query(Long.class).single());
        }
    }
    @Test void analysis_read_failure_does_not_mark_chat_save_transaction_rollback_only() {
        var manager=new DataSourceTransactionManager(data);
        var joinedApiTransaction=new org.springframework.transaction.support.TransactionTemplate(manager);
        var analyses=mock(a509.sai42.analysis.api.AnalysisQueryApi.class);
        when(analyses.detail(any(),any(),any())).thenAnswer(i->joinedApiTransaction.execute(status->{throw new IllegalStateException("synthetic read failure");}));
        var context=new ChatCompanyContext(mock(CompanyProfileQueryService.class),members,analyses,new JsonMapper(),manager);
        var outer=new org.springframework.transaction.support.TransactionTemplate(manager);
        outer.executeWithoutResult(status->{
            var rows=context.load(user,Map.of("company_id",company,"opportunity_id",UUID.randomUUID()));
            assertTrue(rows.toString().contains("UNAVAILABLE"));assertFalse(status.isRollbackOnly());
            db.sql("UPDATE users SET display_name='analysis fallback saved' WHERE id=:id").param("id",user).update();
        });
        assertEquals("analysis fallback saved",db.sql("SELECT display_name FROM users WHERE id=:id").param("id",user).query(String.class).single());
    }
    @Test void stores_reopens_and_continues() {
        UUID key=UUID.randomUUID();var claim=service.claim(user,conversation,"첫 질문",key);service.generate(user,conversation,"첫 질문",claim);
        var restarted=newService(100000,500000);
        assertEquals(2,((List<?>)restarted.detail(user,conversation).get("messages")).size());
        var replay=restarted.claim(user,conversation,"첫 질문",key);assertFalse(replay.created());assertEquals("COMPLETED",replay.status());
        assertEquals("확인이 필요합니다.",replay.result().get("text"));assertEquals(1,calls.get());
        var next=restarted.claim(user,conversation,"그 다음은?",UUID.randomUUID());restarted.generate(user,conversation,"그 다음은?",next);
        assertEquals(4,((List<?>)restarted.detail(user,conversation).get("messages")).size());
    }
    @Test void structured_company_evidence_is_readable_on_generate_history_delivery_and_replay() {
        String raw="{\"kind\":\"PERFORMANCE_SUMMARY\",\"status\":\"AVAILABLE\",\"readableRecordCounts\":{\"NTIS_PROJECT\":5},\"hasOmittedRecords\":false,\"sourceCoverage\":[{\"source\":\"NTIS_PROJECT\",\"state\":\"SUCCEEDED\"}]}";
        var context=Map.<String,Object>of("evidenceId","performance-summary:"+company,"documentId",company.toString(),
            "version","unchanged-source-hash","text",raw,"sourceType","COMPANY_PROFILE","title","기업 NTIS 실적 조회 상태","location",Map.of());
        var record=Map.<String,Object>of("evidenceId","performance-record:"+company,"documentId",company.toString(),
            "version","unchanged-source-hash","text","{\"kind\":\"PERFORMANCE_RECORD\",\"title\":\"합성 AI 영상분석\"}","sourceType","COMPANY_PROFILE","title","기업 실적","location",Map.of());
        when(sources.load(any(),any())).thenReturn(List.of(context,record));
        when(provider.answer(anyString(),anyString(),anyList(),anyList())).thenAnswer(i->{
            assertEquals(raw,((List<Map<String,Object>>)i.getArgument(2)).getFirst().get("text"));
            return Map.of("text","제목 기준 AI 영상분석 관련 후보입니다.","evidence",List.of(context,record),"references",List.of(),"model",ChatPolicy.MODEL);
        });
        UUID key=UUID.randomUUID();var claim=service.claim(user,conversation,"실적 조회",key);
        assertReadableSummary(service.generate(user,conversation,"실적 조회",claim));
        assertReadableSummary(service.delivery(user,conversation,claim.assistant()));
        var messages=(List<Map<String,Object>>)service.detail(user,conversation).get("messages");
        assertReadableSummary((Map<String,Object>)messages.getLast().get("result"));
        assertReadableSummary(service.claim(user,conversation,"실적 조회",key).result());
        // The immutable input snapshot remains available for the existing authorization/version checks.
        String snapshot=db.sql("SELECT source_snapshot_json FROM ai_chat_executions WHERE id=:id").param("id",claim.execution()).query(String.class).single();
        assertTrue(snapshot.contains("PERFORMANCE_SUMMARY"));assertTrue(snapshot.contains("unchanged-source-hash"));
        when(sources.stillAllowed(any(),any(),any())).thenReturn(false);
        assertTrue(service.delivery(user,conversation,claim.assistant()).isEmpty());
        var hidden=(List<Map<String,Object>>)service.detail(user,conversation).get("messages");
        assertEquals(Map.of(),hidden.getLast().get("result"));
    }
    private void assertReadableSummary(Map<String,Object> result) {
        var evidence=(List<Map<String,Object>>)result.get("evidence");
        assertEquals(1,evidence.size());
        String quote=Objects.toString(evidence.getFirst().get("quote"),Objects.toString(evidence.getFirst().get("text"),""));
        assertFalse(quote.contains("PERFORMANCE_SUMMARY"),quote);
        assertFalse(quote.contains("readableRecordCounts"),quote);
        assertTrue(quote.contains("합성 AI 영상분석"),quote);
        assertFalse(quote.contains("조회 가능한"));assertFalse(quote.contains("수집 성공"));
        assertTrue(evidence.getFirst().get("evidenceId").toString().startsWith("performance-record:"));
        assertEquals("unchanged-source-hash",evidence.getFirst().get("version"));
    }
    @Test void concurrent_duplicate_has_one_reservation_and_message_pair() throws Exception {
        UUID key=UUID.randomUUID();var pool=Executors.newFixedThreadPool(6);
        try {
            List<Future<ConversationService.Claim>> futures=new ArrayList<>();
            for(int i=0;i<12;i++)futures.add(pool.submit(()->service.claim(user,conversation,"같은 질문",key)));
            int created=0;for(var f:futures)if(f.get().created())created++;
            assertEquals(1,created);
            assertEquals(2L,db.sql("SELECT COUNT(*) FROM ai_messages WHERE ai_conversation_id=:id").param("id",conversation).query(Long.class).single());
        }finally{pool.shutdownNow();}
    }
    @Test void key_reuse_with_different_body_is_conflict() {
        UUID key=UUID.randomUUID();service.claim(user,conversation,"질문1",key);
        var e=assertThrows(BusinessException.class,()->service.claim(user,conversation,"질문2",key));assertEquals(CommonErrorCode.IDEMPOTENCY_KEY_REUSED,e.getErrorCode());
    }
    @Test void revoked_membership_and_other_owner_are_not_found() {
        assertEquals(CommonErrorCode.RESOURCE_NOT_FOUND,assertThrows(BusinessException.class,()->service.detail(UUID.randomUUID(),conversation)).getErrorCode());
        when(members.requireConnectedMember(user,company)).thenThrow(new BusinessException(CommonErrorCode.COMPANY_ACCESS_DENIED));
        assertEquals(CommonErrorCode.RESOURCE_NOT_FOUND,assertThrows(BusinessException.class,()->service.detail(user,conversation)).getErrorCode());
    }
    @Test void unknown_is_durable_and_does_not_retry() {
        when(provider.answer(anyString(),anyString(),anyList(),anyList())).thenThrow(new IllegalStateException("timeout"));
        UUID key=UUID.randomUUID();var c=service.claim(user,conversation,"질문",key);
        assertThrows(BusinessException.class,()->service.generate(user,conversation,"질문",c));
        assertEquals("UNKNOWN",newService(100000,500000).claim(user,conversation,"질문",key).status());
        assertEquals(25000L,db.sql("SELECT reserved_units FROM ai_chat_budgets WHERE budget_key=:key").param("key","user:"+user).query(Long.class).single());
        verify(provider,times(1)).answer(anyString(),anyString(),anyList(),anyList());
    }
    @Test void budget_hold_rolls_back_everything() {
        var limited=newService(24999,500000);
        var failure=assertThrows(BusinessException.class,()->limited.claim(user,conversation,"질문",UUID.randomUUID()));
        assertEquals(ChatErrorCode.CHAT_DAILY_LIMIT_EXCEEDED,failure.getErrorCode());
        assertFalse(failure.getErrorCode().retryable());
        assertEquals(0L,db.sql("SELECT COUNT(*) FROM ai_messages WHERE ai_conversation_id=:id").param("id",conversation).query(Long.class).single());
        assertEquals(0L,db.sql("SELECT COUNT(*) FROM ai_chat_executions WHERE conversation_id=:id").param("id",conversation).query(Long.class).single());
        assertEquals(0L,db.sql("SELECT COUNT(*) FROM ai_chat_budgets WHERE budget_key IN (:user,:company)")
            .param("user","user:"+user).param("company","company:"+company).query(Long.class).single());
        verifyNoInteractions(provider);
    }
    @Test void outbound_secret_is_never_persisted_or_emitted() {
        when(provider.answer(anyString(),anyString(),anyList(),anyList())).thenReturn(Map.of("text","api_key=private-value","model",ChatPolicy.MODEL));
        var c=service.claim(user,conversation,"질문",UUID.randomUUID());assertThrows(BusinessException.class,()->service.generate(user,conversation,"질문",c));
        assertEquals("",db.sql("SELECT body_text FROM ai_messages WHERE id=:id").param("id",c.assistant()).query(String.class).single());
    }
    @Test void pagination_has_no_duplicate_rows() {
        service.create(user,company,"GENERAL",null);service.create(user,company,"GENERAL",null);
        var page=service.list(user,company,null,null,1);assertTrue((Boolean)page.get("hasNext"));
        var next=service.list(user,company,null,(String)page.get("nextCursor"),1);
        assertNotEquals(page.get("items"),next.get("items"));
    }
    @Test void notice_active_room_is_reused() {
        UUID notice=insertNotice();var first=service.create(user,company,"NOTICE",notice);var second=service.create(user,company,"NOTICE",notice);
        assertEquals(first.get("conversationId"),second.get("conversationId"));assertEquals(false,second.get("created"));
    }
    @Test void deleted_source_hides_completed_history_and_replay() {
        UUID key=UUID.randomUUID();var c=service.claim(user,conversation,"질문",key);service.generate(user,conversation,"질문",c);
        when(sources.stillAllowed(any(),any(),any())).thenReturn(false);
        assertTrue(service.claim(user,conversation,"질문",key).result().isEmpty());
        assertTrue(new JsonMapper().writeValueAsString(service.detail(user,conversation)).contains("근거가 변경"));
    }
    @Test void expired_reservation_becomes_unknown_without_new_generation() {
        UUID key=UUID.randomUUID();service.claim(user,conversation,"질문",key);
        db.sql("UPDATE ai_chat_executions SET created_at=CURRENT_TIMESTAMP-INTERVAL '3 minutes' WHERE conversation_id=:id").param("id",conversation).update();
        assertEquals("UNKNOWN",service.claim(user,conversation,"질문",key).status());verifyNoInteractions(provider);
    }
    @Test void cancellation_is_durable_and_never_restarts() {
        UUID key=UUID.randomUUID();service.claim(user,conversation,"질문",key);service.cancel(user,conversation,key);
        assertEquals("CANCELLED",service.claim(user,conversation,"질문",key).status());verifyNoInteractions(provider);
    }
    @Test void confirmed_usage_releases_only_unused_reservation() {
        when(provider.answer(anyString(),anyString(),anyList(),anyList())).thenReturn(Map.of("text","answer","model",ChatPolicy.MODEL,"usage",Map.of("inputTokens",12,"outputTokens",8)));
        var c=service.claim(user,conversation,"q",UUID.randomUUID());service.generate(user,conversation,"q",c);
        assertEquals(20L,db.sql("SELECT reserved_units FROM ai_chat_budgets WHERE budget_key=:key").param("key","user:"+user).query(Long.class).single());
    }
    @Test void earlier_messages_are_passed_for_continuation() {
        var first=service.claim(user,conversation,"첫 질문",UUID.randomUUID());service.generate(user,conversation,"첫 질문",first);
        var next=service.claim(user,conversation,"다음 질문",UUID.randomUUID());service.generate(user,conversation,"다음 질문",next);
        verify(provider).answer(eq("다음 질문"),eq("GENERAL"),anyList(),argThat(h->h.stream().anyMatch(m->"첫 질문".equals(m.get("text")))));
    }
    @Test void retrieval_prioritizes_relevant_authorized_candidate() {
        var unrelated=Map.<String,Object>of("text","재무 매출");var relevant=Map.<String,Object>of("text","보안 인증 정보");
        assertEquals(relevant,ChatRetrieval.rank("보안 인증",List.of(unrelated,relevant)).getFirst());
    }
    @Test void concurrent_rooms_cannot_overbook_one_user_budget() throws Exception {
        var limited=newService(25000,500000);UUID second=(UUID)limited.create(user,company,"GENERAL",null).get("conversationId");
        var pool=Executors.newFixedThreadPool(2);
        try {
            var futures=pool.invokeAll(List.<Callable<Boolean>>of(()->{try{limited.claim(user,conversation,"q",UUID.randomUUID());return true;}catch(BusinessException e){return false;}},
                ()->{try{limited.claim(user,second,"q",UUID.randomUUID());return true;}catch(BusinessException e){return false;}}));
            int successful=0;for(var f:futures)if(f.get())successful++;assertEquals(1,successful);
            assertEquals(25000L,db.sql("SELECT reserved_units FROM ai_chat_budgets WHERE budget_key=:key").param("key","user:"+user).query(Long.class).single());
        } finally {pool.shutdownNow();}
    }
    /** Real 7.2 query + 3.12 public evidence services on the migrated schema. */
    NoticeChatQueryService noticeChat() {
        var jdbc=new NamedParameterJdbcTemplate(data);
        var joint=new a509.sai42.notice.query.NoticeJointContractReader(new a509.sai42.notice.attachment.NoticeAttachmentInventory(jdbc,new JsonMapper()));
        var query=new a509.sai42.notice.query.NoticeQueryService(members,new a509.sai42.notice.query.NoticeQueryRepository(jdbc),java.time.Clock.systemUTC(),joint);
        return new NoticeChatQueryService(query,new a509.sai42.notice.query.NoticeEvidenceService(query,jdbc,new JsonMapper()),new JsonMapper());
    }
    /** Real 002 notice row for the ai_conversations/ai_messages FKs. */
    static UUID insertNotice() {
        UUID notice=UUID.randomUUID();
        db.sql("INSERT INTO opportunity(id,source_system,first_seen_at,last_seen_at,record_status,opportunity_kind,unit_type,source_record_key,source_unit_key) VALUES(:id,'G2B',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'ACTIVE','PROCUREMENT','ANNOUNCEMENT',:key,'')")
            .param("id",notice).param("key",notice.toString()).update();
        return notice;
    }
    /** Real 003 notice revision row. */
    static UUID insertRevision(UUID notice) {
        UUID revision=UUID.randomUUID();
        db.sql("INSERT INTO opportunity_revision(id,opportunity_id,revision_no,notice_title,schema_version,structure_version,input_hash,canonical_hash,canonical_payload,input_source_refs_json,quality_state_json,overall_status,current_transition_seq,history_completeness,revision_status,finalized_at,input_components_json) VALUES(:id,:notice,1,'보안 인증 공고','1','v1','input','canonical','{}','[]','{\"collection_status\":\"SUCCEEDED\",\"extraction_status\":\"RUNNING\",\"normalization_status\":\"NOT_STARTED\",\"review_status\":\"UNREVIEWED\"}','NOT_READY',1,'COMPLETE','FINALIZED',CURRENT_TIMESTAMP,CAST(:components AS jsonb))")
            .param("id",revision).param("notice",notice).param("components",new JsonMapper().writeValueAsString(Map.of("schema","1","components",Map.of("list_item",Map.of("status","NOT_COLLECTED","content_sha256",new JsonMapper().nullNode()),"basis_amount",Map.of("status","NOT_COLLECTED","content_sha256",new JsonMapper().nullNode()),"license_limit",Map.of("status","NOT_COLLECTED","content_sha256",new JsonMapper().nullNode()),"participation_region",Map.of("status","NOT_COLLECTED","content_sha256",new JsonMapper().nullNode()))))).update();
        return revision;
    }
    @Test void real_notice_source_and_deleted_document_recheck() {
        UUID notice=insertNotice(),revision=insertRevision(notice),document=UUID.randomUUID(),span=UUID.randomUUID();
        db.sql("INSERT INTO document(id,opportunity_revision_id,source_document_key,document_role,original_name,source_refs_json,download_status,extraction_status,document_status) VALUES(:id,:revision,'test','STANDARD_NOTICE','공고서.pdf','[]','PENDING','NOT_STARTED','ACTIVE')")
            .param("id",document).param("revision",revision).update();
        db.sql("INSERT INTO evidence_span(id,document_id,span_key,quote_text,location_json,content_hash,availability_status) VALUES(:id,:document,'block-1','보안 인증 원문 근거','{\"page\":1}',encode(sha256(convert_to('보안 인증 원문 근거','UTF8')),'hex'),'AVAILABLE')")
            .param("id",span).param("document",document).update();
        var actualSources=new ChatSources(noticeChat(),new DbCompanyProfileQueryService(new NamedParameterJdbcTemplate(data),new JsonMapper()),members,new JsonMapper());
        UUID id=(UUID)service.create(user,company,"NOTICE",notice).get("conversationId");var row=service.owned(user,id,false);
        var loaded=actualSources.load(user,row);assertEquals(1,loaded.size());assertEquals(List.of(span.toString()),loaded.getFirst().get("noticeEvidenceIds"));
        var legacy=Map.<String,Object>of("evidenceId",span.toString(),"documentId",document.toString(),"version",ChatPolicy.hash("보안 인증 원문 근거"),
            "text","보안 인증 원문 근거","sourceType","NOTICE_DOCUMENT","title","공고서.pdf","location",Map.of("page",1));
        assertTrue(actualSources.stillAllowed(user,row,List.of(legacy)));
        sources=actualSources;service=newService(100000,500000);
        doAnswer(i->Map.of("text","합성 공고 근거 확인","evidence",loaded,"references",List.of(),"model",ChatPolicy.MODEL))
            .when(provider).answer(anyString(),anyString(),anyList(),anyList(),anyList());
        var claim=service.claim(user,id,"공고 근거",UUID.randomUUID());var generated=service.generate(user,id,"공고 근거",claim);
        assertEquals(loaded,generated.get("evidence"));
        var link=db.sql("SELECT evidence_span_id,quote_text FROM ai_message_evidence_links WHERE ai_message_id=:id").param("id",claim.assistant()).query().singleRow();
        assertEquals(span,link.get("evidence_span_id"));assertEquals("보안 인증 원문 근거",link.get("quote_text"));
        db.sql("UPDATE document SET document_status='DELETED',deleted_at=CURRENT_TIMESTAMP WHERE id=:id").param("id",document).update();
        assertFalse(actualSources.stillAllowed(user,row,loaded));
        assertTrue(service.delivery(user,id,claim.assistant()).isEmpty());
    }
    @Test void message_cursor_preserves_chronology_without_duplicates() {
        var first=service.claim(user,conversation,"q1",UUID.randomUUID());service.generate(user,conversation,"q1",first);
        var second=service.claim(user,conversation,"q2",UUID.randomUUID());service.generate(user,conversation,"q2",second);
        var latest=service.detail(user,conversation,null,2);assertEquals(true,latest.get("hasMoreMessages"));
        var earlier=service.detail(user,conversation,((Number)latest.get("nextMessageCursor")).longValue(),2);
        assertEquals(false,earlier.get("hasMoreMessages"));assertNotEquals(latest.get("messages"),earlier.get("messages"));
    }
    @Test void unauthorized_read_cannot_expire_someone_elses_call() {
        var claim=service.claim(user,conversation,"q",UUID.randomUUID());
        db.sql("UPDATE ai_chat_executions SET created_at=CURRENT_TIMESTAMP-INTERVAL '3 minutes' WHERE id=:id").param("id",claim.execution()).update();
        assertThrows(BusinessException.class,()->service.detail(UUID.randomUUID(),conversation));
        assertEquals("RESERVED",db.sql("SELECT execution_status FROM ai_chat_executions WHERE id=:id").param("id",claim.execution()).query(String.class).single());
    }
    @Test void outbound_delivery_rechecks_current_sources() {
        var claim=service.claim(user,conversation,"q",UUID.randomUUID());service.generate(user,conversation,"q",claim);
        assertFalse(service.delivery(user,conversation,claim.assistant()).isEmpty());
        when(sources.stillAllowed(any(),any(),any())).thenReturn(false);
        assertTrue(service.delivery(user,conversation,claim.assistant()).isEmpty());
    }
    @Test void upload_extraction_confirmation_are_separate_states() {
        UUID document=UUID.randomUUID(),run=UUID.randomUUID();
        db.sql("INSERT INTO company_documents(id,company_id,uploaded_by_user_id,document_type,original_name,uploaded_at,document_status) VALUES(:id,:company,:user,'OTHER','synthetic.pdf',CURRENT_TIMESTAMP,'UPLOADED')")
            .param("id",document).param("company",company).param("user",user).update();
        var documents=mock(a509.sai42.company.document.DocumentQueryService.class);
        var view=mock(a509.sai42.company.document.DocumentQueryService.DocumentView.class);
        when(view.documentStatus()).thenReturn("UPLOADED");when(documents.get(user,company,document)).thenReturn(view);
        var status=new ChatDocumentStatus(db,documents);
        assertEquals("NOT_REQUESTED",status.get(user,company,document).get("extractionStatus"));
        db.sql("INSERT INTO company_document_extraction_runs(id,company_document_id,run_status,attempt_no,content_version,file_hash,extraction_version,extraction_status,item_count) VALUES(:run,:doc,'SUCCEEDED',1,1,'synthetic-hash',1,'COMPLETE',0)")
            .param("run",run).param("doc",document).update();
        var result=status.get(user,company,document);
        assertEquals("SUCCEEDED",result.get("extractionStatus"));assertEquals("PENDING",result.get("confirmationStatus"));assertEquals("NOT_APPLIED",result.get("profileApplicationStatus"));
        db.sql("UPDATE company_documents SET content_version=2 WHERE id=:id").param("id",document).update();
        assertEquals("NOT_REQUESTED",status.get(user,company,document).get("extractionStatus"));
        when(documents.get(user,company,document)).thenThrow(new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
        assertThrows(BusinessException.class,()->status.get(user,company,document));
    }
    @Test void scoped_negative_statement_is_atomic_with_existing_outbox_and_replay() {
        var profiles=mock(CompanyProfileQueryService.class);
        var items=mock(a509.sai42.company.profile.supplement.ProfileItemService.class);
        var documents=mock(a509.sai42.company.document.DocumentQueryService.class);
        var mapper=new JsonMapper();
        var writer=new a509.sai42.company.outbox.CompanyOutboxWriter(new NamedParameterJdbcTemplate(data),mapper,mock(jakarta.persistence.EntityManager.class));
        var info=new ChatInformationService(db,members,profiles,items,documents,mapper,new ChatDocumentStatus(db,documents),writer);
        var claim=service.claim(user,conversation,"부족한 정보",UUID.randomUUID());service.generate(user,conversation,"부족한 정보",claim);
        var transaction=new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(data));
        var requests=transaction.execute(s->info.ensure(user,conversation,claim.assistant(),"부족한 정보"));
        UUID request=(UUID)requests.getFirst().get("requestId");
        var scope=mapper.readTree("{\"field\":\"companySize\",\"target\":\"COMPANY\",\"periodEnd\":\"2026-11-04\"}");
        var response=new ChatInformationService.Response("NOT_AVAILABLE","CONFIRMED_NOT_HELD",null,null,true,scope);
        var result=transaction.execute(s->info.respond(user,conversation,request,response));
        assertEquals("APPLIED",result.get("applicationStatus"));assertEquals(false,result.get("profileApplied"));assertEquals(true,result.get("statementRecorded"));assertNotNull(result.get("dispatchRequestId"));
        assertEquals(1L,db.sql("SELECT COUNT(*) FROM company_outbox_events WHERE company_id=:company AND trigger_type='COMPANY_INFO_RESPONSE_RECORDED'").param("company",company).query(Long.class).single());
        var replay=transaction.execute(s->info.respond(user,conversation,request,response));assertEquals(true,replay.get("replayed"));
        assertEquals(1L,db.sql("SELECT COUNT(*) FROM information_request_responses WHERE information_request_id=:id").param("id",request).query(Long.class).single());
        assertTrue(db.sql("SELECT candidate_value_json::text FROM information_request_responses WHERE information_request_id=:id").param("id",request).query(String.class).single().contains("2026-11-04"));
        verifyNoInteractions(items);
        var next=service.claim(user,conversation,"다른 부족 정보",UUID.randomUUID());service.generate(user,conversation,"다른 부족 정보",next);
        assertTrue(transaction.execute(s->info.ensure(user,conversation,next.assistant(),"다른 부족 정보")).isEmpty());
        var different=new ChatInformationService.Response("NOT_AVAILABLE","EVIDENCE_UNAVAILABLE",null,null,true,scope);
        assertThrows(BusinessException.class,()->transaction.execute(s->info.respond(user,conversation,request,different)));
    }
    @Test void finalized_notice_without_usable_body_is_unavailable_not_empty_content() {
        UUID notice=insertNotice();
        UUID room=(UUID)service.create(user,company,"NOTICE",notice).get("conversationId");
        when(sources.noticeRevision(user,notice)).thenReturn(insertRevision(notice));
        var claim=service.claim(user,room,"본문 요약",UUID.randomUUID());
        var answer=service.generate(user,room,"본문 요약",claim);
        assertEquals("UNAVAILABLE",answer.get("evidenceReadiness"));
        assertTrue(answer.get("text").toString().contains("내용이 없다는 뜻이 아닙니다"));
        verifyNoInteractions(provider);
    }
    @Test void history_source_revoked_during_generation_blocks_new_answer() {
        Map<String,Object> old=Map.of("evidenceId","profile:old","sourceType","COMPANY_PROFILE","text","old fact","title","companySize","documentId",UUID.randomUUID().toString(),"version","v1","location",Map.of());
        when(sources.load(any(),any())).thenReturn(List.of(old));
        var first=service.claim(user,conversation,"first",UUID.randomUUID());service.generate(user,conversation,"first",first);
        when(sources.load(any(),any())).thenReturn(List.of());
        var allowed=new java.util.concurrent.atomic.AtomicBoolean(true);
        when(sources.stillAllowed(any(),any(),any())).thenAnswer(i->allowed.get() || !((List<?>)i.getArgument(2)).contains(old));
        doAnswer(i->{allowed.set(false);return Map.of("text","historical fact","evidence",List.of(),"references",List.of(),"model",ChatPolicy.MODEL);})
            .when(provider).answer(anyString(),anyString(),anyList(),anyList(),anyList());
        var next=service.claim(user,conversation,"next",UUID.randomUUID());
        assertThrows(BusinessException.class,()->service.generate(user,conversation,"next",next));
        assertEquals("",db.sql("SELECT body_text FROM ai_messages WHERE id=:id").param("id",next.assistant()).query(String.class).single());
    }
    @Test void inherited_history_dependencies_are_rechecked_before_delivery_and_replay() {
        Map<String,Object> old=Map.of("evidenceId","profile:old","sourceType","COMPANY_PROFILE","text","old fact","title","companySize","documentId",UUID.randomUUID().toString(),"version","v1","location",Map.of());
        when(sources.load(any(),any())).thenReturn(List.of(old));
        var first=service.claim(user,conversation,"first",UUID.randomUUID());service.generate(user,conversation,"first",first);
        when(sources.load(any(),any())).thenReturn(List.of());
        UUID key=UUID.randomUUID();var next=service.claim(user,conversation,"next",key);service.generate(user,conversation,"next",next);
        when(sources.stillAllowed(any(),any(),any())).thenAnswer(i->!((List<?>)i.getArgument(2)).contains(old));
        assertTrue(service.delivery(user,conversation,next.assistant()).isEmpty());
        assertTrue(service.claim(user,conversation,"next",key).result().isEmpty());
    }
    @Test void already_revoked_history_is_omitted_and_fresh_conversation_can_continue() {
        Map<String,Object> old=Map.of("evidenceId","profile:old","sourceType","COMPANY_PROFILE","text","old fact","title","companySize","documentId",UUID.randomUUID().toString(),"version","v1","location",Map.of());
        when(sources.load(any(),any())).thenReturn(List.of(old));
        var first=service.claim(user,conversation,"first",UUID.randomUUID());service.generate(user,conversation,"first",first);
        when(sources.load(any(),any())).thenReturn(List.of());
        when(sources.stillAllowed(any(),any(),any())).thenAnswer(i->!((List<?>)i.getArgument(2)).contains(old));
        doAnswer(i->{
            assertTrue(((List<Map<String,Object>>)i.getArgument(3)).stream().noneMatch(m->"ASSISTANT".equals(m.get("role"))));
            return Map.of("text","fresh answer","evidence",List.of(),"references",List.of(),"model",ChatPolicy.MODEL);
        }).when(provider).answer(anyString(),anyString(),anyList(),anyList(),anyList());
        var next=service.claim(user,conversation,"next",UUID.randomUUID());
        assertEquals("fresh answer",service.generate(user,conversation,"next",next).get("text"));
        assertFalse(service.delivery(user,conversation,next.assistant()).isEmpty());
    }
}
