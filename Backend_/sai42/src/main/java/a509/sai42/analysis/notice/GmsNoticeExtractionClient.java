package a509.sai42.analysis.notice;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import a509.sai42.analysis.llm.api.AssessmentDocument;
import a509.sai42.analysis.llm.api.AssessmentExecutionManifest;
import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.llm.api.CanonicalHashing;
import a509.sai42.analysis.llm.client.PaidCallHttp;
import a509.sai42.analysis.llm.config.AssessmentPromptRegistry;
import a509.sai42.analysis.llm.config.GmsExtractionProperties;
import a509.sai42.analysis.llm.config.LlmAssessmentProperties;
import a509.sai42.common.idempotency.RequestHasher;
import tools.jackson.databind.json.JsonMapper;

/**
 * 원문 추출 모드(11-17)의 공고 단위 1단계 호출(notice-extraction-v1). 첨부 PDF만 보내고 회사 정보는 보내지 않는다.
 * 유료 POST는 리다이렉트를 따르지 않고 자동 재시도하지 않는다. 요청 해시·응답 원문은 호출자가 공고 추출 표에 남긴다.
 */
@Component
@ConditionalOnProperty(name = "sai42.analysis.llm.adopted-input.enabled", havingValue = "true")
public class GmsNoticeExtractionClient {

	public static final String PROMPT = "notice-extraction-v1";
	private static final int MAX_OUTPUT_TOKENS = 16384;

	/** 보낸 요청 해시와 모델 응답 문장. */
	public record Outcome(String requestSha256, String content) {}

	private final RestClient http;
	private final LlmAssessmentProperties llm;
	private final GmsExtractionProperties config;
	private final AssessmentPromptRegistry prompts;
	private final Clock clock;
	private final JsonMapper json = new JsonMapper();

	@Autowired
	public GmsNoticeExtractionClient(RestClient.Builder builder, LlmAssessmentProperties llm, GmsExtractionProperties config,
		AssessmentPromptRegistry prompts) {
		this(builder.requestFactory(PaidCallHttp.requestFactory(llm.timeout(), llm.timeout())).baseUrl(llm.baseUrl()).build(), llm, config, prompts,
			Clock.systemUTC());
	}

	public GmsNoticeExtractionClient(RestClient http, LlmAssessmentProperties llm, GmsExtractionProperties config, AssessmentPromptRegistry prompts,
		Clock clock) {
		this.http = Objects.requireNonNull(http);
		this.llm = Objects.requireNonNull(llm);
		this.config = Objects.requireNonNull(config);
		this.prompts = Objects.requireNonNull(prompts);
		this.clock = Objects.requireNonNull(clock);
		if (!llm.enabled() || !config.enabled()) throw new IllegalArgumentException("Notice extraction requires explicit LLM/PDF activation");
	}

	/** 실행 구성(공급자·모델·프롬프트·체크섬·응답 형식). 분석 실행 구성의 1단계 자리에 고정한다. */
	public AssessmentExecutionManifest.ProviderStage configuration() {
		var p = prompts.require(PROMPT);
		return new AssessmentExecutionManifest.ProviderStage(llm.provider(), llm.model(), p.name(), p.checksum(), p.responseSchemaVersion());
	}

	public Outcome extract(UUID requestId, List<AssessmentDocument> documents, List<NoticeExtractionResponseReader.ManifestDocument> manifest) {
		a509.sai42.analysis.llm.application.AssessmentTransactionGuard.requireOutside(AssessmentFailure.Stage.EXTRACTION);
		String body = request(requestId, documents, manifest);
		String sha = RequestHasher.sha256(body);
		String envelope;
		try {
			var reply = http.post().uri(config.path()).contentType(MediaType.APPLICATION_JSON).header(HttpHeaders.AUTHORIZATION, "Bearer " + llm.apiKey())
				.body(body.getBytes(StandardCharsets.UTF_8)).retrieve().toEntity(byte[].class);
			if (reply.getStatusCode().value() != 200) throw fail(kind(reply.getStatusCode().value()), "NOTICE_EXTRACTION_HTTP_" + reply.getStatusCode().value());
			envelope = reply.getBody() == null ? "" : new String(reply.getBody(), StandardCharsets.UTF_8);
		} catch (RestClientResponseException ex) {
			throw fail(kind(ex.getStatusCode().value()), "NOTICE_EXTRACTION_HTTP_" + ex.getStatusCode().value());
		} catch (ResourceAccessException ex) {
			throw fail(AssessmentFailure.Kind.TRANSPORT, "NOTICE_EXTRACTION_TRANSPORT");
		}
		try {
			var root = json.readTree(envelope);
			if ("incomplete".equals(root.path("status").asString())) throw fail(AssessmentFailure.Kind.TRUNCATED, "NOTICE_EXTRACTION_TRUNCATED");
			if (!"completed".equals(root.path("status").asString()) || !llm.model().equals(root.path("model").asString()))
				throw fail(AssessmentFailure.Kind.VALIDATION, "NOTICE_EXTRACTION_PROVIDER_MISMATCH");
			var text = new StringBuilder();
			for (var item : root.path("output")) for (var part : item.path("content")) {
				if ("refusal".equals(part.path("type").asString())) throw fail(AssessmentFailure.Kind.REFUSED, "NOTICE_EXTRACTION_REFUSED");
				if ("output_text".equals(part.path("type").asString())) text.append(part.path("text").asString());
			}
			if (text.isEmpty()) throw fail(AssessmentFailure.Kind.MALFORMED, "NOTICE_EXTRACTION_EMPTY");
			return new Outcome(sha, text.toString());
		} catch (AssessmentFailure ex) {
			throw ex;
		} catch (RuntimeException ex) {
			throw fail(AssessmentFailure.Kind.MALFORMED, "NOTICE_EXTRACTION_MALFORMED");
		}
	}

