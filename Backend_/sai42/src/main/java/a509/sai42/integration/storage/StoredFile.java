package a509.sai42.integration.storage;

/**
 * 저장 결과. sha256은 저장하면서 계산한 실제 내용 해시다(멱등 요청 해시와 비교·중복 판별에 쓴다).
 */
public record StoredFile(StorageArea area, String key, long size, String sha256, String contentType) {
}
