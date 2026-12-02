package a509.sai42.conversation;
import org.springframework.web.bind.annotation.*;
import org.springframework.core.annotation.Order;
import org.springframework.core.Ordered;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.slf4j.LoggerFactory;
import a509.sai42.common.exception.*;
import a509.sai42.common.response.ApiResponse;

/** SQL failures can contain bound private row values; never pass them to the generic logger. */
@RestControllerAdvice(assignableTypes=ConversationController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ChatPersistenceErrors {
    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<ApiResponse<Void>> persistence(DataAccessException ignored) {
        LoggerFactory.getLogger(ChatPersistenceErrors.class).warn("chat persistence unavailable");
        return ErrorResponses.entity(CommonErrorCode.TEMPORARILY_UNAVAILABLE);
    }
}
