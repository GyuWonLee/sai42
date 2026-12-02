package a509.sai42.analysis.llm.client;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.llm.api.ChatCompletionGateway.Completion;
/** Provider envelope → raw completion. Truncation and refusal are failures; provider bodies never leave this class. */
final class GmsResponseParser {
    private static final JsonMapper MAPPER=new JsonMapper();
    Completion parse(String body,String requestSha256,String fallbackModel,AssessmentFailure.Stage stage) {
        JsonNode root;
        try { root=MAPPER.readTree(body); } catch(RuntimeException ex) { throw new AssessmentFailure(stage,AssessmentFailure.Kind.MALFORMED,"Provider response is not JSON"); }
        JsonNode choice=root.path("choices").path(0);
        if(choice.isMissingNode()) throw new AssessmentFailure(stage,AssessmentFailure.Kind.MALFORMED,"Provider response has no choice");
        String finish=choice.path("finish_reason").asString(null);
        JsonNode message=choice.path("message");
        if(message.path("refusal").isString() && !message.path("refusal").asString().isBlank() || "content_filter".equals(finish))
            throw new AssessmentFailure(stage,AssessmentFailure.Kind.REFUSED,"Provider refused the request");
        if("length".equals(finish)) throw new AssessmentFailure(stage,AssessmentFailure.Kind.TRUNCATED,"Provider output was truncated");
        String content=message.path("content").asString(null);
        if(content==null || content.isBlank()) throw new AssessmentFailure(stage,AssessmentFailure.Kind.MALFORMED,"Provider response has no content");
        String model=root.path("model").asString(null);
        if(model==null || model.isBlank()) throw new AssessmentFailure(stage,AssessmentFailure.Kind.MALFORMED,"Provider response has no model identity");
        if(!"stop".equals(finish)) throw new AssessmentFailure(stage,AssessmentFailure.Kind.MALFORMED,"Provider response has no completed termination");
        JsonNode usage=root.path("usage");
        return new Completion(content,finish,model==null || model.isBlank()?fallbackModel:model,
            usage.path("prompt_tokens").isNumber()?usage.path("prompt_tokens").asInt():null,
            usage.path("completion_tokens").isNumber()?usage.path("completion_tokens").asInt():null,
            requestSha256,root.path("id").asString(null));
    }
}
