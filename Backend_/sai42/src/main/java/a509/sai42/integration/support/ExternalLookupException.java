package a509.sai42.integration.support;

/**
 * 외부 조회 실패(연결 실패·시간 초과·HTTP 오류·원천 오류 코드·해석 실패). 실패 내용은 api_call에 이미 기록되어 있다.
 * 메시지에는 인증키·원문을 넣지 않는다.
 */
public class ExternalLookupException extends RuntimeException {

	private final String sourceSystem;

	public ExternalLookupException(String sourceSystem, String message) {
		super(sourceSystem + ": " + message);
		this.sourceSystem = sourceSystem;
	}

	public String getSourceSystem() {
		return sourceSystem;
	}
}
