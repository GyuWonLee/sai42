package a509.sai42.notice.structuring;

/**
 * GMS 모델 송신(구조화 실행기 가운데 구간의 유료 호출). {@link StructuringModelRequest#bytes()}를 <b>다시 직렬화하지 않고 그대로</b>
 * 보내야 한다(송신 SHA = AI wireRequestSha256, 159가 같은 SHA를 남김).
 *
 * <p>AI GMS 공용 클라이언트에 검증 바이트를 그대로 보내는 공개 메서드가 생기면 그걸로 구현한다. 구현 빈이 없으면
 * {@link PostprocessModelStage#available()}이 false라 실행기가 새 시도를 시작하지 않는다.</p>
 */
public interface NoticeModelSender {

	/**
	 * 한 번만 보낸다(재시도 없음). 연결 전에 실패해 보내지 않았음이 확실하면 FAILED, 보냈는지 모르면(시간 초과·끊김·5xx) UNKNOWN.
	 */
	Reply send(StructuringModelRequest request);

	/**
	 * @param status            RESPONDED·FAILED·UNKNOWN
	 * @param httpStatus        HTTP 상태(없으면 null)
	 * @param body              받은 응답 바이트(없으면 null). RESPONDED가 아니면 <b>끝까지 받지 못한 접두부</b>일 수 있다 — 159에 그대로
	 *                          남기되 후처리에는 넘기지 않는다
	 * @param errorCode         실패 사유(RESPONDED면 null)
	 * @param providerRequestId 공급자 요청 id(있으면)
	 * @param modelName         응답 모델명(있으면)
	 * @param inputTokens       입력 토큰(있으면)
	 * @param outputTokens      출력 토큰(있으면)
	 * @param observedBytes     실제로 관측한 응답 바이트 수(모르면 null). 상한 초과면 상한+1 이상의 하한값
	 * @param complete          응답을 끝까지 받았는지(모르면 null). false면 RESPONDED가 될 수 없다
	 */
	record Reply(String status, Integer httpStatus, byte[] body, String errorCode, String providerRequestId, String modelName,
				 Integer inputTokens, Integer outputTokens, Long observedBytes, Boolean complete) {

		/** 수신 크기·완전 수신 여부를 따로 주지 않는 형식: 본문이 있으면 그 길이만큼 끝까지 받은 것으로 본다. */
		public Reply(String status, Integer httpStatus, byte[] body, String errorCode, String providerRequestId, String modelName,
			Integer inputTokens, Integer outputTokens) {
			this(status, httpStatus, body, errorCode, providerRequestId, modelName, inputTokens, outputTokens,
				body == null ? null : (long) body.length, body == null ? null : Boolean.TRUE);
		}

		public static Reply responded(int httpStatus, byte[] body) {
			return new Reply("RESPONDED", httpStatus, body, null, null, null, null, null);
		}
	}
}
