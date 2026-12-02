package a509.sai42.conversation;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real PostgreSQL and actual async worker + service; provider and membership remain local mocks. */
class ConversationStreamPersistenceTest {
    ConversationPersistenceTest fixture;
    ConversationStream streams;
    final CountDownLatch gate=new CountDownLatch(1);

    @BeforeAll static void database() throws Exception {ConversationPersistenceTest.database();}
    @BeforeEach void setup() {
        fixture=new ConversationPersistenceTest();fixture.setup();
        var information=mock(ChatInformationService.class);
        when(information.ensure(any(),any(),any(),anyString())).thenReturn(List.of());
        streams=new ConversationStream(fixture.service,information);
    }
    @AfterEach void cleanup(){gate.countDown();streams.close();}
    void await(BooleanSupplier ready) throws Exception {
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
        while(!ready.getAsBoolean() && System.nanoTime()<end)Thread.sleep(15);
        assertTrue(ready.getAsBoolean());
    }
    String state(UUID key) {
        return fixture.service.claim(fixture.user,fixture.conversation,"question",key).status();
    }
    @Test void async_result_is_durable_and_replay_never_generates_again() throws Exception {
        UUID key=UUID.randomUUID();streams.open(fixture.user,fixture.conversation,"question",key);
        await(()->"COMPLETED".equals(state(key)));
        var restarted=fixture.newService(100000,500000);
        assertFalse(restarted.claim(fixture.user,fixture.conversation,"question",key).result().isEmpty());
        streams.open(fixture.user,fixture.conversation,"question",key);
        assertEquals(1,fixture.calls.get());
        assertEquals(2,((List<?>)restarted.detail(fixture.user,fixture.conversation).get("messages")).size());
    }
    @Test void cancelled_before_worker_entry_never_calls_provider() {
        UUID key=UUID.randomUUID();var claim=fixture.service.claim(fixture.user,fixture.conversation,"question",key);
        fixture.service.cancel(fixture.user,fixture.conversation,key);
        assertTrue(fixture.service.generate(fixture.user,fixture.conversation,"question",claim).isEmpty());
        assertEquals("CANCELLED",state(key));verifyNoInteractions(fixture.provider);
    }
    @Test void cancellation_while_provider_is_running_cannot_store_late_success() throws Exception {
        var entered=new CountDownLatch(1);var finished=new CountDownLatch(1);
        doAnswer(i->{fixture.calls.incrementAndGet();entered.countDown();assertTrue(gate.await(8,TimeUnit.SECONDS));
            finished.countDown();return Map.of("text","late answer","model",ChatPolicy.MODEL,"evidence",List.of(),"references",List.of());
        }).when(fixture.provider).answer(anyString(),anyString(),anyList(),anyList(),anyList());
        UUID key=UUID.randomUUID();streams.open(fixture.user,fixture.conversation,"question",key);
        assertTrue(entered.await(5,TimeUnit.SECONDS));fixture.service.cancel(fixture.user,fixture.conversation,key);gate.countDown();
        assertTrue(finished.await(5,TimeUnit.SECONDS));
        var claim=fixture.service.claim(fixture.user,fixture.conversation,"question",key);
        assertEquals("UNKNOWN",claim.status());assertTrue(claim.result().isEmpty());
        assertTrue(fixture.service.delivery(fixture.user,fixture.conversation,claim.assistant()).isEmpty());
        streams.open(fixture.user,fixture.conversation,"question",key);assertEquals(1,fixture.calls.get());
    }
}
