package a509.sai42.conversation;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Service;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import a509.sai42.common.exception.*;

/** Bounded SSE delivery. Disconnect is not cancellation: the durable result remains recoverable. */
@Service
public final class ConversationStream {
    private final ConversationService service;
    private final ChatInformationService information;
    private final tools.jackson.databind.json.JsonMapper deliveryJson=new tools.jackson.databind.json.JsonMapper();
    private final Semaphore slots = new Semaphore(4);
    private final ExecutorService workers = Executors.newFixedThreadPool(4, runnable -> {
        var thread = new Thread(runnable, "chat-sse"); thread.setDaemon(true); return thread;
    });
    private final ReentrantReadWriteLock lifecycle=new ReentrantReadWriteLock();
    private final ScheduledThreadPoolExecutor heartbeats=new ScheduledThreadPoolExecutor(1,runnable->{
        var thread=new Thread(runnable,"chat-sse-heartbeat");thread.setDaemon(true);return thread;
    });
    private final long heartbeatMillis;
    private volatile boolean closed;

    @Autowired
    public ConversationStream(ConversationService service, ChatInformationService information) {
        this(service,information,15_000L);
    }

    ConversationStream(ConversationService service, ChatInformationService information,long heartbeatMillis) {
        this.service=service;this.information=information;this.heartbeatMillis=heartbeatMillis;
        if(heartbeatMillis<=0)throw new IllegalArgumentException("heartbeat interval");
        heartbeats.setRemoveOnCancelPolicy(true);
    }

    // Concurrent claims share a read lock. Shutdown alone takes the exclusive lifecycle lock.
    public SseEmitter open(UUID user, UUID conversation, String content, UUID key) {
        lifecycle.readLock().lock();
        boolean admitted=false;
        try {
            if(closed || !slots.tryAcquire())throw new BusinessException(CommonErrorCode.TOO_MANY_REQUESTS);
            admitted=true;
            var claim=service.claim(user,conversation,content,key);
            var emitter=new SseEmitter(90_000L);
            var sink=new Sink(emitter);
            var requestContext=MDC.getCopyOfContextMap();
            emitter.onCompletion(()->sink.connected.set(false));
            emitter.onTimeout(()->{sink.connected.set(false);emitter.complete();});
            emitter.onError(failure->sink.connected.set(false));
            workers.execute(()->{
                try {
                    if(requestContext==null)MDC.clear();else MDC.setContextMap(requestContext);
                    deliver(sink,user,conversation,content,claim);
                } finally {MDC.clear();sink.finish();slots.release();}
            });
            admitted=false; // The submitted worker owns the slot now.
            return emitter;
        } finally {
            if(admitted)slots.release();
            lifecycle.readLock().unlock();
        }
    }

    private void recovery(Sink sink,UUID user,UUID conversation,ConversationService.Claim claim) {
        String status=claim.status();
        try {
            String current=service.executionStatus(user,conversation,claim.assistant());
            if(current!=null)status=current;
        } catch(RuntimeException inaccessible) {status="UNKNOWN";}
        sink.event("error",Map.of("code","HISTORY_RECOVERY_REQUIRED","status",status,"retryable",false));
    }

    @SuppressWarnings("unchecked")
    private void deliver(Sink sink, UUID user, UUID conversation, String content, ConversationService.Claim claim) {
        try {
            sink.event("message.started",Map.of("messageId",claim.assistant(),"replayed",!claim.created()));
            if(claim.created()) {
                sink.event("message.progress",Map.of("phase","GENERATING"));
                var pulse=heartbeats.scheduleAtFixedRate(sink::heartbeat,heartbeatMillis,heartbeatMillis,TimeUnit.MILLISECONDS);
                try {service.generate(user,conversation,content,claim);}
                finally {pulse.cancel(false);}
            }
            // Re-authorize persisted output immediately before delivery; never emit provider drafts.
            var result=service.delivery(user,conversation,claim.assistant());
            if(result.isEmpty()) { recovery(sink,user,conversation,claim); return; }
            // Resolve fallible side effects before emitting any answer/completed event.
            var requests=information.ensure(user,conversation,claim.assistant(),content);
            var queue=new ConversationDeliveryQueue();
            boolean delivered=service.admitDelivery(user,conversation,claim.assistant(),queue,requests);
            // A slow socket cannot retain a user/company/conversation lock or a JDBC transaction.
            if(delivered)for(var event:queue.takeBatch())sink.event(event.name(),deliveryJson.readValue(event.json(),Map.class));
            else recovery(sink,user,conversation,claim);
        } catch(RuntimeException failure) {
            // Generation records its own FAILED/UNKNOWN state. No exception/body/credential is sent.
            recovery(sink,user,conversation,claim);
        }
    }

    private final class Sink {
        final SseEmitter emitter;
        final AtomicBoolean connected=new AtomicBoolean(true);
        Sink(SseEmitter emitter) {this.emitter=emitter;}
        void event(String name,Object data) {
            if(!connected.get())return;
            try {emitter.send(SseEmitter.event().name(name).data(data,MediaType.APPLICATION_JSON));}
            catch(IOException | IllegalStateException disconnected) {connected.set(false);}
        }
        void heartbeat() {
            if(!connected.get())return;
            try {emitter.send(SseEmitter.event().comment("keep-alive"));}
            catch(IOException | IllegalStateException disconnected) {connected.set(false);}
        }
        void finish() {if(connected.getAndSet(false))emitter.complete();}
    }

    @PreDestroy
    public void close() {
        lifecycle.writeLock().lock();
        try {closed=true;workers.shutdown();}
        finally {lifecycle.writeLock().unlock();}
        // Drain bounded work; do not interrupt a possibly transmitted provider call or retry it.
        try {workers.awaitTermination(60,TimeUnit.SECONDS);}
        catch(InterruptedException interrupted) {Thread.currentThread().interrupt();}
        finally {heartbeats.shutdownNow();}
    }
}
