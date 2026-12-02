package a509.sai42.notice.attachment;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.integration.storage.FileStorage;

/**
 * 007 공고 첨부의 버려진 예약·삭제 대기 정리. 076 기업 문서는 BE1이 따로 정리한다(테이블별, 2026-11-02 회신).
 *
 * <ol>
 *   <li>오래된 UPLOAD_PENDING을 고르고 DELETE_PENDING으로 바꾼 트랜잭션을 먼저 커밋한다.</li>
 *   <li>그 뒤 트랜잭션 밖에서 저장소 객체를 지운다. 이미 없으면 성공으로 본다.</li>
 *   <li>성공하면 DELETED(삭제 시각), 실패하면 DELETE_FAILED. 사유는 1에서 남긴 값을 유지한다.</li>
 *   <li>오래된 DELETE_PENDING(삭제 도중 서버 중단)과 DELETE_FAILED는 다시 골라 2~3을 반복한다.</li>
 * </ol>
 *
 * <p>진입점({@link #cleanAbandoned}·{@link #retryDeletions})은 트랜잭션 밖에서만 부를 수 있다. 활성 트랜잭션 안이면
 * {@link IllegalStateException}을 던져 저장소 삭제가 DB 트랜잭션을 잡은 채 실행되지 않게 한다.</p>
 *
 * <p>선점(DELETE_PENDING 전환)과 결과 기록은 호출한 쪽 트랜잭션과 무관하게 항상 별도 트랜잭션({@code REQUIRES_NEW})으로 커밋한다.
 * 그래서 저장소 삭제 전에 DELETE_PENDING이 확정되고, 바깥 트랜잭션이 롤백돼도 정리 기록은 남는다.</p>
 *
 * <p>STORED·다른 영역 경로 행은 고르지 않는다. <b>실행 연결</b>: {@link NoticeAttachmentScheduler}가 주기 실행한다({@code sai42.notice.attachment.enabled=true}일 때만, 기본 꺼짐).</p>
 */
public class NoticeAttachmentCleanup {

	private static final Logger log = LoggerFactory.getLogger(NoticeAttachmentCleanup.class);

	private final FileStorage storage;
	private final StoredObjectStore objects;
	private final TransactionTemplate transactionTemplate;
	private final NoticeAttachmentStorageSettings settings;

	public NoticeAttachmentCleanup(FileStorage storage, StoredObjectStore objects, TransactionTemplate transactionTemplate,
		NoticeAttachmentStorageSettings settings) {
		this.storage = Objects.requireNonNull(storage, "storage");
		this.objects = Objects.requireNonNull(objects, "objects");
		this.transactionTemplate = TransactionBoundaries.requiresNew(
			Objects.requireNonNull(transactionTemplate, "transactionTemplate"));
		this.settings = Objects.requireNonNull(settings, "settings");
	}

	/** 버려진 예약 정리 1회. */
	public Report cleanAbandoned() {
		TransactionBoundaries.requireNoActiveTransaction("공고 첨부 정리");
		List<StoredObjectStore.Claimed> claimed = transactionTemplate.execute(status -> objects.claimAbandoned(
			settings.abandonAfter(), settings.abandonedDeletionReason(), settings.batchSize()));
		return deleteAll(claimed);
	}

	/** 멈춘 DELETE_PENDING·DELETE_FAILED 재처리 1회. */
	public Report retryDeletions() {
		TransactionBoundaries.requireNoActiveTransaction("공고 첨부 삭제 재처리");
		List<StoredObjectStore.Claimed> claimed = transactionTemplate.execute(status -> objects.claimDeletionRetries(
			settings.deletionRetryAfter(), settings.batchSize()));
		return deleteAll(claimed);
	}

	private Report deleteAll(List<StoredObjectStore.Claimed> claimed) {
		int deleted = 0;
		int failed = 0;
		for (StoredObjectStore.Claimed row : claimed) {
			if (deleteOne(row)) {
				deleted++;
			} else {
				failed++;
			}
		}
		return new Report(claimed.size(), deleted, failed);
	}

	private boolean deleteOne(StoredObjectStore.Claimed row) {
		Optional<String> key = NoticeAttachmentStorageLocation.keyOf(row.storageUri());
		if (key.isEmpty()) {
			// SQL이 공고 첨부 경로만 고르지만 키 형식이 다르면 지우지 않고 실패로 남긴다(다른 파일 보호).
			log.error("정리 대상의 저장 경로 형식이 다름 objectId={}", row.id());
			markFailed(row);
			return false;
		}
		try {
			storage.delete(NoticeAttachmentStorageLocation.AREA, key.get());
		} catch (RuntimeException e) {
			log.warn("첨부 정리 삭제 실패 objectId={}", row.id(), e);
			markFailed(row);
			return false;
		}
		Boolean marked = transactionTemplate.execute(status -> objects.markDeleted(row.id()));
		if (!Boolean.TRUE.equals(marked)) {
			// 그사이 다른 작업자가 같은 행을 처리했다(재처리 경합). 객체 삭제는 멱등이라 결과는 같다.
			log.info("첨부 정리 완료 기록 생략(이미 처리됨) objectId={}", row.id());
		}
		return true;
	}

	private void markFailed(StoredObjectStore.Claimed row) {
		transactionTemplate.executeWithoutResult(status -> objects.markDeleteFailed(row.id()));
	}

	/**
	 * @param claimed 이번에 가져간 행 수
	 * @param deleted 저장소 삭제(또는 이미 없음)를 확인한 행 수
	 * @param failed  DELETE_FAILED로 남긴 행 수
	 */
	public record Report(int claimed, int deleted, int failed) {
	}
}
