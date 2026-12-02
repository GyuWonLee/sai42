package a509.sai42.integration.ai.parse;

import java.util.Objects;

import a509.sai42.integration.ai.parse.DocumentProcessContract.Accepted;
import a509.sai42.integration.ai.parse.DocumentProcessContract.Status;

/**
 * 접수·상태 응답을 BE2 다음 동작으로 바꾸는 순수 함수. 작업 상태(QUEUED~CANCELLED)는 015 run_status와 같은 5값이라 그대로 대응한다.
 * 문서 결과 상태(PARSED·PARTIAL·NO_TEXT·UNSUPPORTED_FORMAT·PARSE_FAILED)는 작업 상태와 따로 두고 006 상태로 바꾸지 않는다
 * (006 매핑은 AI 제안 단계·BE2 미확정).
 *
 * <p><b>재시도 판단을 하지 않는다.</b> {@code retryable}은 AI가 준 힌트로만 남긴다(자동 재시도 명령 아님). 새 시도(새 015 행 =
 * 새 serviceJobId, 더 큰 attemptNo, 새 URL)를 만들지는 재시도 횟수·URL 유효기간 정책 합의 뒤 호출자가 정한다.</p>
 */
public final class DocumentProcessProgress {

	/** 결과 만료로 닫을 때 015 error_code(AI 410 오류 코드와 같은 값). */
	public static final String RESULT_EXPIRED = "RESULT_EXPIRED";

	private DocumentProcessProgress() {
	}

	public enum Action {
		/** QUEUED·PROCESSING: 같은 aiJobId로 다시 조회(시도 번호를 올리지 않음) */
		POLL,
		/** SUCCEEDED·결과 있음: 결과 조회 */
		FETCH_RESULT,
		/**
		 * SUCCEEDED인데 AI 보관 기한이 지나 결과가 없음. BE2가 결과를 보존하지 못했으므로 015는 SUCCEEDED가 아닌 FAILED
		 * ({@value DocumentProcessProgress#RESULT_EXPIRED})로 닫는다(015 SUCCEEDED = 검증된 결과를 받음). 새 시도 여부는 정책 결정
		 */
		RESULT_EXPIRED,
		/** FAILED: 015를 FAILED로 종료. 새 시도 여부는 정책 결정 */
		FINISH_FAILED,
		/** CANCELLED: 015를 CANCELLED로 종료 */
		FINISH_CANCELLED
	}

	/**
	 * @param terminal        015 종료 상태(SUCCEEDED·FAILED·CANCELLED). 진행 중이면 null
	 * @param errorCode       AI 오류 코드(예: SIGNED_URL_EXPIRED, DOWNLOAD_FAILED, HASH_MISMATCH)
	 * @param retryableHint   AI의 retryable 값(정보). 이 값만으로 재시도하지 않는다
	 */
	public record Decision(Action action, String terminal, String errorCode, Boolean retryableHint) {
	}

	/** 접수 결과: EXISTING_JOB은 같은 시도의 기존 작업(URL만 바꿔 보냈어도 새 다운로드·재실행이 아니다). */
	public static boolean isNewExecution(Accepted accepted) {
		Objects.requireNonNull(accepted, "accepted");
		return accepted.requestDisposition() == DocumentProcessContract.RequestDisposition.CREATED;
	}

	public static Decision decide(Status status) {
		Objects.requireNonNull(status, "status");
		return switch (status.status()) {
			case QUEUED, PROCESSING -> new Decision(Action.POLL, null, null, null);
			case SUCCEEDED -> Boolean.TRUE.equals(status.resultExpired()) || !Boolean.TRUE.equals(status.resultAvailable())
				? new Decision(Action.RESULT_EXPIRED, "FAILED", RESULT_EXPIRED, null)
				: new Decision(Action.FETCH_RESULT, "SUCCEEDED", null, null);
			case FAILED -> new Decision(Action.FINISH_FAILED, "FAILED", status.error() == null ? null : status.error().code(),
				status.error() == null ? null : status.error().retryable());
			case CANCELLED -> new Decision(Action.FINISH_CANCELLED, "CANCELLED",
				status.error() == null ? null : status.error().code(), null);
		};
	}
}
