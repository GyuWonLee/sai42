package a509.sai42.conversation;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class ConversationReadLockTest {
    ConversationPersistenceTest f;
    TransactionTemplate tx;
    @BeforeAll static void database() throws Exception {ConversationPersistenceTest.database();}
    @BeforeEach void setup(){f=new ConversationPersistenceTest();f.setup();tx=new TransactionTemplate(new DataSourceTransactionManager(f.data));}
    @Test void list_detail_delivery_share_scope_locks_but_still_conflict_with_be1_for_update() throws Exception {
        var c=f.service.claim(f.user,f.conversation,"question",UUID.randomUUID());f.service.generate(f.user,f.conversation,"question",c);
        for(String operation:List.of("list","detail","delivery")) {
            var readHeld=new CountDownLatch(1);var releaseRead=new CountDownLatch(1);var pool=Executors.newSingleThreadExecutor();
            try {
                var read=pool.submit(()->tx.execute(t->{
                    switch(operation) {
                        case "list" -> f.service.list(f.user,f.company,null,null,10);
                        case "detail" -> f.service.detail(f.user,f.conversation);
                        default -> f.service.delivery(f.user,f.conversation,c.assistant());
                    }
                    readHeld.countDown();
                    try{assertTrue(releaseRead.await(8,TimeUnit.SECONDS));}catch(InterruptedException e){throw new RuntimeException(e);}
                    return true;
                }));
                assertTrue(readHeld.await(5,TimeUnit.SECONDS));
                tx.executeWithoutResult(t->{
                    f.db.sql("SELECT id FROM users WHERE id=:id FOR KEY SHARE NOWAIT").param("id",f.user).query(UUID.class).single();
                    f.db.sql("SELECT id FROM companies WHERE id=:id FOR KEY SHARE NOWAIT").param("id",f.company).query(UUID.class).single();
                });
                for(String table:List.of("users","companies")) {
                    var conflict=assertThrows(org.springframework.dao.DataAccessException.class,()->tx.execute(t->f.db.sql("SELECT id FROM "+table+" WHERE id=:id FOR UPDATE NOWAIT").param("id",table.equals("users")?f.user:f.company).query(UUID.class).single()),operation+" "+table);
                    assertInstanceOf(java.sql.SQLException.class,conflict.getMostSpecificCause());
                    assertEquals("55P03",((java.sql.SQLException)conflict.getMostSpecificCause()).getSQLState());
                }
                releaseRead.countDown();assertTrue(read.get(5,TimeUnit.SECONDS));
            } finally {releaseRead.countDown();pool.shutdownNow();}
        }
    }
    @Test void admission_rejects_outer_transaction_and_never_leaves_a_batch() {
        var c=f.service.claim(f.user,f.conversation,"question",UUID.randomUUID());f.service.generate(f.user,f.conversation,"question",c);
        var q=new ConversationDeliveryQueue();
        assertThrows(IllegalStateException.class,()->tx.execute(t->f.service.admitDelivery(f.user,f.conversation,c.assistant(),q,List.of())));
        assertTrue(q.takeBatch().isEmpty());
    }
}
