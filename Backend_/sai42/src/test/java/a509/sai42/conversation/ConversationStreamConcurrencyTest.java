package a509.sai42.conversation;

import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.slf4j.MDC;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ConversationStreamConcurrencyTest {
    final ConversationService service=mock(ConversationService.class);
    final ConversationStream streams=new ConversationStream(service,mock(ChatInformationService.class));
    final CountDownLatch release=new CountDownLatch(1);
    @BeforeEach void setup() {
        when(service.claim(any(),any(),anyString(),any())).thenAnswer(i->new ConversationService.Claim(UUID.randomUUID(),UUID.randomUUID(),true,"RESERVED",Map.of(),Map.of()));
        when(service.delivery(any(),any(),any())).thenReturn(Map.of());
        when(service.executionStatus(any(),any(),any())).thenReturn("RESERVED");
    }
    @AfterEach void cleanup(){release.countDown();MDC.clear();streams.close();}
    @Test void slow_claims_for_independent_requests_run_concurrently() throws Exception {
        var entered=new CountDownLatch(2);var clients=Executors.newFixedThreadPool(2);
        doAnswer(i->{entered.countDown();assertTrue(release.await(5,TimeUnit.SECONDS));return new ConversationService.Claim(UUID.randomUUID(),UUID.randomUUID(),false,"RESERVED",Map.of(),Map.of());})
            .when(service).claim(any(),any(),anyString(),any());
        try {
            var first=clients.submit(()->streams.open(UUID.randomUUID(),UUID.randomUUID(),"q",UUID.randomUUID()));
            var second=clients.submit(()->streams.open(UUID.randomUUID(),UUID.randomUUID(),"q",UUID.randomUUID()));
            assertTrue(entered.await(2,TimeUnit.SECONDS),"claims must not share a global exclusive lock");release.countDown();
            first.get(5,TimeUnit.SECONDS);second.get(5,TimeUnit.SECONDS);
        } finally {release.countDown();clients.shutdownNow();}
    }
    @Test void request_mdc_reaches_worker_and_does_not_leak_into_reused_threads() throws Exception {
        var observed=new LinkedBlockingQueue<String>();
        when(service.generate(any(),any(),anyString(),any())).thenAnswer(i->{observed.add(Objects.toString(MDC.get("requestId"),"absent"));return Map.of();});
        MDC.put("requestId","request-300");streams.open(UUID.randomUUID(),UUID.randomUUID(),"q",UUID.randomUUID());
        assertEquals("request-300",observed.poll(3,TimeUnit.SECONDS));MDC.clear();
        for(int n=0;n<5;n++) {
            streams.open(UUID.randomUUID(),UUID.randomUUID(),"q",UUID.randomUUID());
            assertEquals("absent",observed.poll(3,TimeUnit.SECONDS));
        }
    }
}