	String request(UUID requestId, List<AssessmentDocument> documents, List<NoticeExtractionResponseReader.ManifestDocument> manifest) {
		if (documents.isEmpty() || documents.size() > config.maxFiles()) throw fail(AssessmentFailure.Kind.BUDGET, "NOTICE_EXTRACTION_DOCUMENT_BUDGET");
		long bytes = 0;
		var validity = config.minimumUrlValidity().compareTo(llm.timeout()) < 0 ? llm.timeout() : config.minimumUrlValidity();
		for (var doc : documents) {
			if (doc.byteSize() > config.maxTotalBytes() - bytes) throw fail(AssessmentFailure.Kind.BUDGET, "NOTICE_EXTRACTION_DOCUMENT_BUDGET");
			bytes += doc.byteSize();
			if (!config.allowedFileHosts().contains(doc.signedUrl().getHost()) || doc.signedUrl().getPort() != -1 && doc.signedUrl().getPort() != 443
				|| !doc.expiresAt().isAfter(clock.instant().plus(validity)) || !"application/pdf".equals(doc.mimeType()))
				throw fail(AssessmentFailure.Kind.VALIDATION, "NOTICE_EXTRACTION_DOCUMENT_INVALID");
		}
		Map<String, Object> data = new LinkedHashMap<>();
		data.put("requestId", requestId.toString());
		List<Map<String, Object>> list = new ArrayList<>();
		for (var d : manifest) {
			Map<String, Object> entry = new LinkedHashMap<>();
			entry.put("documentId", d.documentId().toString());
			entry.put("role", d.role());
			entry.put("fileName", d.fileName());
			list.add(entry);
		}
		data.put("documentManifest", list);
		List<Object> content = new ArrayList<>();
		// json_object 응답 형식은 입력 메시지에 "json"이 있어야 한다(GMS 400). 다른 1단계 호출기와 같은 머리말을 쓴다.
		content.add(Map.of("type", "input_text", "text", "### JSON DATA\n" + CanonicalHashing.canonicalJson(data)));
		documents.forEach(doc -> content.add(Map.of("type", "input_file", "file_url", doc.signedUrl().toASCIIString())));
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("model", llm.model());
		body.put("instructions", prompts.require(PROMPT).text());
		body.put("input", List.of(Map.of("role", "user", "content", content)));
		body.put("max_output_tokens", Math.min(llm.maxOutputTokens() * 4, MAX_OUTPUT_TOKENS));
		body.put("text", Map.of("format", Map.of("type", "json_object")));
		body.put("store", false);
		String result = CanonicalHashing.canonicalJson(body);
		if (result.length() > llm.maxRequestChars()) throw fail(AssessmentFailure.Kind.BUDGET, "NOTICE_EXTRACTION_REQUEST_BUDGET");
		return result;
	}

	static AssessmentFailure.Kind kind(int status) {
		if (status == 429) return AssessmentFailure.Kind.RATE_LIMITED;
		if (status == 408 || status == 504) return AssessmentFailure.Kind.TIMEOUT;
		if (status >= 500) return AssessmentFailure.Kind.PROVIDER_UNAVAILABLE;
		return AssessmentFailure.Kind.PROVIDER_REJECTED;
	}

	private static AssessmentFailure fail(AssessmentFailure.Kind kind, String code) {
		return new AssessmentFailure(AssessmentFailure.Stage.EXTRACTION, kind, code);
	}
}
