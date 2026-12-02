package a509.sai42.notice.attachment;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.integration.procurement.attachment.AttachmentDownloadFailure;
import a509.sai42.integration.procurement.attachment.AttachmentFetchOutcome;
import a509.sai42.integration.procurement.attachment.AttachmentFileNames;
import a509.sai42.integration.procurement.attachment.NoticeAttachmentDownloader;
import a509.sai42.integration.procurement.attachment.NoticeAttachmentSource;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StoredFile;

/**
 * 공고 첨부 1건을 받아 007에 저장하고 006에 연결한다.
 *
 * <p>순서(BE1 공용 처리 기준, 2026-11-02 회신):</p>
 * <ol>
 *   <li>원천을 임시 파일로 받아 해시·크기를 계산한다(007 {@code content_hash}·{@code byte_size} NOT NULL이라 예약 전에 필요).</li>
 *   <li>저장 키를 정하고 007 예약 행(UPLOAD_PENDING)을 커밋한다.</li>
 *   <li>트랜잭션 밖에서 저장소에 올린다.</li>
 *   <li>한 트랜잭션에서 007 UPLOAD_PENDING → STORED와 006 연결(저장 객체·DOWNLOADED·해시)을 함께 한다.
 *       어느 하나라도 안 되면 둘 다 반영하지 않는다.</li>
 *   <li>완료 갱신이 0행이면 현재 상태로 원인을 나눈다({@link Result}).</li>
 * </ol>
 *
 * <p><b>트랜잭션 경계</b></p>
 * <ul>
 *   <li>운영 진입점 {@link #store}는 트랜잭션 밖에서만 부를 수 있다. 활성 트랜잭션 안에서 부르면 아무것도 하지 않고
 *       {@link IllegalStateException}을 던진다. 그래서 다운로드·업로드·보상 삭제가 DB 트랜잭션(과 연결)을 잡은 채 실행되지 않는다.
 *       {@code REQUIRES_NEW}가 끝나면 바깥 트랜잭션이 다시 이어지므로 전파 설정만으로는 이를 보장할 수 없다.</li>
 *   <li>예약 INSERT와 늦은 업로드 재정리 기록은 항상 {@code REQUIRES_NEW}로 먼저 커밋한다(진입점 제한과 별개의 방어).</li>
 *   <li>완료(007 STORED + 006 연결)도 트랜잭션 밖에서만 부를 수 있고, 자기 트랜잭션 하나로 둘을 함께 반영한다.
 *       006 연결이 거절되면 그 트랜잭션 전체를 롤백한다(STORED도 되돌림). 앱 트랜잭션 관리자({@code JpaTransactionManager})가
 *       {@code NESTED}(savepoint)를 허용하지 않으므로(2026-11-02 확인) 업무 트랜잭션에 savepoint로 참여하는 방식은 쓰지 않는다.
 *       따라서 006 행은 저장 호출 전에 커밋돼 있어야 한다.</li>
 *   <li>저장소 호출(업로드·보상 삭제)은 활성 트랜잭션이 없을 때만 한다. 보상 삭제는 방어적으로 한 번 더 확인해, 트랜잭션 안이면
 *       저장소를 부르지 않고 DB 기록(삭제 대기 상태 또는 DELETED→DELETE_FAILED 되돌림)만 남겨 정리 작업에 맡긴다.
 *       DELETED→DELETE_FAILED 되돌림은 {@code deletion_reason}이 버려진 예약 정리 사유인 행에만 허용한다(BE1 합의, 2026-11-03).</li>
 *   <li>{@code REQUIRES_NEW}는 바깥 트랜잭션의 연결을 쥔 채 연결을 하나 더 요구한다. 진입점 제한으로 운영 경로에서는 겹치지 않지만,
 *       연결 풀 크기는 동시에 실행되는 저장·정리 작업 수와 다른 요청이 쓰는 연결까지 고려해 정해야 한다(최소 개수만으로 충분하지 않다).</li>
 * </ul>
 *
 * <p><b>실행 연결</b>: {@link NoticeAttachmentRunConfig}가 {@code sai42.notice.attachment.enabled=true}일 때만 빈으로 만든다(기본 꺼짐,
 * {@code retention_class}·운영 설정값은 기본값 없음. UPLOAD_PENDING 공용 DOMAIN은 BE1 {@code V202611031000_01}, {@code storage_uri}는 {@code notice-attachments/{key}}). 006 {@code original_name}·파일명 출처·다운로드 실패의 006 상태 대응은
 * 이 클래스가 바꾸지 않는다(BE3 확인 대기).</p>
 */
