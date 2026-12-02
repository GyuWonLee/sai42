package a509.sai42.integration.ai;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import a509.sai42.integration.ai.extraction.CompanyExtractionApiClient;
import a509.sai42.integration.ai.extraction.CompanyExtractionApiClient.*;
import a509.sai42.integration.ai.extraction.CompanyExtractionApiException;
import a509.sai42.integration.ai.extraction.CompanyTransmissionPolicy;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Python-generated synthetic fixtures. No model, operating DB or external network. */
class CompanyCompletionContractTest {
	private final JsonMapper mapper = JsonMapper.builder().build();
	private static final String AI = "http://synthetic-ai.test";

	private String fixture(String name) throws Exception {
		try (var in = getClass().getResourceAsStream("/ai/company-completion/" + name + ".json")) {
			return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
		}
	}

	private ExtractionRequest request(String name) throws Exception {
		JsonNode b = mapper.readTree(fixture(name + "-prepare-request"));
		return mapper.treeToValue(b, ExtractionRequest.class);
	}

	@Test
	void opt_in_preserves_default_and_changes_only_version_selection() throws Exception {
		var extended = request("completed-date");
		var original = ExtractionRequest.of(extended.requestId(), extended.target(), List.of("PROJECT"),
			extended.parsedDocument(), extended.options());
		assertThat(original.versions().fieldSetVersion()).isEqualTo("company-fields-local-0.1");
		assertThat(original.withCompletionFields().versions()).isEqualTo(extended.versions());
		assertThat(original.withCompletionFields().parsedDocument()).isEqualTo(original.parsedDocument());
	}

	@Test
	void python_prepare_and_postprocess_preserve_both_new_fields_as_drafts() throws Exception {
		for (String name : List.of("completed-date", "no-expiry")) {
			var builder = RestClient.builder().baseUrl(AI);
			var server = MockRestServiceServer.bindTo(builder).build();
			var client = new CompanyExtractionApiClient(builder.build(), null, mapper);
			server.expect(requestTo(AI + "/internal/v1/company-extractions/prepare"))
				.andExpect(jsonPath("$.versions.fieldSetVersion").value("company-fields-local-0.2"))
				.andRespond(withSuccess(fixture(name + "-prepare-response"), MediaType.APPLICATION_JSON));
			server.expect(requestTo(AI + "/internal/v1/company-extractions/postprocess"))
				.andRespond(withSuccess(fixture(name + "-postprocess-response"), MediaType.APPLICATION_JSON));
			var prepared = client.prepare(request(name));
			assertThat(prepared.transmissionPolicyVersion()).isEqualTo(CompanyTransmissionPolicy.COMPLETION_VERSION);
			assertThat(CompanyTransmissionPolicy.validatedWire(prepared, mapper)).isNotEmpty();
			JsonNode input = mapper.readTree(fixture(name + "-postprocess-request"));
			JsonNode result = client.postprocess(request(name), mapper.treeToValue(input.path("stage"), Stage.class));
			JsonNode candidate = result.path("candidates").get(0);
			assertThat(candidate.path("status").asString()).isEqualTo("AI_DRAFT");
			assertThat(candidate.path("userConfirmation").asString()).isEqualTo("PENDING");
			JsonNode value = candidate.path("fields").path(name.equals("completed-date") ? "completedDate" : "noExpiry");
			assertThat(value.path("status").asString()).isEqualTo("EXTRACTED");
			if (name.equals("completed-date")) assertThat(value.path("value").asString()).isEqualTo("2025-08-31");
			else assertThat(value.path("value").asBoolean()).isTrue();
			server.verify();
		}
	}

	@Test
	void mixed_prompt_pair_is_rejected_before_http() throws Exception {
		var r = request("completed-date");
		var builder = RestClient.builder().baseUrl(AI);
		var server = MockRestServiceServer.bindTo(builder).build();
		var client = new CompanyExtractionApiClient(builder.build(), null, mapper);
		var mixed = new ExtractionRequest(r.requestId(), 1, r.target(), r.requestedCandidateTypes(),
			new Versions(r.versions().fieldSetVersion(), "company-extract-ko-0.3-secure-structured1", r.versions().profileFieldsVersion()),
			r.parsedDocument(), r.options());
		assertThatThrownBy(() -> client.prepare(mixed)).isInstanceOf(CompanyExtractionApiException.class);
		server.verify();
	}

	@Test
	void old_request_cannot_accept_extended_response() throws Exception {
		var r = request("completed-date");
		var old = ExtractionRequest.of(r.requestId(), r.target(), r.requestedCandidateTypes(), r.parsedDocument(), r.options());
		var builder = RestClient.builder().baseUrl(AI);
		var server = MockRestServiceServer.bindTo(builder).build();
		server.expect(requestTo(AI + "/internal/v1/company-extractions/prepare"))
			.andRespond(withSuccess(fixture("completed-date-prepare-response"), MediaType.APPLICATION_JSON));
		var client = new CompanyExtractionApiClient(builder.build(), null, mapper);
		assertThatThrownBy(() -> client.prepare(old)).isInstanceOf(CompanyExtractionApiException.class);
		server.verify();
	}
}
