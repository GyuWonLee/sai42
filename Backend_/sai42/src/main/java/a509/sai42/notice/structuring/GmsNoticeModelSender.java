package a509.sai42.notice.structuring;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import a509.sai42.integration.ai.gms.GmsResponsesClient;
import a509.sai42.integration.ai.gms.GmsResponsesClient.RawFailure;
import a509.sai42.integration.ai.gms.GmsResponsesClient.RawOutcome;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 구조화 실행기의 GMS 송신({@link NoticeModelSender}) — AI {@link GmsResponsesClient#sendExact}(11-11)로 검증한 바이트를 그대로
 * 보내고 원응답 바이트를 받는다. 다시 보내지 않는다.
 *
 * <p>159 상태(AI 인계 표 그대로):</p>
 * <table>
 *   <tr><th>sendExact 결과</th><th>Reply</th></tr>
 *   <tr><td>CONNECTION_FAILED(송신 전 연결 실패 확실)</td><td>FAILED</td></tr>
 *   <tr><td>complete·2xx·failure 없음</td><td>RESPONDED(원응답 바이트, usage·모델·id)</td></tr>
 *   <tr><td>complete·429</td><td>FAILED(거절)</td></tr>
 *   <tr><td>complete=false, RESPONSE_TOO_LARGE·TIMEOUT·CALL_FAILED</td><td>UNKNOWN(운영자 확인)</td></tr>
 *   <tr><td>그 밖의 완전 수신 HTTP 오류</td><td>UNKNOWN</td></tr>
 * </table>
 * 2xx라도 complete=false면 RESPONDED로 남기지 않는다(불완전 응답의 SHA는 원응답 SHA가 아니다).
 * 받은 바이트(불완전하면 접두부)·관측 크기·완전 수신 여부는 결과와 관계없이 {@link Reply}에 실어 159까지 넘긴다.
 */
public class GmsNoticeModelSender implements NoticeModelSender {

	private final GmsResponsesClient client;
	private final JsonMapper json;

	public GmsNoticeModelSender(GmsResponsesClient client, JsonMapper json) {
		this.client = client;
		this.json = json;
	}

	@Override
	public Reply send(StructuringModelRequest request) {
		RawOutcome raw;
		try {
			raw = client.sendExact(request.bytes());
		} catch (RuntimeException e) {
			// 클라이언트가 예외로 끝나면 보냈는지 모른다
			return new Reply("UNKNOWN", null, null, "CALL_FAILED", null, null, null, null);
		}
		return reply(raw);
	}

	Reply reply(RawOutcome raw) {
		Integer status = raw.httpStatus();
		// 받은 만큼(접두부 포함)·관측 크기·완전 수신 여부는 어떤 결과든 159에 그대로 넘긴다(AI 리뷰 P2)
		byte[] received = raw.body();
		Long observed = raw.responseBytesObserved();
		boolean complete = raw.complete();
		if (raw.failure() == RawFailure.CONNECTION_FAILED) {
			return new Reply("FAILED", status, received, RawFailure.CONNECTION_FAILED.name(), null, null, null, null, observed, complete);
		}
		if (!complete) {
			String code = raw.failure() == null ? "RESPONSE_INCOMPLETE" : raw.failure().name();
			return new Reply("UNKNOWN", status, received, code, null, null, null, null, observed, false);
		}
		if (raw.failure() == null && status != null && status >= 200 && status < 300 && received != null) {
			JsonNode tree = readQuietly(received);
			return new Reply("RESPONDED", status, received, null, text(tree, "id"), text(tree, "model"),
				integer(tree, "input_tokens"), integer(tree, "output_tokens"), observed, true);
		}
		if (status != null && status == 429) {
			return new Reply("FAILED", status, received, "HTTP_429", null, null, null, null, observed, true);
		}
		return new Reply("UNKNOWN", status, received, status == null ? "CALL_FAILED" : "HTTP_" + status, null, null, null, null,
			observed, true);
	}

	private JsonNode readQuietly(byte[] body) {
		try {
			return json.readTree(body);
		} catch (RuntimeException e) {
			// 원응답은 그대로 남기고 해석은 후처리가 한다. 여기서는 부가 정보(id·usage)만 못 읽는다
			return null;
		}
	}

	private static String text(JsonNode tree, String field) {
		JsonNode v = tree == null ? null : tree.get(field);
		return v != null && v.isString() && !v.asString().isBlank() ? v.asString() : null;
	}

	private static Integer integer(JsonNode tree, String field) {
		JsonNode v = tree == null ? null : tree.path("usage").get(field);
		return v != null && v.isIntegralNumber() ? v.asInt() : null;
	}

	/** GMS 키가 있을 때만(AiServiceConfig의 GmsResponsesClient와 같은 조건) 송신기를 만든다. 없으면 가운데 구간이 available=false. */
	@Configuration(proxyBeanMethods = false)
	static class Config {

		@Bean
		@ConditionalOnExpression("!'${sai42.gms.api-key:}'.isBlank()")
		NoticeModelSender gmsNoticeModelSender(GmsResponsesClient client, JsonMapper json) {
			return new GmsNoticeModelSender(client, json);
		}
	}
}
