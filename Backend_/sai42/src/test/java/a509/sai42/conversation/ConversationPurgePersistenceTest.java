package a509.sai42.conversation;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import tools.jackson.databind.json.JsonMapper;

/** Actual PostgreSQL, all baseline migrations + C candidate. Only provider and membership are synthetic. */
class ConversationPurgePersistenceTest {
    ConversationPersistenceTest f;
    ConversationPurgeService purge;
    TransactionTemplate tx;
    @BeforeAll static void database() throws Exception {ConversationPersistenceTest.database();}
    @BeforeEach void setup() {
        f=new ConversationPersistenceTest();f.setup();
        var tm=new DataSourceTransactionManager(f.data);tx=new TransactionTemplate(tm);
        var proxy=new ProxyFactory(new ConversationPurgeService(f.db));proxy.setProxyTargetClass(true);
        proxy.addAdvice(new TransactionInterceptor(tm,new AnnotationTransactionAttributeSource()));
        purge=(ConversationPurgeService)proxy.getProxy();
    }
    ConversationPurgeService.Result userPurge(){return tx.execute(t->purge.purgeUserConversations(f.user));}
    long scalar(String sql){return f.db.sql(sql).param("id",f.conversation).query(Long.class).single();}
    long budget(){return f.db.sql("SELECT reserved_units FROM ai_chat_budgets WHERE budget_key=:key").param("key","user:"+f.user).query(Long.class).single();}
    String state(UUID execution){return f.db.sql("SELECT execution_status FROM ai_chat_executions WHERE id=:id").param("id",execution).query(String.class).single();}
    Map<String,Object> answer(long input,long output){return Map.of("text","SYNTHETIC_PRIVATE_314 answer","model",ChatPolicy.MODEL,"evidence",List.of(),"references",List.of(),"usage",Map.of("inputTokens",input,"outputTokens",output));}
    void noBody(){
        assertEquals(0,scalar("SELECT count(*) FROM ai_messages WHERE ai_conversation_id=:id AND (body_text<>'' OR input_snapshot_json IS NOT NULL OR references_json IS NOT NULL OR analysis_id IS NOT NULL OR company_profile_revision_id IS NOT NULL OR opportunity_revision_id IS NOT NULL)"));
        assertEquals(0,scalar("SELECT count(*) FROM ai_chat_executions WHERE conversation_id=:id AND (source_snapshot_json IS NOT NULL OR result_json IS NOT NULL)"));
        assertEquals(0,scalar("SELECT count(*) FROM ai_conversations WHERE id=:id AND (title IS NOT NULL OR content_purged_at IS NULL OR conversation_status<>'CLOSED')"));
        for(String table:List.of("ai_conversations","ai_messages","ai_chat_executions")) {
            String field=table.equals("ai_conversations")?"id":table.equals("ai_messages")?"ai_conversation_id":"conversation_id";
            assertEquals(0,scalar("SELECT count(*) FROM "+table+" t WHERE "+field+"=:id AND to_jsonb(t)::text LIKE '%SYNTHETIC_PRIVATE_314%'"),table);
        }
        for(String table:List.of("ai_message_evidence_links","information_requests"))
            assertEquals(0,scalar("SELECT count(*) FROM "+table+" WHERE ai_message_id IN (SELECT id FROM ai_messages WHERE ai_conversation_id=:id)"),table);

    }
    void waitLock() {
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
        while(System.nanoTime()<until) {
            if(f.db.sql("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock' AND pid<>pg_backend_pid()").query(Long.class).single()>0)return;
            Thread.yield();
        }
        fail("contending transaction never reached an actual PostgreSQL lock wait");
    }
    @Test void mandatory_transaction_and_null_scope() {
        assertThrows(org.springframework.transaction.IllegalTransactionStateException.class,()->purge.purgeUserConversations(f.user));
        assertThrows(NullPointerException.class,()->tx.execute(t->purge.purgeCompanyConversations(null)));
    }
    @Test void user_scope_copies_zero_other_member_company_public_preserved_idempotent() {
        var b=new ConversationPersistenceTest();b.setup();
        UUID sameCompanyB=(UUID)b.service.create(b.user,f.company,"GENERAL",null).get("conversationId");
        var bc=b.service.claim(b.user,sameCompanyB,"KEEP_MEMBER_B",UUID.randomUUID());
        b.service.claim(b.user,b.conversation,"KEEP_OTHER_COMPANY",UUID.randomUUID());
        UUID notice=f.insertNotice();
        var c=f.service.claim(f.user,f.conversation,"SYNTHETIC_PRIVATE_314 question",UUID.randomUUID());
        f.service.generate(f.user,f.conversation,"SYNTHETIC_PRIVATE_314 question",c);
        f.db.sql("UPDATE ai_chat_executions SET source_snapshot_json='SYNTHETIC_PRIVATE_314',result_json='SYNTHETIC_PRIVATE_314' WHERE id=:id").param("id",c.execution()).update();
        f.db.sql("UPDATE ai_messages SET input_snapshot_json='{\"raw\":\"SYNTHETIC_PRIVATE_314\"}',references_json='[\"SYNTHETIC_PRIVATE_314\"]' WHERE id=:id").param("id",c.assistant()).update();
        UUID request=UUID.randomUUID();
        f.db.sql("INSERT INTO information_requests(id,ai_message_id,field_code,title,reason_text,allowed_evidence_json,target_refs_json,request_status,requested_at) VALUES(:id,:m,'test','SYNTHETIC_PRIVATE_314','SYNTHETIC_PRIVATE_314','{\"raw\":\"SYNTHETIC_PRIVATE_314\"}','[\"SYNTHETIC_PRIVATE_314\"]','OPEN',CURRENT_TIMESTAMP)").param("id",request).param("m",c.assistant()).update();
        f.db.sql("INSERT INTO information_request_responses(id,information_request_id,respondent_user_id,response_type,candidate_value_json,confirmation_status,application_status,responded_at,reason_text) VALUES(:id,:r,:u,'UNKNOWN','{\"raw\":\"SYNTHETIC_PRIVATE_314\"}','PENDING','NOT_APPLICABLE',CURRENT_TIMESTAMP,'SYNTHETIC_PRIVATE_314')").param("id",UUID.randomUUID()).param("r",request).param("u",f.user).update();
        var result=userPurge();assertEquals(1,result.conversations());assertEquals(2,result.messages());assertEquals(1,result.requests());assertEquals(1,result.responses());noBody();
        assertEquals(0,userPurge().conversations());
        assertEquals("KEEP_MEMBER_B",f.db.sql("SELECT body_text FROM ai_messages WHERE id=:id").param("id",f.db.sql("SELECT user_message_id FROM ai_chat_executions WHERE id=:id").param("id",bc.execution()).query(UUID.class).single()).query(String.class).single());
        assertFalse(b.service.detail(b.user,b.conversation).isEmpty());
        assertEquals(1,f.db.sql("SELECT count(*) FROM opportunity WHERE id=:id").param("id",notice).query(Long.class).single());
        assertThrows(RuntimeException.class,()->f.service.detail(f.user,f.conversation));
        assertThrows(RuntimeException.class,()->f.service.delivery(f.user,f.conversation,c.assistant()));
        assertThrows(RuntimeException.class,()->f.service.claim(f.user,f.conversation,"SYNTHETIC_PRIVATE_314 question",UUID.randomUUID()));
        assertTrue(((List<?>)f.service.list(f.user,f.company,null,null,100).get("items")).isEmpty());
    }
    @Test void company_scope_and_reconnection_cannot_restore_tombstone() {
        var c=f.service.claim(f.user,f.conversation,"private",UUID.randomUUID());
        var other=new ConversationPersistenceTest();other.setup();other.service.claim(other.user,other.conversation,"publicly unrelated",UUID.randomUUID());
        assertEquals(1,tx.execute(t->purge.purgeCompanyConversations(f.company)).conversations());noBody();
        assertFalse(other.service.detail(other.user,other.conversation).isEmpty());
        assertThrows(RuntimeException.class,()->f.newService(100000,500000).claim(f.user,f.conversation,"private",UUID.randomUUID()));
        UUID fresh=(UUID)f.service.create(f.user,f.company,"GENERAL",null).get("conversationId");assertNotEquals(f.conversation,fresh);
        assertTrue(((List<?>)f.service.detail(f.user,fresh).get("messages")).isEmpty());
    }
    @Test void claim_purge_generate_zero_send_and_no_double_refund() {
        UUID key=UUID.randomUUID();var c=f.service.claim(f.user,f.conversation,"private",key);assertEquals(25000,budget());
        userPurge();assertEquals(0,budget());
        assertThrows(RuntimeException.class,()->f.service.generate(f.user,f.conversation,"private",c));
        assertThrows(RuntimeException.class,()->f.service.claim(f.user,f.conversation,"private",key));
        userPurge();assertEquals(0,budget());verifyNoInteractions(f.provider);noBody();
    }
    @Test void preparation_purge_then_send_gate_rechecks() throws Exception {
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var pool=Executors.newSingleThreadExecutor();
        when(f.sources.load(any(),any())).thenAnswer(i->{entered.countDown();assertTrue(release.await(8,TimeUnit.SECONDS));return List.of();});
        var c=f.service.claim(f.user,f.conversation,"private",UUID.randomUUID());
        try {var work=pool.submit(()->assertThrows(RuntimeException.class,()->f.service.generate(f.user,f.conversation,"private",c)));
            assertTrue(entered.await(5,TimeUnit.SECONDS));userPurge();release.countDown();work.get(8,TimeUnit.SECONDS);
            verifyNoInteractions(f.provider);assertEquals(0,budget());noBody();
        }finally{release.countDown();pool.shutdownNow();}
    }
    @Test void sent_purge_response_preserves_actual_cost_no_result_or_replay() throws Exception {
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var pool=Executors.newSingleThreadExecutor();
        doAnswer(i->{entered.countDown();assertTrue(release.await(8,TimeUnit.SECONDS));return answer(12,8);}).when(f.provider).answer(anyString(),anyString(),anyList(),anyList(),anyList());
        var c=f.service.claim(f.user,f.conversation,"private",UUID.randomUUID());
        try {var work=pool.submit(()->assertThrows(RuntimeException.class,()->f.service.generate(f.user,f.conversation,"private",c)));
            assertTrue(entered.await(5,TimeUnit.SECONDS));userPurge();assertEquals(25000,budget());assertEquals("UNKNOWN",state(c.execution()));
            release.countDown();work.get(8,TimeUnit.SECONDS);assertEquals(20,budget());userPurge();assertEquals(20,budget());noBody();
            assertEquals(20,f.db.sql("SELECT charged_units FROM ai_chat_executions WHERE id=:id").param("id",c.execution()).query(Long.class).single());
            verify(f.provider,times(1)).answer(anyString(),anyString(),anyList(),anyList(),anyList());
        }finally{release.countDown();pool.shutdownNow();}
    }
    @Test void duplicate_generate_claim_has_one_provider_send() throws Exception {
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var pool=Executors.newSingleThreadExecutor();
        doAnswer(i->{entered.countDown();assertTrue(release.await(8,TimeUnit.SECONDS));return answer(1,2);}).when(f.provider).answer(anyString(),anyString(),anyList(),anyList(),anyList());
        var c=f.service.claim(f.user,f.conversation,"private",UUID.randomUUID());
        try {var first=pool.submit(()->f.service.generate(f.user,f.conversation,"private",c));assertTrue(entered.await(5,TimeUnit.SECONDS));
            assertTrue(f.service.generate(f.user,f.conversation,"private",c).isEmpty());release.countDown();first.get(8,TimeUnit.SECONDS);
            assertEquals(3,budget());verify(f.provider,times(1)).answer(anyString(),anyString(),anyList(),anyList(),anyList());
        }finally{release.countDown();pool.shutdownNow();}
    }
    @Test void result_save_holds_lock_purge_waits_then_erases() throws Exception {
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var returned=new AtomicBoolean();var pool=Executors.newFixedThreadPool(2);
        doAnswer(i->{returned.set(true);return answer(2,3);}).when(f.provider).answer(anyString(),anyString(),anyList(),anyList(),anyList());
        when(f.sources.stillAllowed(any(),any(),any())).thenAnswer(i->{if(returned.get()){entered.countDown();assertTrue(release.await(8,TimeUnit.SECONDS));}return true;});
        var c=f.service.claim(f.user,f.conversation,"private",UUID.randomUUID());
        try {var save=pool.submit(()->f.service.generate(f.user,f.conversation,"private",c));assertTrue(entered.await(5,TimeUnit.SECONDS));
            var cleanup=pool.submit(()->userPurge());waitLock();release.countDown();save.get(8,TimeUnit.SECONDS);cleanup.get(8,TimeUnit.SECONDS);noBody();assertEquals(5,budget());
        }finally{release.countDown();pool.shutdownNow();}
    }
    @Test void sse_admission_before_purge_may_arrive_late_but_new_admission_is_blocked() throws Exception {
        var c=f.service.claim(f.user,f.conversation,"private",UUID.randomUUID());f.service.generate(f.user,f.conversation,"private",c);
        var queue=new ConversationDeliveryQueue();
        assertTrue(f.service.admitDelivery(f.user,f.conversation,c.assistant(),queue,List.of()));
        var batch=queue.takeBatch();
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
        try {
            var socket=pool.submit(()->{entered.countDown();assertTrue(release.await(8,TimeUnit.SECONDS));return batch;});
            assertTrue(entered.await(5,TimeUnit.SECONDS));
            // A network write may stay blocked while the same company's purge commits.
            var cleanup=pool.submit(()->tx.execute(t->purge.purgeCompanyConversations(f.company)));
            assertEquals(1,cleanup.get(3,TimeUnit.SECONDS).conversations());assertFalse(socket.isDone());noBody();
            var rejected=new ConversationDeliveryQueue();
            assertThrows(RuntimeException.class,()->f.service.admitDelivery(f.user,f.conversation,c.assistant(),rejected,List.of()));
            assertTrue(rejected.takeBatch().isEmpty());
            release.countDown();assertFalse(socket.get(5,TimeUnit.SECONDS).isEmpty());
        } finally {release.countDown();pool.shutdownNow();}
    }
    @Test void transaction_failure_rolls_back_scrub_and_budget_and_tombstone() {
        f.service.claim(f.user,f.conversation,"private",UUID.randomUUID());
        assertThrows(IllegalStateException.class,()->tx.execute(t->{purge.purgeUserConversations(f.user);throw new IllegalStateException("synthetic rollback");}));
        assertEquals(25000,budget());assertEquals(1,scalar("SELECT count(*) FROM ai_messages WHERE ai_conversation_id=:id AND body_text='private'"));
        assertEquals(0,scalar("SELECT count(*) FROM ai_conversations WHERE id=:id AND content_purged_at IS NOT NULL"));userPurge();noBody();
    }
    @Test void actual_fk_blocks_physical_message_delete_but_scrub_succeeds() {
        var c=f.service.claim(f.user,f.conversation,"private",UUID.randomUUID());
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->f.db.sql("DELETE FROM ai_messages WHERE id=:id").param("id",c.assistant()).update());
        userPurge();noBody();
        assertEquals(1,f.db.sql("SELECT count(*) FROM pg_constraint WHERE connamespace=current_schema()::regnamespace AND conname='fk_ai_messages_analysis' AND confdeltype='r'").query(Long.class).single());
    }
    @Test void actual_usage_above_reservation_kept_invalid_answer_still_charged() {
        doReturn(Map.of("text","api_key=synthetic-invalid","model",ChatPolicy.MODEL,"usage",Map.of("inputTokens",26000,"outputTokens",7))).when(f.provider).answer(anyString(),anyString(),anyList(),anyList(),anyList());
        var c=f.service.claim(f.user,f.conversation,"private",UUID.randomUUID());assertThrows(RuntimeException.class,()->f.service.generate(f.user,f.conversation,"private",c));assertEquals(26007,budget());userPurge();assertEquals(26007,budget());noBody();
    }
    @Test void cancel_and_expire_unsent_release_once_unknown_never_retries() {
        UUID key=UUID.randomUUID();var c=f.service.claim(f.user,f.conversation,"private",key);f.service.cancel(f.user,f.conversation,key);f.service.cancel(f.user,f.conversation,key);assertEquals(0,budget());
        var next=f.service.claim(f.user,f.conversation,"next",UUID.randomUUID());
        f.db.sql("UPDATE ai_chat_executions SET created_at=CURRENT_TIMESTAMP-INTERVAL '3 minutes' WHERE id=:id").param("id",next.execution()).update();
        f.service.detail(f.user,f.conversation);assertEquals("UNKNOWN",state(next.execution()));assertEquals(0,budget());
        assertTrue(f.service.generate(f.user,f.conversation,"next",next).isEmpty());verifyNoInteractions(f.provider);
    }
    @Test void citation_removed_public_original_preserved_and_touch_trigger_runs() {
        UUID notice=f.insertNotice(),revision=f.insertRevision(notice),doc=UUID.randomUUID(),span=UUID.randomUUID();
        f.db.sql("INSERT INTO document(id,opportunity_revision_id,source_document_key,document_role,original_name,source_refs_json,download_status,extraction_status,document_status) VALUES(:id,:r,'c314','STANDARD_NOTICE','public.pdf','[]','PENDING','NOT_STARTED','ACTIVE')").param("id",doc).param("r",revision).update();
        f.db.sql("INSERT INTO evidence_span(id,document_id,span_key,quote_text,location_json,content_hash,availability_status) VALUES(:id,:d,'public','PUBLIC_ORIGINAL_314','{}',encode(sha256(convert_to('PUBLIC_ORIGINAL_314','UTF8')),'hex'),'AVAILABLE')").param("id",span).param("d",doc).update();
        var c=f.service.claim(f.user,f.conversation,"SYNTHETIC_PRIVATE_314",UUID.randomUUID());
        f.db.sql("INSERT INTO ai_message_evidence_links(ai_message_id,evidence_span_id,citation_order,quote_text,location_json) VALUES(:id,:span,0,'SYNTHETIC_PRIVATE_314','{\"raw\":\"SYNTHETIC_PRIVATE_314\"}')").param("id",c.assistant()).param("span",span).update();
        f.db.sql("UPDATE ai_conversations SET updated_at='2000-01-01' WHERE id=:id").param("id",f.conversation).update();
        assertEquals(1,userPurge().citations());noBody();
        assertEquals(0,scalar("SELECT count(*) FROM ai_message_evidence_links WHERE ai_message_id IN (SELECT id FROM ai_messages WHERE ai_conversation_id=:id)"));
        assertEquals("PUBLIC_ORIGINAL_314",f.db.sql("SELECT quote_text FROM evidence_span WHERE id=:id").param("id",span).query(String.class).single());
        assertEquals(1,scalar("SELECT count(*) FROM ai_conversations WHERE id=:id AND updated_at>='2026-01-01'"));
    }
    @Test void trigger_failure_inside_purge_rolls_back_all_writes() {
        f.service.claim(f.user,f.conversation,"private",UUID.randomUUID());
        f.db.sql("CREATE FUNCTION c314_reject_purge() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'C314_SYNTHETIC_FAILURE'; END $$").update();
        f.db.sql("CREATE TRIGGER c314_reject BEFORE UPDATE ON ai_conversations FOR EACH ROW WHEN (NEW.id='"+f.conversation+"'::uuid AND NEW.content_purged_at IS NOT NULL) EXECUTE FUNCTION c314_reject_purge()").update();
        try {assertThrows(RuntimeException.class,()->userPurge());assertEquals(25000,budget());
            assertEquals(1,scalar("SELECT count(*) FROM ai_messages WHERE ai_conversation_id=:id AND body_text='private'"));
            assertEquals(0,scalar("SELECT count(*) FROM ai_conversations WHERE id=:id AND content_purged_at IS NOT NULL"));
        }finally {f.db.sql("DROP TRIGGER c314_reject ON ai_conversations").update();f.db.sql("DROP FUNCTION c314_reject_purge()").update();}
        userPurge();noBody();
    }
    @Test void current_database_user_state_blocks_generation_even_if_boundary_is_stale() {
        var c=f.service.claim(f.user,f.conversation,"private",UUID.randomUUID());
        f.db.sql("UPDATE users SET account_status='WITHDRAWN',withdrawn_at=CURRENT_TIMESTAMP WHERE id=:id").param("id",f.user).update();
        assertThrows(RuntimeException.class,()->f.service.generate(f.user,f.conversation,"private",c));verifyNoInteractions(f.provider);
        userPurge();assertEquals(0,budget());noBody();
    }
    @Test void revoked_membership_before_send_blocks_provider_and_refunds_unsent() throws Exception {
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var pool=Executors.newSingleThreadExecutor();
        when(f.sources.load(any(),any())).thenAnswer(i->{entered.countDown();assertTrue(release.await(8,TimeUnit.SECONDS));return List.of();});
        var c=f.service.claim(f.user,f.conversation,"private",UUID.randomUUID());
        try {var work=pool.submit(()->assertThrows(RuntimeException.class,()->f.service.generate(f.user,f.conversation,"private",c)));
            assertTrue(entered.await(5,TimeUnit.SECONDS));
            when(f.members.requireConnectedMember(f.user,f.company)).thenThrow(new a509.sai42.common.exception.BusinessException(a509.sai42.common.exception.CommonErrorCode.COMPANY_ACCESS_DENIED));
            release.countDown();work.get(8,TimeUnit.SECONDS);assertEquals(0,budget());verifyNoInteractions(f.provider);
        }finally{release.countDown();pool.shutdownNow();}
    }
    @Test void catalog_export_actual_constraints_and_triggers() throws Exception {
        var result=new LinkedHashMap<String,Object>();
        result.put("constraints",f.db.sql("SELECT conrelid::regclass::text AS table_name,conname,contype,pg_get_constraintdef(oid) AS definition FROM pg_constraint WHERE connamespace=current_schema()::regnamespace AND (conrelid IN ('ai_conversations'::regclass,'ai_messages'::regclass,'ai_message_evidence_links'::regclass,'ai_chat_executions'::regclass,'ai_chat_budgets'::regclass,'information_requests'::regclass,'information_request_responses'::regclass) OR confrelid IN ('ai_messages'::regclass,'ai_conversations'::regclass,'information_requests'::regclass)) ORDER BY conrelid::regclass::text,conname").query().listOfRows());
        result.put("triggers",f.db.sql("SELECT event_object_table,trigger_name,action_statement FROM information_schema.triggers WHERE trigger_schema=current_schema() AND event_object_table IN ('ai_messages','ai_conversations','ai_chat_executions','ai_message_evidence_links','information_requests','information_request_responses') ORDER BY event_object_table,trigger_name").query().listOfRows());
        assertFalse(((List<?>)result.get("constraints")).isEmpty());
        assertFalse(((List<?>)result.get("triggers")).isEmpty());
    }
}
