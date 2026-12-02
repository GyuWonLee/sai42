package a509.sai42.integration.storage;

/**
 * 저장소 입출력 실패. 메시지에 서명 URL·인증 정보를 넣지 않는다.
 */
public class StorageException extends RuntimeException {

	public StorageException(String message) {
		super(message);
	}

	public StorageException(String message, Throwable cause) {
		super(message, cause);
	}
}
