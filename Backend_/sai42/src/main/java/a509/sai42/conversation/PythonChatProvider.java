package a509.sai42.conversation;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.nio.ByteBuffer;
import java.io.ByteArrayOutputStream;
import java.util.concurrent.*;
import java.util.concurrent.Flow;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
public class PythonChatProvider implements ChatProvider {
    private final String endpoint, key;
    private final JsonMapper json;
    private final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build();
    public PythonChatProvider(@Value("${chat.ai.endpoint:}") String endpoint, @Value("${chat.ai.key:}") String key, JsonMapper json) {
        this.endpoint=endpoint;this.key=key;this.json=json;
    }
    public boolean configured() { return !endpoint.isBlank() && key.length()>=24; }
    @Override @SuppressWarnings("unchecked")
    public Map<String,Object> answer(String content, String type, List<Map<String,Object>> evidence, List<Map<String,Object>> history) {
        return answer(content,type,evidence,history,List.of());
    }
    @Override @SuppressWarnings("unchecked")
    public Map<String,Object> answer(String content,String type,List<Map<String,Object>> evidence,List<Map<String,Object>> history,List<Map<String,Object>> tools) {
        return request(Map.of("content",content,"conversationType",type,"evidence",evidence,"history",history,"tools",tools));
    }
    @Override
    public Map<String,Object> answerTrial(String content,String type,List<Map<String,Object>> evidence,List<Map<String,Object>> history,List<Map<String,Object>> tools,long tokenBudget) {
        return request(Map.of("content",content,"conversationType",type,"evidence",evidence,"history",history,"tools",tools,"accessMode","PUBLIC_TRIAL","tokenBudget",tokenBudget));
    }
    @SuppressWarnings("unchecked")
    private Map<String,Object> request(Map<String,Object> payload) {
        if(endpoint.isBlank() || key.length()<24) throw new IllegalStateException("CHAT_AI_NOT_CONFIGURED");
        URI uri=URI.create(endpoint);
        if(!Set.of("http","https").contains(uri.getScheme()) || uri.getUserInfo()!=null || uri.getRawQuery()!=null)
            throw new IllegalStateException("CHAT_AI_ENDPOINT_INVALID");
        if(uri.getScheme().equals("http") && !Set.of("127.0.0.1","localhost").contains(uri.getHost()))
            throw new IllegalStateException("CHAT_AI_TLS_REQUIRED");
        try {
            String body=json.writeValueAsString(payload);
            if(body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>48000) throw new IllegalArgumentException("CHAT_INPUT_LIMIT");
            var request=HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(55)).header("Content-Type","application/json")
                .header("Authorization","Bearer "+key).POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var pending=client.sendAsync(request,ignored->new LimitedBody());
            try {
                var response=pending.get(55,TimeUnit.SECONDS);
                int status=response.statusCode();
                if(status>=400 && status<500)throw new ChatProviderRejected(status,code(response.body()));
                if(status!=200)throw new IllegalStateException("CHAT_AI_FAILED");
                return json.readValue(response.body(),Map.class);
            } catch(Exception failure) {pending.cancel(true);throw failure;}
        } catch(ChatProviderRejected rejected) { throw rejected; }
        catch(InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException("CHAT_OUTCOME_UNKNOWN"); }
        catch(Exception ignored) { throw new IllegalStateException("CHAT_OUTCOME_UNKNOWN"); }
    }
    /** 거절 응답 본문의 code만 읽는다. 읽을 수 없으면 null(본문 내용은 밖으로 내지 않는다). */
    private String code(byte[] body) {
        try { var value=json.readTree(body).path("code"); return value.isString()?value.asString():null; }
        catch(RuntimeException unreadable) { return null; }
    }
    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result=new CompletableFuture<>();
        private final ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        private Flow.Subscription subscription;
        public CompletionStage<byte[]> getBody(){return result;}
        public void onSubscribe(Flow.Subscription subscription){this.subscription=subscription;subscription.request(1);}
        public void onNext(List<ByteBuffer> chunks){
            for(var chunk:chunks) {
                if(bytes.size()+chunk.remaining()>64000){subscription.cancel();result.completeExceptionally(new IllegalStateException("CHAT_RESULT_LIMIT"));return;}
                byte[] part=new byte[chunk.remaining()];chunk.get(part);bytes.writeBytes(part);
            }
            subscription.request(1);
        }
        public void onError(Throwable failure){result.completeExceptionally(new IllegalStateException("CHAT_OUTCOME_UNKNOWN"));}
        public void onComplete(){result.complete(bytes.toByteArray());}
    }
}
