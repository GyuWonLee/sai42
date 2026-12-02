package a509.sai42.conversation;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Actual all-migration PostgreSQL + actual published BE3 analysis and NOTICE cancellation SQL. */
class ConversationInvalidationConcurrencyTest {
    ConversationPersistenceTest f;
    ChatBe3InvalidationFixture.Scenario s;
    TransactionTemplate tx;
    @BeforeAll static void database() throws Exception {ConversationPersistenceTest.database();}
    @BeforeEach void setup() {
        f=new ConversationPersistenceTest();f.setup();
        tx=new TransactionTemplate(new DataSourceTransactionManager(f.data));
        s=ChatBe3InvalidationFixture.published(f.data);
        f.company=s.company();
        UUID parent=f.db.sql("SELECT opportunity_id FROM opportunity_revision WHERE id=:id").param("id",s.parentRevision()).query(UUID.class).single();
        f.conversation=(UUID)f.service.create(f.user,f.company,"NOTICE",parent).get("conversationId");
        when(f.sources.noticeRevision(f.user,parent)).thenReturn(s.parentRevision());
        when(f.sources.load(any(),any())).thenReturn(List.of(Map.of("evidenceId",UUID.randomUUID().toString(),"sourceType","NOTICE_DOCUMENT","text","public fixture","title","notice","documentId",UUID.randomUUID().toString(),"version","v1","location",Map.of())));
    }
    int invalidate() {
        return f.db.sql("SELECT sp_invalidate_analyses(:event,'NOTICE_CANCELLED','NOTICE',CAST(:notice AS text),CAST(NULL AS uuid),'BE2',CURRENT_TIMESTAMP,CAST(NULL AS text))")
            .param("event",UUID.randomUUID()).param("notice",s.unit().toString()).query(Integer.class).single();
    }
    void waitForBlocked(String queryPart) {
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
        while(System.nanoTime()<until) {
            long waiting=f.db.sql("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND pid<>pg_backend_pid() AND wait_event_type='Lock' AND query LIKE :pattern")
                .param("pattern","%"+queryPart+"%").query(Long.class).single();
            if(waiting>0)return;
            Thread.yield();
        }
        fail("expected PostgreSQL lock wait: "+queryPart);
    }
    void invalidated() {
        assertEquals("INVALIDATED",f.db.sql("SELECT current_validity FROM company_opportunity_analyses WHERE id=:id").param("id",s.analysis()).query(String.class).single());
    }
    @Test void cancellation_first_save_waits_on_revision_without_holding_company() throws Exception {
        var providerEntered=new CountDownLatch(1);var returnProvider=new CountDownLatch(1);
        var upperLocked=new CountDownLatch(1);var finishCancellation=new CountDownLatch(1);
        var pool=Executors.newFixedThreadPool(2);
        doAnswer(i->{providerEntered.countDown();assertTrue(returnProvider.await(8,TimeUnit.SECONDS));return Map.of("text","answer","model",ChatPolicy.MODEL,"evidence",List.of(),"references",List.of());})
            .when(f.provider).answer(anyString(),anyString(),anyList(),anyList(),anyList());
        var c=f.service.claim(f.user,f.conversation,"question",UUID.randomUUID());
        try {
            var save=pool.submit(()->f.service.generate(f.user,f.conversation,"question",c));
            assertTrue(providerEntered.await(5,TimeUnit.SECONDS));
            var cancellation=pool.submit(()->tx.execute(t->{
                f.db.sql("SELECT fn_be3_lock_revision_chain(ARRAY[CAST(:id AS uuid)],true)").param("id",s.unitRevision()).query().singleRow();
                upperLocked.countDown();
                try {assertTrue(finishCancellation.await(8,TimeUnit.SECONDS));}catch(InterruptedException e){throw new RuntimeException(e);}
                return invalidate();
            }));
            assertTrue(upperLocked.await(5,TimeUnit.SECONDS));returnProvider.countDown();waitForBlocked("WITH RECURSIVE chain");
            // Original company-first implementation would retain this lock while waiting for revision.
            tx.executeWithoutResult(t->f.db.sql("SELECT id FROM companies WHERE id=:id FOR UPDATE NOWAIT").param("id",f.company).query(UUID.class).single());
            finishCancellation.countDown();assertEquals(1,cancellation.get(8,TimeUnit.SECONDS));save.get(8,TimeUnit.SECONDS);invalidated();
            assertEquals(s.parentRevision(),f.db.sql("SELECT opportunity_revision_id FROM ai_messages WHERE id=:id").param("id",c.assistant()).query(UUID.class).single());
            verify(f.provider,times(1)).answer(anyString(),anyString(),anyList(),anyList(),anyList());
        } finally {returnProvider.countDown();finishCancellation.countDown();pool.shutdownNow();}
    }
    @Test void save_first_actual_cancellation_waits_then_invalidates() throws Exception {
        var savedGate=new CountDownLatch(1);var releaseSave=new CountDownLatch(1);var returned=new AtomicBoolean();
        var pool=Executors.newFixedThreadPool(2);
        doAnswer(i->{returned.set(true);return Map.of("text","answer","model",ChatPolicy.MODEL,"evidence",List.of(),"references",List.of());})
            .when(f.provider).answer(anyString(),anyString(),anyList(),anyList(),anyList());
        when(f.sources.stillAllowed(any(),any(),any())).thenAnswer(i->{
            if(returned.get()){savedGate.countDown();assertTrue(releaseSave.await(8,TimeUnit.SECONDS));}return true;
        });
        var c=f.service.claim(f.user,f.conversation,"question",UUID.randomUUID());
        try {
            var save=pool.submit(()->f.service.generate(f.user,f.conversation,"question",c));assertTrue(savedGate.await(5,TimeUnit.SECONDS));
            var cancellation=pool.submit(()->tx.execute(t->invalidate()));waitForBlocked("sp_invalidate_analyses");
            releaseSave.countDown();save.get(8,TimeUnit.SECONDS);assertEquals(1,cancellation.get(8,TimeUnit.SECONDS));invalidated();
        } finally {releaseSave.countDown();pool.shutdownNow();}
    }
    @Test void notice_creation_waits_before_company_when_cancellation_owns_upper_locks() throws Exception {
        var upperLocked=new CountDownLatch(1);var finishCancellation=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
        UUID parent=f.db.sql("SELECT opportunity_id FROM opportunity_revision WHERE id=:id").param("id",s.parentRevision()).query(UUID.class).single();
        // Create a fresh NOTICE conversation rather than reopen the existing one.
        f.db.sql("UPDATE ai_conversations SET conversation_status='CLOSED' WHERE id=:id").param("id",f.conversation).update();
        try {
            var cancellation=pool.submit(()->tx.execute(t->{
                f.db.sql("SELECT fn_be3_lock_revision_chain(ARRAY[CAST(:id AS uuid)],true)").param("id",s.unitRevision()).query().singleRow();upperLocked.countDown();
                try{assertTrue(finishCancellation.await(8,TimeUnit.SECONDS));}catch(InterruptedException e){throw new RuntimeException(e);}
                return invalidate();
            }));
            assertTrue(upperLocked.await(5,TimeUnit.SECONDS));
            var creation=pool.submit(()->f.service.create(f.user,f.company,"NOTICE",parent));waitForBlocked("FROM opportunity WHERE id=");
            tx.executeWithoutResult(t->f.db.sql("SELECT id FROM companies WHERE id=:id FOR UPDATE NOWAIT").param("id",f.company).query(UUID.class).single());
            finishCancellation.countDown();assertEquals(1,cancellation.get(8,TimeUnit.SECONDS));assertTrue((Boolean)creation.get(8,TimeUnit.SECONDS).get("created"));invalidated();
        } finally {finishCancellation.countDown();pool.shutdownNow();}
    }
    @Test void slow_socket_after_admission_does_not_block_actual_cancellation_or_company_purge() throws Exception {
        var c=f.service.claim(f.user,f.conversation,"question",UUID.randomUUID());f.service.generate(f.user,f.conversation,"question",c);
        var queue=new ConversationDeliveryQueue();assertTrue(f.service.admitDelivery(f.user,f.conversation,c.assistant(),queue,List.of()));
        var batch=queue.takeBatch();assertFalse(batch.isEmpty());
        var sending=new CountDownLatch(1);var releaseSocket=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
        try {
            var socket=pool.submit(()->{sending.countDown();assertTrue(releaseSocket.await(8,TimeUnit.SECONDS));return batch;});
            assertTrue(sending.await(5,TimeUnit.SECONDS));
            var cleanup=pool.submit(()->tx.execute(t->{assertEquals(1,invalidate());return new ConversationPurgeService(f.db).purgeCompanyConversations(f.company);}));
            assertEquals(1,cleanup.get(3,TimeUnit.SECONDS).conversations());assertFalse(socket.isDone());invalidated();
            var rejected=new ConversationDeliveryQueue();assertThrows(RuntimeException.class,()->f.service.admitDelivery(f.user,f.conversation,c.assistant(),rejected,List.of()));
            assertTrue(rejected.takeBatch().isEmpty());
            releaseSocket.countDown();assertFalse(socket.get(5,TimeUnit.SECONDS).isEmpty());
        } finally {releaseSocket.countDown();pool.shutdownNow();}
    }
}
