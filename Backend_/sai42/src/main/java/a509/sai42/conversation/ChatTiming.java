package a509.sai42.conversation;

import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Stage times (ms) of one chat answer. Numbers only: no text, question or IDs are logged. */
final class ChatTiming {
    private static final Logger log=LoggerFactory.getLogger("sai42.chat.timing");
    private final long started=System.nanoTime();
    private long last=started;
    private final Map<String,Long> marks=new LinkedHashMap<>();
    void mark(String name) {
        long now=System.nanoTime();marks.put(name,(now-last)/1_000_000);last=now;
    }
    void log(String outcome) {
        marks.put("totalMs",(System.nanoTime()-started)/1_000_000);
        log.info("chat_timing outcome={} {}",outcome,marks);
    }
    /** 실패 사유는 정해진 코드 형식만 남긴다(예: AI_422_CONTENT_RESTRICTED, MODEL_MISMATCH). */
    void log(String outcome,String reason) {
        marks.put("totalMs",(System.nanoTime()-started)/1_000_000);
        log.info("chat_timing outcome={} reason={} {}",outcome,reason,marks);
    }
    static String reason(Throwable failure) {
        if(failure instanceof ChatProviderRejected rejected)return rejected.reason();
        String message=failure.getMessage();
        String type=failure.getClass().getSimpleName();
        return message!=null && message.matches("[A-Z][A-Z0-9_]{1,63}")?type+":"+message:type;
    }
}
