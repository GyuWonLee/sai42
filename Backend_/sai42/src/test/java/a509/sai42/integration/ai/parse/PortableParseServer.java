package a509.sai42.integration.ai.parse;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpExchange;
import tools.jackson.databind.json.JsonMapper;

/** Owned loopback protocol double backed by sealed synthetic Python API fixtures. No Python/SDK/model. */
final class PortableParseServer implements AutoCloseable {
    static final String TOKEN="synthetic-portable-parse-token";
    final JsonMapper json=new JsonMapper();
    final HttpServer server;
    final Map<String,Map<String,Object>> jobs=new ConcurrentHashMap<>();
    final Map<String,String> keys=new ConcurrentHashMap<>();
    PortableParseServer() throws IOException {
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/internal/v1/document-processes",this::handle);server.start();
    }
    String url(){return "http://127.0.0.1:"+server.getAddress().getPort();}
    static byte[] fixture(String name) throws IOException {
        try(var stream=PortableParseServer.class.getResourceAsStream("/ai/parse-portable/"+name+"-result.json")) {
            if(stream==null)throw new IOException("Missing packaged synthetic fixture");return stream.readAllBytes();
        }
    }
    @SuppressWarnings("unchecked")
    Map<String,Object> envelope(String name) throws IOException {return json.readValue(fixture(name),Map.class);}
    void reply(HttpExchange exchange,int status,Object value) throws IOException {
        byte[] body=json.writeValueAsBytes(value);exchange.getResponseHeaders().set("Content-Type","application/json");
        exchange.sendResponseHeaders(status,body.length);try(var out=exchange.getResponseBody()){out.write(body);}
    }
    void error(HttpExchange exchange,int status,String code) throws IOException {
        reply(exchange,status,Map.of("success",false,"error",Map.of("code",code,"message","synthetic protocol response","retryable",false,"stage","PARSING"),"meta",Map.of()));
    }
    @SuppressWarnings("unchecked")
    void handle(HttpExchange exchange) throws IOException {
        try {
            if(!("Bearer "+TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))){error(exchange,401,"AUTHENTICATION_REQUIRED");return;}
            String suffix=exchange.getRequestURI().getPath().substring("/internal/v1/document-processes".length());
            if(suffix.isEmpty() && exchange.getRequestMethod().equals("POST")) {
                Map<String,Object> request=json.readValue(exchange.getRequestBody().readAllBytes(),Map.class);
                Map<String,Object> file=(Map<String,Object>)request.get("file");
                String mode=file.get("fileName").toString().replace(".pdf","");
                String key=request.get("serviceJobId")+":"+request.get("attemptNo");String job=keys.get(key);boolean existing=job!=null;
                if(!existing) {
                    job="apj-"+UUID.randomUUID().toString().replace("-","").substring(0,16);
                    var env=envelope(Set.of("hwp","ocr","partial").contains(mode)?mode:"normal");
                    for(String field:List.of("serviceJobId","attemptNo","documentId","contentVersion","noticeVersionId","accessScope"))env.put(field,request.get(field));
                    env.put("aiJobId",job);
                    env.remove("resultContentSha256");env.put("resultContentSha256",JsonCanonicalization.sha256Hex(env));
                    Map<String,Object> state=new LinkedHashMap<>();
                    for(String field:List.of("serviceJobId","attemptNo","documentDomain","documentId","contentVersion","noticeVersionId"))state.put(field,request.get(field));
                    state.put("aiJobId",job);state.put("pipelineVersion","synthetic-protocol");state.put("resultAvailable",true);
                    Map<String,Object> doc=(Map<String,Object>)env.get("parsedDocument");
                    state.put("status","cancel".equals(mode)?"PROCESSING":"SUCCEEDED");state.put("documentStatus",doc.get("documentStatus"));
                    state.put("parseResultId",doc.get("parseResultId"));state.put("resultContentSha256",env.get("resultContentSha256"));
                    if("0".repeat(64).equals(file.get("sha256")) || mode.equals("failure")) {
                        state.put("status","FAILED");state.put("resultAvailable",false);
                        state.put("error",Map.of("code",mode.equals("failure")?"AI_PARSE_FAILED":"HASH_MISMATCH","message","synthetic failure","retryable",false,"stage","PARSING"));
                    }
                    jobs.put(job,new LinkedHashMap<>(Map.of("state",state,"envelope",env,"fileHash",file.get("sha256"))));keys.put(key,job);
                }
                var accepted=new LinkedHashMap<>((Map<String,Object>)jobs.get(job).get("state"));
                accepted.put("fileHash",jobs.get(job).get("fileHash"));accepted.put("requestDisposition",existing?"EXISTING_JOB":"CREATED");
                accepted.put("requestHash","a".repeat(64));reply(exchange,202,accepted);return;
            }
            String[] parts=suffix.substring(1).split("/");var stored=jobs.get(parts[0]);
            if(stored==null){error(exchange,404,"AI_JOB_NOT_FOUND");return;}
            var state=(Map<String,Object>)stored.get("state");
            if(parts.length==2 && parts[1].equals("cancel")) {
                Map<String,Object> body=json.readValue(exchange.getRequestBody().readAllBytes(),Map.class);
                if(!body.get("serviceJobId").equals(state.get("serviceJobId")) || !body.get("attemptNo").equals(state.get("attemptNo"))){error(exchange,409,"CORRELATION_MISMATCH");return;}
                state.put("status","CANCELLED");state.put("cancelRequested",true);state.put("resultAvailable",false);
            }
            if(parts.length==2 && parts[1].equals("result")) {
                if(!"SUCCEEDED".equals(state.get("status"))){error(exchange,409,"AI_RESULT_NOT_AVAILABLE");return;}
                reply(exchange,200,stored.get("envelope"));return;
            }
            reply(exchange,200,state);
        } catch(RuntimeException failure){error(exchange,500,"SYNTHETIC_SERVER_ERROR");}
        finally{exchange.close();}
    }
    public void close(){server.stop(0);}
}
