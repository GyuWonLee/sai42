package a509.sai42.integration.storage;

public class StoredObjectNotFoundException extends StorageException {

	public StoredObjectNotFoundException(StorageArea area, String key) {
		super("저장된 파일이 없습니다: " + area.prefix() + "/" + key);
	}
}
