package a509.sai42.conversation;

import java.util.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.*;
import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.ErrorResponses;
import a509.sai42.common.exception.RateLimitExceededException;

@RestController
@RequestMapping("/api/v1/conversations")
public class ConversationController {
    private final ConversationService service;
    private final ConversationStream streams;
    private final ChatInformationService information;
    public ConversationController(ConversationService service, ConversationStream streams, ChatInformationService information) {this.service=service;this.streams=streams;this.information=information;}
    public record Create(UUID companyId,String conversationType,UUID noticeId) {}
    public record Message(String content,UUID clientMessageId) {}
    @PostMapping
    public ResponseEntity<ApiResponse<Map<String,Object>>> create(@CurrentUser UUID user,@RequestBody Create body) {
        var result=service.create(user,body.companyId(),body.conversationType(),body.noticeId());
        return ResponseEntity.status(Boolean.TRUE.equals(result.get("created"))?201:200).body(ApiResponse.ok(result));
    }
    /** Called by the notice detail screen: embeds the notice's chat sections ahead of the first question. Returns at once. */
    @PostMapping("/notice-warmups")
    public ResponseEntity<Void> warmNotice(@CurrentUser UUID user,@RequestParam UUID companyId,@RequestParam UUID noticeId) {
        service.warmNotice(user,companyId,noticeId);
        return ResponseEntity.noContent().build();
    }
    @GetMapping("/access")
    public ApiResponse<Map<String,Object>> access(@CurrentUser UUID user,@RequestParam UUID companyId,@RequestParam(required=false) UUID conversationId) {
        return ApiResponse.ok(service.access(user,companyId,conversationId));
    }
    @GetMapping
    public ApiResponse<Map<String,Object>> list(@CurrentUser UUID user,@RequestParam UUID companyId,
            @RequestParam(required=false) String type,@RequestParam(required=false) String cursor,@RequestParam(defaultValue="20") int size) {
        return ApiResponse.ok(service.list(user,companyId,type,cursor,size));
    }
    @GetMapping("/{id}")
    public ApiResponse<Map<String,Object>> detail(@CurrentUser UUID user,@PathVariable UUID id,@RequestParam(required=false) Long cursor,@RequestParam(defaultValue="50") int size) {
        var result=service.detail(user,id,cursor,size);result.put("informationRequests",information.list(user,id));return ApiResponse.ok(result);
    }
    @PostMapping("/{id}/info-requests/{requestId}/responses")
    public ApiResponse<Map<String,Object>> respond(@CurrentUser UUID user,@PathVariable UUID id,@PathVariable UUID requestId,@RequestBody ChatInformationService.Response body) {
        return ApiResponse.ok(information.respond(user,id,requestId,body));
    }
    @GetMapping("/{id}/info-requests/{requestId}/documents/{documentId}/status")
    public ApiResponse<Map<String,Object>> documentStatus(@CurrentUser UUID user,@PathVariable UUID id,@PathVariable UUID requestId,@PathVariable UUID documentId) {
        return ApiResponse.ok(information.documentStatus(user,id,requestId,documentId));
    }
    @GetMapping("/{id}/suggested-questions")
    public ApiResponse<List<String>> suggested(@CurrentUser UUID user,@PathVariable UUID id) {return ApiResponse.ok(service.suggestions(user,id));}
    @PostMapping("/{id}/messages/{clientMessageId}/cancel")
    public ApiResponse<Void> cancel(@CurrentUser UUID user,@PathVariable UUID id,@PathVariable UUID clientMessageId) {
        service.cancel(user,id,clientMessageId);return ApiResponse.ok(null);
    }
    @PostMapping(value="/{id}/messages/stream",produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<?> stream(@CurrentUser UUID user,@PathVariable UUID id,@RequestBody Message message) {
        try {
            var emitter=streams.open(user,id,message.content(),message.clientMessageId());
            return ResponseEntity.ok().header("Cache-Control","no-store").header("X-Accel-Buffering","no")
                .contentType(MediaType.TEXT_EVENT_STREAM).body(emitter);
        } catch (BusinessException failure) {
            // Admission failed before an SSE emitter or model call exists. Explicit JSON avoids
            // negotiating the error against the browser's Accept: text/event-stream header.
            var response=ResponseEntity.status(failure.getErrorCode().status())
                .header("Cache-Control","no-store").contentType(MediaType.APPLICATION_JSON);
            if(failure instanceof RateLimitExceededException limited)
                response.header(HttpHeaders.RETRY_AFTER,Long.toString(limited.retryAfterSeconds()));
            return response.body(ErrorResponses.body(failure.getErrorCode(),failure.getMessage(),
                failure.getFieldErrors(),failure.getDetails()));
        }
    }
}