public class NoticeAttachmentStorer {

	private static final Logger log = LoggerFactory.getLogger(NoticeAttachmentStorer.class);

	private final NoticeAttachmentDownloader downloader;
	private final FileStorage storage;
	private final StoredObjectStore objects;
	private final JdbcTemplate jdbcTemplate;
	private final TransactionTemplate ownTransaction;
	private final TransactionTemplate completionTransaction;
	private final NoticeAttachmentStorageSettings settings;
	private final Path tempDirectory;

	public NoticeAttachmentStorer(NoticeAttachmentDownloader downloader, FileStorage storage, StoredObjectStore objects,
		JdbcTemplate jdbcTemplate, TransactionTemplate transactionTemplate, NoticeAttachmentStorageSettings settings,
		Path tempDirectory) {
		this.downloader = Objects.requireNonNull(downloader, "downloader");
		this.storage = Objects.requireNonNull(storage, "storage");
		this.objects = Objects.requireNonNull(objects, "objects");
		this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
		Objects.requireNonNull(transactionTemplate, "transactionTemplate");
		this.ownTransaction = TransactionBoundaries.requiresNew(transactionTemplate);
		this.completionTransaction = TransactionBoundaries.required(transactionTemplate);
		this.settings = Objects.requireNonNull(settings, "settings");
		this.tempDirectory = Objects.requireNonNull(tempDirectory, "tempDirectory");
	}

	/**
	 * 저장한 007 객체를 이을 대상(006 공고 문서, 022 사전규격 문서 등). 완료 트랜잭션 안에서 불린다.
	 */
	public interface AttachmentLink {

		/** 아직 연결되지 않은 대상에 객체를 잇는다. 1행이 바뀌었을 때만 true(아니면 완료 트랜잭션을 롤백). */
		boolean link(JdbcTemplate jdbc, UUID storedObjectId, String sha256);

		/** 대상이 이미 이 객체에 이어져 있는지(늦은 완료 판정). */
		boolean linkedTo(JdbcTemplate jdbc, UUID storedObjectId);
	}

	/** 006 공고 문서 연결(PENDING·미연결·삭제 안 됨일 때만). */
	static AttachmentLink document(UUID documentId) {
		Objects.requireNonNull(documentId, "documentId");
		return new AttachmentLink() {
			@Override
			public boolean link(JdbcTemplate jdbc, UUID storedObjectId, String sha256) {
				return jdbc.update("""
						UPDATE document
						SET stored_object_id = ?, download_status = 'DOWNLOADED', content_hash = ?, last_download_error_code = NULL
						WHERE id = ? AND stored_object_id IS NULL AND download_status = 'PENDING'
						  AND document_status <> 'DELETED'
						""", storedObjectId, sha256, documentId) == 1;
			}

			@Override
			public boolean linkedTo(JdbcTemplate jdbc, UUID storedObjectId) {
				Integer count = jdbc.queryForObject("SELECT count(*) FROM document WHERE id = ? AND stored_object_id = ?",
					Integer.class, documentId, storedObjectId);
				return count != null && count > 0;
			}
		};
	}

	public Result store(UUID documentId, NoticeAttachmentSource source) {
		return storeTo(document(documentId), source);
	}

	public Result storeTo(AttachmentLink target, NoticeAttachmentSource source) {
		Objects.requireNonNull(target, "target");
		Objects.requireNonNull(source, "source");
		TransactionBoundaries.requireNoActiveTransaction("공고 첨부 저장");
		if (source.sourceUrl() == null) {
			// 파일명만 있는 실제 첨부. 다운로드할 수 없고 예약도 만들지 않는다(성공 처리하지 않음).
			return new Result.DownloadFailed(new AttachmentFetchOutcome.Failed(AttachmentDownloadFailure.URL_MISSING, null));
		}
		AttachmentFetchOutcome fetched = downloader.fetch(source.sourceUrl(), tempDirectory);
		if (fetched instanceof AttachmentFetchOutcome.Failed failed) {
			return new Result.DownloadFailed(failed);
		}
		AttachmentFetchOutcome.Fetched file = (AttachmentFetchOutcome.Fetched) fetched;
		try {
			Reservation reservation = reserve(file, AttachmentFileNames.storageKeyExtension(source, file.responseFileName()));
			Optional<Result> uploadFailure = upload(reservation, file);
			if (uploadFailure.isPresent()) {
				return uploadFailure.get();
			}
			return complete(reservation, target);
		} finally {
			try {
				Files.deleteIfExists(file.file());
			} catch (IOException e) {
				log.warn("첨부 임시 파일 삭제 실패 file={}", file.file().getFileName(), e);
			}
		}
	}

