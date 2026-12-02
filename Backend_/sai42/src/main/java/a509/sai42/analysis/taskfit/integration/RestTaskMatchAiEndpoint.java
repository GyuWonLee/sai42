package a509.sai42.analysis.taskfit.integration;

import java.util.Objects;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 9.6 AI 준비·후처리 HTTP(11-11). 상태 코드와 본문을 그대로 돌려준다(오류 봉투 포함): 판단은 {@link LedgerTaskMatchClient}가 한다.
 * 한 번만 부르고 재시도하지 않는다. 본문이 JSON이 아니면 본문 없이 상태만 돌려준다. 토큰은 로그·예외 메시지에 넣지 않는다.
 */
public final class RestTaskMatchAiEndpoint implements LedgerTaskMatchClient.AiEndpoint {

	static final String PREPARE_PATH = "/internal/v1/task-matches/prepare";
	static final String VALIDATE_PATH = "/internal/v1/task-matches";

	private final RestClient http;
	private final String token;
	private final CallDeadline deadline;
	private final JsonMapper json = new JsonMapper();

	public RestTaskMatchAiEndpoint(RestClient http, String token) {
		this(http, token, DEFAULT_LIMIT);
	}

	/** @param limit 호출 한 번의 전체 제한(연결·응답 수신 포함, 인프라 11-11 초기값 30초) */
	public RestTaskMatchAiEndpoint(RestClient http, String token, java.time.Duration limit) {
		this.http = Objects.requireNonNull(http);
		if (token == null || token.isBlank()) throw new IllegalArgumentException("internal token");
		this.token = token;
		this.deadline = new CallDeadline(limit);
	}

	static final java.time.Duration DEFAULT_LIMIT = java.time.Duration.ofSeconds(30);

	@Override
	public Reply prepare(ObjectNode body) {
		return post(PREPARE_PATH, body);
	}

	@Override
	public Reply validate(ObjectNode body) {
		return post(VALIDATE_PATH, body);
	}

	private Reply post(String path, ObjectNode body) {
		return deadline.call(() -> exchange(path, body));
	}

	private Reply exchange(String path, ObjectNode body) {
		try {
			var entity = http.post().uri(path).contentType(MediaType.APPLICATION_JSON).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
				.body(json.writeValueAsBytes(body)).retrieve().toEntity(byte[].class);
			return new Reply(entity.getStatusCode().value(), parse(entity.getBody()));
		} catch (RestClientResponseException ex) {
			return new Reply(ex.getStatusCode().value(), parse(ex.getResponseBodyAsByteArray()));
		}
	}

	private JsonNode parse(byte[] body) {
		if (body == null || body.length == 0) return null;
		try {
			return json.readTree(body);
		} catch (RuntimeException ex) {
			return null;
		}
	}
}
