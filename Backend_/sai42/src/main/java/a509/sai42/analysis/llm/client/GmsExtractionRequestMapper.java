package a509.sai42.analysis.llm.client;

import java.util.*;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.common.idempotency.RequestHasher;

/** Responses file URL shape; GMS capability is opt-in, never inferred from Chat Completions support. Notice files only, no company data. */
final class GmsExtractionRequestMapper {
    record Body(String json,String sha256) {}
    Body map(DocumentExtractionInput input,String model,String instructions,int maxTokens) {
        Map<String,Object> data=new LinkedHashMap<>();
        data.put("requestId",input.requestId()); data.put("documentManifestHash",input.documentManifestHash());
        data.put("documentManifest",input.documents().stream().map(AssessmentDocument::identity).toList());
        List<Object> content=new ArrayList<>();
        // Responses json_object mode validates the input messages, not only the instructions.
        content.add(Map.of("type","input_text","text","### JSON DATA\n"+CanonicalHashing.canonicalJson(data)));
        for(var doc:input.documents()) content.add(Map.of("type","input_file","file_url",doc.signedUrl().toASCIIString()));
        Map<String,Object> body=new LinkedHashMap<>();
        body.put("model",model);body.put("instructions",instructions);
        body.put("input",List.of(Map.of("role","user","content",content)));
        body.put("max_output_tokens",maxTokens);body.put("text",Map.of("format",Map.of("type","json_object")));body.put("store",false);
        String json=CanonicalHashing.canonicalJson(body);return new Body(json,RequestHasher.sha256(json));
    }
}