	/** 저장 키를 정하고 UPLOAD_PENDING 행을 커밋한다. */
	Reservation reserve(AttachmentFetchOutcome.Fetched file, String extension) {
		String key = FileStorage.newKey(NoticeAttachmentStorageLocation.AREA, extension);
		UUID id = IdGenerator.newId();
		ownTransaction.executeWithoutResult(status -> objects.reserve(id, NoticeAttachmentStorageLocation.toStorageUri(key),
			file.sha256(), file.size(), file.contentType(), settings.retentionClass()));
		return new Reservation(id, key, file.sha256(), file.size());
	}

	/**
	 * 트랜잭션 밖에서 올린다. 실패하면 예약 행은 UPLOAD_PENDING으로 남아 정리 작업이 회수한다.
	 * 올린 내용의 해시·크기가 예약과 다르면 방금 올린 객체를 지우고 실패로 끝낸다(예약은 정리 작업이 회수).
	 */
	Optional<Result> upload(Reservation reservation, AttachmentFetchOutcome.Fetched file) {
		TransactionBoundaries.requireNoActiveTransaction("공고 첨부 업로드");
		StoredFile stored;
		try (InputStream in = Files.newInputStream(file.file())) {
			stored = storage.store(NoticeAttachmentStorageLocation.AREA, reservation.key(), in, file.contentType());
		} catch (IOException | RuntimeException e) {
			log.warn("첨부 업로드 실패 objectId={}", reservation.id(), e);
			return Optional.of(new Result.UploadFailed(reservation.id()));
		}
		if (stored.size() != reservation.byteSize() || !stored.sha256().equalsIgnoreCase(reservation.sha256())) {
			log.error("첨부 업로드 내용이 예약과 다름 objectId={}", reservation.id());
			deleteQuietly(reservation);
			return Optional.of(new Result.UploadFailed(reservation.id()));
		}
		return Optional.empty();
	}

	/**
	 * 007 STORED 전환과 006 연결을 한 트랜잭션으로 한다. 반영되지 않았으면 현재 상태로 원인을 나눈다.
	 */
	Result complete(Reservation reservation, UUID documentId) {
		return complete(reservation, document(documentId));
	}

	Result complete(Reservation reservation, AttachmentLink target) {
		TransactionBoundaries.requireNoActiveTransaction("공고 첨부 완료");
		Step step = completionTransaction.execute(status -> {
			if (!objects.markStored(reservation.id())) {
				return Step.NOT_PENDING;
			}
			if (!target.link(jdbcTemplate, reservation.id(), reservation.sha256())) {
				status.setRollbackOnly();
				return Step.LINK_REJECTED;
			}
			return Step.DONE;
		});
		if (step == Step.DONE) {
			return new Result.Stored(reservation.id());
		}
		if (step == Step.LINK_REJECTED) {
			// 007은 UPLOAD_PENDING 그대로 롤백됐다. 연결되지 않은 객체는 예약 기준 정리 작업이 지운다.
			return new Result.LinkRejected(reservation.id());
		}
		return classifyNotPending(reservation, target);
	}

	private Result classifyNotPending(Reservation reservation, AttachmentLink target) {
		Optional<StoredObjectStore.Row> row = objects.find(reservation.id());
		if (row.isEmpty()) {
			// 예약 행은 지우지 않는다. 행이 없으면 계약 위반이다. 어디에도 연결되지 않은 객체만 지운다(트랜잭션 밖일 때).
			log.error("첨부 예약 행이 없음 objectId={}", reservation.id());
			deleteQuietly(reservation);
			return new Result.ContractViolation(reservation.id(), null);
		}
		String status = row.get().storageStatus();
		return switch (status) {
			case "STORED" -> target.linkedTo(jdbcTemplate, reservation.id())
				? new Result.AlreadyCompleted(reservation.id())
				// 다른 경로가 같은 예약을 완료했다. 저장된 파일이므로 지우지 않는다.
				: new Result.ContractViolation(reservation.id(), status);
			case "DELETE_PENDING", "DELETE_FAILED" -> {
				// 정리 작업이 먼저 가져갔다. 행이 삭제 대기라 보상 삭제가 실패해도 정리 재처리가 다시 지운다.
				boolean removed = deleteQuietly(reservation);
				yield new Result.CleanupPreempted(reservation.id(), status, removed, true);
			}
			case "DELETED" -> {
				// 정리가 끝난 뒤 업로드가 늦게 끝나 객체가 다시 생겼다. 되돌림은 버려진 예약 정리 사유의 행에만 허용된다.
				boolean removed = deleteQuietly(reservation);
				boolean recorded = removed || reopen(reservation);
				yield new Result.CleanupPreempted(reservation.id(), status, removed, recorded);
			}
			// UPLOAD_PENDING인데 완료 갱신이 0행일 수 없다.
			default -> new Result.ContractViolation(reservation.id(), status);
		};
	}


