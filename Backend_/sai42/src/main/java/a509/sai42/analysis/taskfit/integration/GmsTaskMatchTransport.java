package a509.sai42.analysis.taskfit.integration;

import java.time.Duration;
import java.util.Objects;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

/**
 * 9.6 GMS 송신(11-11). AI가 준비한 본문 바이트를 그대로 보내고 원응답 바이트를 그대로 돌려준다(재직렬화·재시도 없음).
 * 원장 기록은 {@link LedgerTaskMatchClient}가 송신 전후에 한다. 연결 실패·전체 제한 초과는 예외로 올려 원장이 불명(UNKNOWN)으로
 * 정리하게 둔다(다시 보내지 않음).
 */
public final class GmsTaskMatchTransport implements LedgerTaskMatchClient.GmsTransport {

	private final RestClient http;
	private final String path;
	private final String apiKey;
	private final CallDeadline deadline;

	public GmsTaskMatchTransport(RestClient http, String path, String apiKey) {
		this(http, path, apiKey, RestTaskMatchAiEndpoint.DEFAULT_LIMIT);
	}

	/** @param limit 송신 한 번의 전체 제한(연결·응답 수신 포함) */
	public GmsTaskMatchTransport(RestClient http, String path, String apiKey, Duration limit) {
		this.http = Objects.requireNonNull(http);
		this.path = Objects.requireNonNull(path);
		if (apiKey == null || apiKey.isBlank()) throw new IllegalArgumentException("GMS key");
		this.apiKey = apiKey;
		this.deadline = new CallDeadline(limit);
	}

	@Override
	public Reply send(byte[] exactBody) {
		return deadline.call(() -> exchange(exactBody));
	}

	private Reply exchange(byte[] exactBody) {
		try {
			var entity = http.post().uri(path).contentType(MediaType.APPLICATION_JSON).header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
				.body(exactBody).retrieve().toEntity(byte[].class);
			return new Reply(entity.getStatusCode().value(), entity.getBody());
		} catch (RestClientResponseException ex) {
			return new Reply(ex.getStatusCode().value(), ex.getResponseBodyAsByteArray());
		}
	}
}
