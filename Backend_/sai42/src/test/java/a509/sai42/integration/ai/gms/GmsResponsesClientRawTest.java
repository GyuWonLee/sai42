package a509.sai42.integration.ai.gms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpRequest;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.web.client.RestClient;

import com.sun.net.httpserver.HttpServer;

import a509.sai42.integration.ai.gms.GmsResponsesClient.RawFailure;
import tools.jackson.databind.json.JsonMapper;

class GmsResponsesClientRawTest {
	private static final byte[] REQUEST = "{ \"한글\" : 1e0 }\r\n".getBytes(StandardCharsets.UTF_8);
	private static final JsonMapper JSON = JsonMapper.builder().build();

	@Test
	void loopback_preserves_wire_and_non_json_response_once() throws Exception {
		AtomicReference<byte[]> received = new AtomicReference<>();
		AtomicReference<String> auth = new AtomicReference<>();
		AtomicInteger calls = new AtomicInteger();
		byte[] answer = {0, (byte) 0xff, 13, 10, 32};
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/responses", exchange -> {
			calls.incrementAndGet();
			received.set(exchange.getRequestBody().readAllBytes());
			auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
			exchange.sendResponseHeaders(201, answer.length);
			exchange.getResponseBody().write(answer);
			exchange.close();
		});
		server.start();
		try {
			var client = new GmsResponsesClient(RestClient.builder()
				.baseUrl("http://127.0.0.1:" + server.getAddress().getPort()).build(), "synthetic-key", JSON);
			var result = client.sendExact(REQUEST);
			assertThat(received.get()).isEqualTo(REQUEST);
			assertThat(auth.get()).isEqualTo("Bearer synthetic-key");
			assertThat(result.httpStatus()).isEqualTo(201);
			assertThat(result.body()).isEqualTo(answer);
			assertThat(result.failure()).isNull();
			assertThat(result.complete()).isTrue();
			assertThat(result.responseBytesObserved()).isEqualTo(answer.length);
			assertThat(calls.get()).isEqualTo(1);
		} finally {
			server.stop(0);
		}
	}


	@Test
	void structuring_contract_prepared_bytes_reach_http_unchanged() throws Exception {
		try (InputStream in = getClass().getResourceAsStream("/contracts/ai-structuring-v2/normal/01.response.json")) {
			var next = JSON.readTree(in).get("nextModelRequest");
			var prepared = a509.sai42.notice.structuring.StructuringModelRequest.prepare(next);
			Fixture f = fixture(200, new HttpHeaders(), new ByteArrayInputStream(new byte[]{123, 125}));
			f.client().sendExact(prepared.bytes());
			assertThat(f.wire().toByteArray()).isEqualTo(prepared.bytes());
			assertThat(a509.sai42.notice.structuring.StructuringModelRequest.sha256(f.wire().toByteArray()))
				.isEqualTo(prepared.wireRequestSha256());
		}
	}

	@Test
	void http_errors_keep_raw_body_status_and_429_retry_after_without_retry() throws Exception {
		for (int status : new int[]{400, 429, 500, 503}) {
			byte[] body = ("not JSON: " + status + "\r\n").getBytes(StandardCharsets.UTF_8);
			HttpHeaders headers = new HttpHeaders();
			headers.set(HttpHeaders.RETRY_AFTER, "17");
			Fixture f = fixture(status, headers, new ByteArrayInputStream(body));
			var result = f.client().sendExact(REQUEST);
			assertThat(result.httpStatus()).isEqualTo(status);
			assertThat(result.body()).isEqualTo(body);
			assertThat(result.failure()).isEqualTo(RawFailure.HTTP_ERROR);
			assertThat(result.complete()).isTrue();
			assertThat(result.retryAfter()).isEqualTo(status == 429 ? Duration.ofSeconds(17) : null);
			assertThat(f.calls().get()).isEqualTo(1);
		}
	}

	@Test
	void empty_success_is_a_complete_empty_byte_array() throws Exception {
		var result = fixture(204, new HttpHeaders(), InputStream.nullInputStream()).client().sendExact(REQUEST);
		assertThat(result.httpStatus()).isEqualTo(204);
		assertThat(result.body()).isEmpty();
		assertThat(result.failure()).isNull();
		assertThat(result.complete()).isTrue();
	}

	@Test
	void exact_limit_is_complete_but_one_more_byte_is_not() throws Exception {
		for (int delta : new int[]{0, 1}) {
			byte[] data = new byte[GmsResponsesClient.RAW_RESPONSE_MAX_BYTES + delta];
			Arrays.fill(data, (byte) 0x7f);
			var result = fixture(200, new HttpHeaders(), new ByteArrayInputStream(data)).client().sendExact(REQUEST);
			assertThat(result.body()).hasSize(GmsResponsesClient.RAW_RESPONSE_MAX_BYTES);
			assertThat(result.responseBytesObserved()).isEqualTo(data.length);
			assertThat(result.complete()).isEqualTo(delta == 0);
			assertThat(result.failure()).isEqualTo(delta == 0 ? null : RawFailure.RESPONSE_TOO_LARGE);
		}
	}

	@Test
	void broken_body_preserves_prefix_and_status_without_marking_complete() throws Exception {
		for (boolean timeout : new boolean[]{false, true}) {
			InputStream broken = new InputStream() {
				int count;
				@Override public int read() throws IOException {
					if (count++ == 0) return 65;
					throw timeout ? new SocketTimeoutException("synthetic") : new IOException("synthetic");
				}
				@Override public int read(byte[] b, int off, int len) throws IOException {
					if (count++ == 0) { b[off] = 65; return 1; }
					throw timeout ? new SocketTimeoutException("synthetic") : new IOException("synthetic");
				}
			};
			var result = fixture(200, new HttpHeaders(), broken).client().sendExact(REQUEST);
			assertThat(result.httpStatus()).isEqualTo(200);
			assertThat(result.body()).containsExactly((byte) 65);
			assertThat(result.failure()).isEqualTo(timeout ? RawFailure.TIMEOUT : RawFailure.CALL_FAILED);
			assertThat(result.responseBytesObserved()).isEqualTo(1);
			assertThat(result.complete()).isFalse();
		}
	}

	@Test
	void advertised_length_mismatch_is_incomplete() throws Exception {
		HttpHeaders headers = new HttpHeaders();
		headers.setContentLength(5);
		var result = fixture(200, headers, new ByteArrayInputStream(new byte[]{1, 2})).client().sendExact(REQUEST);
		assertThat(result.failure()).isEqualTo(RawFailure.CALL_FAILED);
		assertThat(result.complete()).isFalse();
		assertThat(result.body()).containsExactly((byte) 1, (byte) 2);
	}

	@Test
	void transport_failure_separates_connection_from_timeouts_and_uncertain_failure() throws Exception {
		IOException[] errors = {new ConnectException("synthetic"), new HttpConnectTimeoutException("synthetic"),
			new HttpTimeoutException("synthetic"), new SocketTimeoutException("synthetic"), new IOException("synthetic")};
		RawFailure[] failures = {RawFailure.CONNECTION_FAILED, RawFailure.CONNECTION_FAILED, RawFailure.TIMEOUT,
			RawFailure.TIMEOUT, RawFailure.CALL_FAILED};
		for (int i = 0; i < errors.length; i++) {
			AtomicInteger calls = new AtomicInteger();
			IOException error = errors[i];
			RestClient rest = RestClient.builder().baseUrl("http://127.0.0.1")
				.requestFactory((uri, method) -> { calls.incrementAndGet(); throw error; }).build();
			var result = new GmsResponsesClient(rest, "synthetic", JSON).sendExact(REQUEST);
			assertThat(result.failure()).isEqualTo(failures[i]);
			assertThat(result.httpStatus()).isNull();
			assertThat(result.body()).isNull();
			assertThat(result.complete()).isFalse();
			assertThat(calls.get()).isEqualTo(1);
		}
	}

	@Test
	void retry_after_http_date_and_invalid_value_are_supported() throws Exception {
		HttpHeaders headers = new HttpHeaders();
		headers.set(HttpHeaders.RETRY_AFTER, java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC).plusDays(1)
			.format(java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME));
		assertThat(fixture(429, headers, InputStream.nullInputStream()).client().sendExact(REQUEST).retryAfter()).isPositive();
		headers.set(HttpHeaders.RETRY_AFTER, "invalid");
		assertThat(fixture(429, headers, InputStream.nullInputStream()).client().sendExact(REQUEST).retryAfter()).isNull();
	}

	@Test
	void result_does_not_expose_mutable_body_and_null_request_is_rejected() throws Exception {
		var client = fixture(200, new HttpHeaders(), new ByteArrayInputStream(new byte[]{5})).client();
		var result = client.sendExact(REQUEST);
		byte[] body = result.body(); body[0] = 7;
		assertThat(result.body()).containsExactly((byte) 5);
		assertThatThrownBy(() -> client.sendExact(null)).isInstanceOf(NullPointerException.class);
	}

	private record Fixture(GmsResponsesClient client, AtomicInteger calls, ByteArrayOutputStream wire) { }

	private Fixture fixture(int status, HttpHeaders headers, InputStream body) throws Exception {
		ClientHttpResponse response = mock(ClientHttpResponse.class);
		when(response.getStatusCode()).thenReturn(HttpStatusCode.valueOf(status));
		when(response.getHeaders()).thenReturn(headers);
		when(response.getBody()).thenReturn(body);
		ClientHttpRequest request = mock(ClientHttpRequest.class);
		when(request.getHeaders()).thenReturn(new HttpHeaders());
		ByteArrayOutputStream wire = new ByteArrayOutputStream();
		when(request.getBody()).thenReturn(wire);
		when(request.execute()).thenReturn(response);
		AtomicInteger calls = new AtomicInteger();
		RestClient rest = RestClient.builder().baseUrl("http://127.0.0.1")
			.requestFactory((uri, method) -> { calls.incrementAndGet(); return request; }).build();
		return new Fixture(new GmsResponsesClient(rest, "synthetic", JSON), calls, wire);
	}
}