	private boolean reopen(Reservation reservation) {
		try {
			boolean reopened = Boolean.TRUE.equals(ownTransaction.execute(
				s -> objects.reopenForCleanup(reservation.id(), settings.abandonedDeletionReason())));
			if (!reopened) {
				log.error("늦은 업로드 객체의 재정리 기록 실패(상태 변경됨 또는 정리 사유가 버려진 예약이 아님) objectId={}",
					reservation.id());
			}
			return reopened;
		} catch (RuntimeException e) {
			log.error("늦은 업로드 객체의 재정리 기록 실패 objectId={}", reservation.id(), e);
			return false;
		}
	}

	/**
	 * 보상 삭제. 활성 트랜잭션 안이면 저장소를 부르지 않고 false(호출한 쪽이 DB 기록으로 재정리를 맡긴다).
	 */
	private boolean deleteQuietly(Reservation reservation) {
		if (TransactionBoundaries.transactionActive()) {
			log.warn("트랜잭션 안이라 보상 삭제를 정리 작업에 맡김 objectId={}", reservation.id());
			return false;
		}
		try {
			storage.delete(NoticeAttachmentStorageLocation.AREA, reservation.key());
			return true;
		} catch (RuntimeException e) {
			log.warn("첨부 보상 삭제 실패 objectId={}", reservation.id(), e);
			return false;
		}
	}

	private enum Step {
		DONE, NOT_PENDING, LINK_REJECTED
	}

	record Reservation(UUID id, String key, String sha256, long byteSize) {
	}

	/**
	 * 저장 결과. {@code retryable}은 같은 첨부를 새 예약으로 다시 시도해도 되는지다.
	 */
	public sealed interface Result {

		boolean retryable();

		/** 007 STORED + 006 연결 완료 */
		record Stored(UUID storedObjectId) implements Result {

			public boolean retryable() {
				return false;
			}
		}

		/** 원천 다운로드 실패. 006 상태 대응은 {@code AttachmentDownloadStatusPolicy}(BE3 확인 대기) */
		record DownloadFailed(AttachmentFetchOutcome.Failed failure) implements Result {

			public boolean retryable() {
				return failure.reason().retryable();
			}
		}

		/** 저장소 업로드 실패 또는 내용 불일치. 예약 행은 정리 작업이 회수한다 */
		record UploadFailed(UUID storedObjectId) implements Result {

			public boolean retryable() {
				return true;
			}
		}

		/** 006이 연결할 수 없는 상태(이미 다른 객체 연결·PENDING 아님·삭제). 007은 UPLOAD_PENDING으로 남아 정리된다 */
		record LinkRejected(UUID storedObjectId) implements Result {

			public boolean retryable() {
				return false;
			}
		}

		/** 같은 예약이 이미 STORED이고 이 문서에 연결돼 있다(중복 완료). 저장된 파일은 지우지 않는다 */
		record AlreadyCompleted(UUID storedObjectId) implements Result {

			public boolean retryable() {
				return false;
			}
		}

		/**
		 * 정리 작업이 예약을 먼저 가져갔다(DELETE_PENDING·DELETE_FAILED·DELETED).
		 *
		 * @param compensated     이번 업로드 객체를 보상 삭제했는지
		 * @param recleanRecorded 보상 삭제가 안 됐을 때 다시 지울 기록이 DB에 남아 있는지
		 */
		record CleanupPreempted(UUID storedObjectId, String observedStatus, boolean compensated,
								boolean recleanRecorded) implements Result {

			public boolean retryable() {
				return true;
			}
		}

		/** 예약 행 없음·다른 경로의 완료 등 계약 위반. 자동 재시도하지 않는다 */
		record ContractViolation(UUID storedObjectId, String observedStatus) implements Result {

			public boolean retryable() {
				return false;
			}
		}
	}
}
