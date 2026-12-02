package a509.sai42.conversation;

import java.util.*;
import java.util.concurrent.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import a509.sai42.integration.ai.index.DocumentSearchApiClient;
import a509.sai42.notice.basic.NoticeChatQueryService;

/**
 * Embeds a notice's chat sections on the AI server when a notice conversation is opened, so the first question
 * does not pay the section embedding. Off the request thread, one worker, small queue. Repeated opens of a notice
 * are skipped for thirty seconds before any DB read; a notice version is sent once per ten minutes, so a new version
 * is warmed at once. Failures are ignored: the question embeds whatever is still missing.
 */
@Component
class ChatNoticeWarmup {
    private static final Logger log=LoggerFactory.getLogger(ChatNoticeWarmup.class);
    private final long openMillis, repeatMillis;
    private final ChatSources sources;
    private final NoticeChatQueryService notices;
    private final ObjectProvider<DocumentSearchApiClient> clients;
    private final Map<UUID,Long> recent=new ConcurrentHashMap<>();
    private final Map<UUID,Long> sentVersions=new ConcurrentHashMap<>();
    private static boolean claim(Map<UUID,Long> stamps,UUID key,long now,long window) {
        boolean[] claimed={false};
        stamps.compute(key,(k,last)->{
            if(last!=null && now-last<window)return last;
            claimed[0]=true;return now;
        });
        if(stamps.size()>2048)stamps.entrySet().removeIf(e->now-e.getValue()>=window);
        return claimed[0];
    }
    private final ExecutorService worker=new ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(8),
        r->{var t=new Thread(r,"chat-notice-warmup");t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy());
    @org.springframework.beans.factory.annotation.Autowired
    ChatNoticeWarmup(ChatSources sources,NoticeChatQueryService notices,ObjectProvider<DocumentSearchApiClient> clients) {
        this(sources,notices,clients,TimeUnit.SECONDS.toMillis(30),TimeUnit.MINUTES.toMillis(10));
    }
    ChatNoticeWarmup(ChatSources sources,NoticeChatQueryService notices,ObjectProvider<DocumentSearchApiClient> clients,long openMillis,long repeatMillis) {
        this.sources=sources;this.notices=notices;this.clients=clients;this.openMillis=openMillis;this.repeatMillis=repeatMillis;
    }
    void request(UUID user,UUID notice) {
        long now=System.currentTimeMillis();
        // Atomic claims: concurrent opens of the same notice send once.
        if(!claim(recent,notice,now,openMillis))return;
        try {
            worker.execute(()->{
                UUID revision=null;
                try {
                    var client=clients.getIfAvailable();
                    if(client==null)return;
                    revision=(UUID)notices.latest(user,notice).get("id");
                    // The version (not the notice) decides: a new version within the window is still warmed.
                    if(!claim(sentVersions,revision,System.currentTimeMillis(),repeatMillis))return;
                    client.warmNoticeContexts(revision,ChatNoticeRetrieval.corpus(sources.noticeSections(user,notice)));
                } catch(RuntimeException failure) {
                    recent.remove(notice,now);
                    if(revision!=null)sentVersions.remove(revision);
                    log.info("notice warm-up skipped: {}",failure.getClass().getSimpleName());
                }
            });
        } catch(RejectedExecutionException full) {
            // A dropped task must not block this notice for the repeat window.
            recent.remove(notice,now);
            log.info("notice warm-up skipped: queue full");
        }
    }
}
