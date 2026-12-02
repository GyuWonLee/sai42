package a509.sai42.notice.structuring;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

import a509.sai42.analysis.taskfit.integration.TaskMatchWireBytes;
import tools.jackson.databind.JsonNode;

/**
 * 구조화 v2 다음 모델 요청을 GMS로 보낼 바이트로 만든다(AI 11-10 v2 계약 "해시와 송신 바이트", BE3 159 회신·리뷰).
 *
 * <ul>
 *   <li>보내는 것은 {@code nextModelRequest.request} 본문뿐이다. AI 메타 칸(stage·SHA·callPolicy 등)은 공급자 JSON에 넣지 않는다.</li>
 *   <li>바이트는 AI wire 방식(Python {@code json.dumps(sort_keys=True, separators=(",",":"), ensure_ascii=False)} UTF-8)으로 만든다.
 *       BE3 9.6 송신과 같은 직렬화({@link TaskMatchWireBytes})를 쓴다.</li>
 *   <li>그 바이트의 SHA-256이 AI가 준 {@code wireRequestSha256}과 같을 때만 만들어진다. 다르면 보내지 않고 {@code NOT_SENT}로 남긴다
 *       (자동 유료 재시도 없음). HTTP 클라이언트는 {@link #bytes()}를 다시 직렬화하지 않고 그대로 보낸다.</li>
 *   <li>요청 바이트가 {@link #MAX_REQUEST_BYTES}를 넘거나 {@code store}가 {@code false}가 아니면 만들지 않는다.</li>
 *   <li>SHA는 셋을 따로 둔다: AI canonical {@code requestSha256}, AI {@code wireRequestSha256}, BE 실제 송신 바이트 SHA({@link #sendSha256()}).</li>
 * <li>검증한 바이트가 나중에 바뀌지 않도록(BE3 리뷰 P2) 객체는 {@link #prepare}로만 만들고, 바이트는 받을 때·내줄 때 모두 복사한다.</li>
 * </ul>
 */
public final class StructuringModelRequest {

	/** AI wire 상한과 같은 1 MiB(BE3 11-10 제안: 요청 1MB, 넘으면 NOT_SENT). */
	public static final int MAX_REQUEST_BYTES = 1024 * 1024;

	private final String stage;
	private final String requestSha256;
	private final String wireRequestSha256;
	private final byte[] bytes;
	private final String sendSha256;

	private StructuringModelRequest(String stage, String requestSha256, String wireRequestSha256, byte[] bytes,
									String sendSha256) {
		this.stage = stage;
		this.requestSha256 = requestSha256;
		this.wireRequestSha256 = wireRequestSha256;
		this.bytes = bytes.clone();
		this.sendSha256 = sendSha256;
	}

	/**
	 * @param nextModelRequest 검증을 통과한 v2 준비 응답의 {@code nextModelRequest}
	 * @throws NotSendable 보내면 안 되는 이유(코드). 이 경우 GMS로 가지 않는다
	 */
	public static StructuringModelRequest prepare(JsonNode nextModelRequest) {
		if (nextModelRequest == null || !nextModelRequest.path("request").isObject()) {
			throw new NotSendable("MODEL_REQUEST_MISSING");
		}
		JsonNode request = nextModelRequest.get("request");
		JsonNode store = request.path("store");
		if (!store.isBoolean() || store.asBoolean()) {
			throw new NotSendable("STORE_NOT_FALSE");
		}
		byte[] bytes;
		try {
			bytes = TaskMatchWireBytes.of(request);
		} catch (IllegalArgumentException e) {
			throw new NotSendable("WIRE_UNSERIALIZABLE");
		}
		if (bytes.length > MAX_REQUEST_BYTES) {
			throw new NotSendable("REQUEST_TOO_LARGE");
		}
		String send = sha256(bytes);
		String wire = text(nextModelRequest, "wireRequestSha256");
		if (!send.equals(wire)) {
			throw new NotSendable("WIRE_SHA_MISMATCH");
		}
		return new StructuringModelRequest(text(nextModelRequest, "stage"), text(nextModelRequest, "requestSha256"), wire,
			bytes, send);
	}

	public String stage() {
		return stage;
	}

	/** AI canonical 요청 SHA(기록용, 대조하지 않음). */
	public String requestSha256() {
		return requestSha256;
	}

	/** AI가 계산한 송신 바이트 SHA. */
	public String wireRequestSha256() {
		return wireRequestSha256;
	}

	/** 실제로 보낼 바이트의 복사본. 바꿔도 이 객체의 바이트·SHA는 그대로다. */
	public byte[] bytes() {
		return bytes.clone();
	}

	/** {@link #bytes()}의 SHA-256(= wireRequestSha256). */
	public String sendSha256() {
		return sendSha256;
	}

	public int length() {
		return bytes.length;
	}

	public static String sha256(byte[] bytes) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	private static String text(JsonNode node, String field) {
		JsonNode value = node.path(field);
		return value.isString() ? value.asString() : null;
	}

	@Override
	public boolean equals(Object o) {
		return o instanceof StructuringModelRequest r && sendSha256.equals(r.sendSha256) && Objects.equals(stage, r.stage);
	}

	@Override
	public int hashCode() {
		return sendSha256.hashCode();
	}

	@Override
	public String toString() {
		return "StructuringModelRequest[stage=" + stage + ", bytes=" + bytes.length + ", sendSha256=" + sendSha256 + "]";
	}

	/** 보낼 수 없음({@code NOT_SENT}). {@code code}: MODEL_REQUEST_MISSING·STORE_NOT_FALSE·WIRE_UNSERIALIZABLE·REQUEST_TOO_LARGE·WIRE_SHA_MISMATCH */
	public static class NotSendable extends IllegalStateException {

		private final String code;

		public NotSendable(String code) {
			super(code);
			this.code = code;
		}

		public String code() {
			return code;
		}
	}
}
