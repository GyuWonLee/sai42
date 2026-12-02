package a509.sai42.conversation;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import org.springframework.dao.DataIntegrityViolationException;
import org.slf4j.LoggerFactory;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import tools.jackson.databind.json.JsonMapper;

class ChatPersistenceErrorsTest {
    @Test void private_sql_details_do_not_reach_response_or_log() {
        var logger=(Logger)LoggerFactory.getLogger(ChatPersistenceErrors.class);
        var captured=new ListAppender<ILoggingEvent>();captured.start();logger.addAppender(captured);
        try {
            var result=new ChatPersistenceErrors().persistence(new DataIntegrityViolationException("private-row-marker"));
            assertEquals(503,result.getStatusCode().value());
            assertFalse(new JsonMapper().writeValueAsString(result.getBody()).contains("private-row-marker"));
            assertTrue(captured.list.stream().allMatch(e->!e.getFormattedMessage().contains("private-row-marker")&&e.getThrowableProxy()==null));
        } finally {logger.detachAppender(captured);captured.stop();}
    }
}
