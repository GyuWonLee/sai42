package a509.sai42.analysis.llm.client;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.analysis.llm.api.ChatCompletionGateway.ChatRequest;
import a509.sai42.common.idempotency.RequestHasher;
/** Chat-completions request body (OpenAI-compatible shape assumed for GMS until the supply contract says otherwise). */
final class GmsRequestMapper {
    record Body(String json,String sha256) {}
    private static final JsonMapper MAPPER=new JsonMapper();
    Body map(ChatRequest request) {
        Map<String,Object> body=new LinkedHashMap<>();
        body.put("model",request.model());
        body.put("messages",List.of(Map.of("role","system","content",request.systemPrompt()),Map.of("role","user","content",request.userPrompt())));
        // temperature는 보내지 않는다: 실 GMS(gpt-6.1-sol)가 temperature:0을 HTTP 400으로 거절한다(11-10 AI 실측, 생략하면 200).
        // 실 GMS(gpt-6.1-sol)는 max_tokens를 HTTP 400으로 거절한다(AI 11-09 실측). 출력 상한은 max_completion_tokens로 보낸다
        body.put("max_completion_tokens",request.maxOutputTokens());
        body.put("response_format",Map.of("type","json_object"));
        // 2·3단계 요청에는 회사 정보가 들어간다. 공급자 쪽 저장을 요청하지 않는다(1단계 추출 요청과 같게, 11-10 운영 점검).
        // store:false가 GMS 무보관을 보장하지는 않는다.
        body.put("store",false);
        // Stage, request ID and schema version stay in BE3's own execution records; no other provider-specific extras are sent.
        String json=MAPPER.writeValueAsString(body);
        return new Body(json,RequestHasher.sha256(json));
    }
}
