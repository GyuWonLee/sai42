package a509.sai42.company.document;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import a509.sai42.company.document.DocumentRepository.CleanupTarget;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StorageArea;
import a509.sai42.integration.storage.StorageException;

/**
 * 파일(076) 정리. 기업 문서와 소속 확인 서류가 함께 쓴다(저장 위치 앞부분으로 영역을 고른다). 대기 시간이 지난 업로드 예약(UPLOAD_PENDING)과 멈추거나 실패한 삭제(DELETE_PENDING·DELETE_FAILED)를
 * 선점해 저장소에서 지운다(`company`·`notice` 공통 규칙, ERD 076). 선점은 저장소 작업 전에 커밋하고 저장소 삭제는 트랜잭션 밖에서 한다.
 * 업로드와 겹치면 업로드 쪽 완료 전환이 0행이 되어 업로드가 자기 객체를 지운다.
 */
@Component
public class DocumentUploadCleanupJob {

	private static final Logger log = LoggerFactory.getLogger(DocumentUploadCleanupJob.class);
	private static final int BATCH_SIZE = 50;

	private final DocumentRepository documents;
	private final FileStorage fileStorage;
	private final Clock clock;
	private final Duration pendingTimeout;

	DocumentUploadCleanupJob(DocumentRepository documents, FileStorage fileStorage, Clock clock,
		@Value("${sai42.document.upload-pending-timeout:30m}") Duration pendingTimeout) {
		this.documents = documents;
		this.fileStorage = fileStorage;
		this.clock = clock;
		this.pendingTimeout = pendingTimeout;
	}

	@Scheduled(fixedDelayString = "${sai42.document.upload-cleanup-interval:10m}")
	void run() {
		Result result = cleanUp();
		if (result.deleted() > 0 || result.failed() > 0) {
			log.info("기업 문서 파일 정리 deleted={} failed={}", result.deleted(), result.failed());
		}
	}

	/**
	 * 한 번에 최대 {@value #BATCH_SIZE}건.
	 */
	Result cleanUp() {
		int deleted = 0;
		int failed = 0;
		for (CleanupTarget target : documents.claimForCleanup(clock.instant().minus(pendingTimeout), BATCH_SIZE)) {
			if (deleteStored(target)) {
				deleted++;
			} else {
				failed++;
			}
		}
		return new Result(deleted, failed);
	}

	/**
	 * DELETE_PENDING인 파일 하나를 저장소에서 지우고 DELETED로 바꾼다. 실패하면 DELETE_FAILED로 두고 다음 실행에서 다시 한다.
	 * 문서 삭제도 커밋 직후 이 메서드로 바로 지운다.
	 *
	 * @return 지웠으면 true
	 */
	public boolean deleteStored(CleanupTarget target) {
		try {
			StoredLocation location = location(target);
			if (location != null) {
				// 이미 없으면 false지만 지울 것이 없으니 성공이다
				fileStorage.delete(location.area(), location.key());
			}
			documents.markDeleted(target.fileId(), clock.instant().truncatedTo(ChronoUnit.MICROS));
			return true;
		} catch (StorageException e) {
			log.warn("기업 문서 파일을 지우지 못했습니다(다음 실행에서 다시 시도): fileId={}", target.fileId(), e);
			documents.markDeleteFailed(target.fileId());
			return false;
		}
	}

	// 저장 위치 앞부분으로 영역을 고른다(기업 문서·변환본, 소속 확인 서류). 저장 위치가 없거나 모르는 영역이면 지울 객체가 없다
	private static StoredLocation location(CleanupTarget target) {
		if (target.storageUri() != null) {
			for (StorageArea area : StorageArea.values()) {
				String prefix = area.prefix() + "/";
				if (target.storageUri().startsWith(prefix)) {
					return new StoredLocation(area, target.storageUri().substring(prefix.length()));
				}
			}
		}
		log.warn("파일의 저장 위치가 없거나 알 수 없는 영역입니다: fileId={}", target.fileId());
		return null;
	}

	private record StoredLocation(StorageArea area, String key) {
	}

	record Result(int deleted, int failed) {
	}
}
