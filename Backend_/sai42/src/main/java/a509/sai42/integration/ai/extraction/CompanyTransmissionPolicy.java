package a509.sai42.integration.ai.extraction;

import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Set;

import a509.sai42.integration.ai.extraction.CompanyExtractionApiClient.Prepared;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Authenticated internal AI is the masking trust boundary. A digest is identity, not a PII detector. */
public final class CompanyTransmissionPolicy {
	public static final String VERSION = "company-structured-ko-1.0";
	public static final String COMPLETION_VERSION = "company-structured-ko-1.1";
	static final Set<String> SUPPORTED = Set.of(VERSION, COMPLETION_VERSION);
	private CompanyTransmissionPolicy() {}

	public static CompanyExtractionApiException rejected() {
		return new CompanyExtractionApiException(null, "TRANSMISSION_SECURITY_REJECTED", false,
			"기업 문서 보안 계약을 확인하지 못해 외부 송신을 차단했습니다.");
	}

	/** Returns the very bytes hashed by Python, never a reserialized or unmasked fallback. */
	public static byte[] validatedWire(Prepared p, JsonMapper mapper) {
		try {
			if (p == null || !"READY".equals(p.status()) || !SUPPORTED.contains(p.transmissionPolicyVersion())
				|| p.wireRequestBase64() == null || p.wireRequestBase64().length() > 1400000
				|| p.wireRequestSha256() == null || !p.wireRequestSha256().matches("[0-9a-f]{64}")) throw rejected();
			byte[] bytes = Base64.getDecoder().decode(p.wireRequestBase64());
			if (bytes.length == 0 || bytes.length > 1000000) throw rejected();
			String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
			if (!hash.equals(p.wireRequestSha256()) || !hash.equals(p.requestSha256())) throw rejected();
			CompanyModelContract contract = CompanyModelContract.require(p.modelContractVersion());
			JsonNode request = mapper.readTree(bytes);
			if (!request.isObject() || !request.equals(p.modelRequest())
				|| !request.path("store").isBoolean() || request.path("store").asBoolean()
				|| !contract.model().equals(request.path("model").asString(null))
				|| !request.path("input").isString() || !request.path("instructions").isString()
				|| !request.path("text").path("format").path("type").asString("").equals("json_object")
				|| request.path("max_output_tokens").asInt(0) != contract.maxOutputTokens()) throw rejected();
			Set<String> allowed = Set.of("model","instructions","input","max_output_tokens","reasoning","text","store");
			if (request.properties().stream().anyMatch(e -> !allowed.contains(e.getKey()))) throw rejected();
			return bytes;
		} catch (Exception error) {
			// Never retain malformed body/base64 in an exception chain or message.
			throw rejected();
		}
	}
}
