package a509.sai42.integration.ai;

import static org.assertj.core.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import a509.sai42.integration.ai.extraction.CompanyExtractionApiClient;
import a509.sai42.integration.ai.extraction.CompanyExtractionApiClient.Prepared;
import a509.sai42.integration.ai.extraction.CompanyExtractionApiClient.ExtractionRequest;
import a509.sai42.integration.ai.extraction.CompanyExtractionApiClient.Stage;
import a509.sai42.integration.ai.extraction.CompanyExtractionApiException;
import a509.sai42.integration.ai.gms.GmsResponsesClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Python-generated synthetic fixture -> BE -> real loopback HTTP bytes. No real model or DB. */
class CompanySecurityWireTest {
	private final JsonMapper mapper=JsonMapper.builder().build();

	private byte[] fixture(String name) throws Exception {
		try(var in=getClass().getResourceAsStream("/ai/company-security/"+name+".json")) {
			return in.readAllBytes();
		}
	}
	private Prepared prepared(JsonNode body) {
		var n=body.path("modelRequest");
		return new Prepared(body.path("status").asString(),null,n.path("request"),
			n.path("requestSha256").asString(),n.path("wireRequestBase64").asString(),
			n.path("wireRequestSha256").asString(),body.path("versions").path("transmissionPolicyVersion").asString(),body.path("versions").path("modelContractVersion").asString());
	}

	@Test
	void protected_python_contract_reaches_real_http_without_private_entities_and_restores_local_evidence() throws Exception {
		var captured=new AtomicReference<byte[]>();var calls=new AtomicInteger();
		var server=HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
		server.createContext("/responses", exchange -> {
			try {
				calls.incrementAndGet();captured.set(exchange.getRequestBody().readAllBytes());
				byte[] response=fixture("response");exchange.getResponseHeaders().add("Content-Type","application/json");
				exchange.sendResponseHeaders(200,response.length);exchange.getResponseBody().write(response);
			} catch(Exception error) { throw new RuntimeException(error); }
			finally { exchange.close(); }
		});
		server.createContext("/internal/v1/company-extractions", exchange -> {
			try {
				JsonNode request=mapper.readTree(exchange.getRequestBody().readAllBytes());
				assertThat(request.path("extractionSchemaMajor").asInt()).isEqualTo(1);
				byte[] response=fixture(exchange.getRequestURI().getPath().endsWith("prepare")?"prepare":"result");
				exchange.getResponseHeaders().add("Content-Type","application/json");exchange.sendResponseHeaders(200,response.length);
				exchange.getResponseBody().write(response);
			} catch(Exception error) { throw new RuntimeException(error); }
			finally { exchange.close(); }
		});server.start();
		try {
			String url="http://127.0.0.1:"+server.getAddress().getPort();
			// Optional local Python app enables the same test against the real AI prepare/postprocess routes.
			String ai=System.getenv().getOrDefault("COMPANY_SECURITY_AI_URL",url);
			var extraction=new CompanyExtractionApiClient(RestClient.builder().baseUrl(ai).build(),null,mapper);
			var request=mapper.treeToValue(mapper.readTree(fixture("input")),ExtractionRequest.class);
			var p=extraction.prepare(request);
			var gms=new GmsResponsesClient(RestClient.builder().baseUrl(url).build(),"synthetic-key",mapper);
			var response=gms.callProtected(p);
			assertThat(response.responded()).isTrue();assertThat(calls.get()).isEqualTo(1);
			assertThat(captured.get()).isEqualTo(Base64.getDecoder().decode(p.wireRequestBase64()));
			String body=new String(captured.get(),StandardCharsets.UTF_8);
			assertThat(body).doesNotContain("홍가상","김가상","가상기업","가상로","010-1234","synthetic@example.test","123-456789");
			assertThat(body).contains("300,000,000원","2025. 1. 2. ~ 2025. 8. 31.","ISMS-SYN-2024-017");
			var result=extraction.postprocess(request,new Stage("RESPONDED",null,p.requestSha256(),response.response()));
			assertThat(result.path("candidates").get(0).path("fields").path("projectName").path("value").asString())
				.isEqualTo("가상기업 문서관리 구축");
			assertThat(result.path("candidates").get(0).path("fields").path("totalAmount").path("value").asInt()).isEqualTo(300000000);
		} finally {server.stop(0);}
	}

	@Test
	void missing_policy_changed_bytes_and_store_true_are_blocked_before_http() throws Exception {
		var server=HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
		var calls=new AtomicInteger();server.createContext("/responses",e->{calls.incrementAndGet();e.close();});server.start();
		try {
			var client=new GmsResponsesClient(RestClient.builder().baseUrl("http://127.0.0.1:"+server.getAddress().getPort()).build(),"synthetic-key",mapper);
			var p=prepared(mapper.readTree(fixture("prepare")));
			Prepared[] invalid={new Prepared(p.status(),null,p.modelRequest(),p.requestSha256(),p.wireRequestBase64(),p.wireRequestSha256(),p.transmissionPolicyVersion(),"unreviewed-model-v2"),new Prepared(p.status(),null,p.modelRequest(),p.requestSha256(),p.wireRequestBase64(),p.wireRequestSha256(),null,p.modelContractVersion()),
				new Prepared(p.status(),null,p.modelRequest(),p.requestSha256(),Base64.getEncoder().encodeToString("{}".getBytes()),p.wireRequestSha256(),p.transmissionPolicyVersion(),p.modelContractVersion())};
			for(var candidate:invalid)assertThatThrownBy(()->client.callProtected(candidate)).isInstanceOf(CompanyExtractionApiException.class).hasMessageNotContaining("가상");
			var changed=mapper.readTree(new String(Base64.getDecoder().decode(p.wireRequestBase64()),StandardCharsets.UTF_8).replace("\"store\":false","\"store\":true"));
			byte[] wire=mapper.writeValueAsBytes(changed);
			String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(wire));
			var storeTrue=new Prepared("READY",null,changed,hash,Base64.getEncoder().encodeToString(wire),hash,p.transmissionPolicyVersion(),p.modelContractVersion());
			assertThatThrownBy(()->client.callProtected(storeTrue)).isInstanceOf(CompanyExtractionApiException.class);
			assertThat(calls.get()).isZero();
		} finally {server.stop(0);}
	}
}
