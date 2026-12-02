package a509.sai42.common.logging;

import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.MDC;

/**
 * 스케줄러·워커에서 비동기 작업 ID를 MDC에 넣고, 끝나면 이전 값으로 되돌린다.
 *
 * <pre>
 * try (MdcScope scope = MdcScope.with(MdcKeys.EVENT_ID, eventId)
 *         .and(MdcKeys.DISPATCH_REQUEST_ID, dispatchRequestId)) {
 *     ...
 * }
 * </pre>
 */
public final class MdcScope implements AutoCloseable {

	private final Map<String, String> previous = new LinkedHashMap<>();

	private MdcScope() {
	}

	public static MdcScope with(String key, Object value) {
		return new MdcScope().and(key, value);
	}

	public MdcScope and(String key, Object value) {
		if (!previous.containsKey(key)) {
			previous.put(key, MDC.get(key));
		}
		if (value == null) {
			MDC.remove(key);
		} else {
			MDC.put(key, value.toString());
		}
		return this;
	}

	@Override
	public void close() {
		previous.forEach((key, value) -> {
			if (value == null) {
				MDC.remove(key);
			} else {
				MDC.put(key, value);
			}
		});
	}
}
