package a509.sai42.common.logging;

/**
 * 로그 MDC 키. logback 패턴과 같은 이름을 쓴다.
 */
public final class MdcKeys {

	public static final String REQUEST_ID = "requestId";
	public static final String JOB_ID = "jobId";
	public static final String EVENT_ID = "eventId";
	public static final String DISPATCH_REQUEST_ID = "dispatchRequestId";

	private MdcKeys() {
	}
}
