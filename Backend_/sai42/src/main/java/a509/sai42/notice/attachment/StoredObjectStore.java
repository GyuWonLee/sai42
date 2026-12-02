package a509.sai42.notice.attachment;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 007 {@code stored_object} 상태 전환. 모든 전환은 "현재 상태" 조건을 붙인 UPDATE라서 경합 중 늦게 온 쪽은 0행이 된다.
 *
 * <p>BE1과 합의한 공용 처리 기준(2026-11-02 회신)을 007에 적용한다.</p>
 * <ul>
 *   <li>예약: 저장 키를 정한 뒤 UPLOAD_PENDING 행을 먼저 커밋한다.</li>
 *   <li>완료: {@code id}와 UPLOAD_PENDING 조건으로만 STORED로 바꾼다.</li>
 *   <li>정리: 오래된 UPLOAD_PENDING을 {@code FOR UPDATE SKIP LOCKED}로 골라 DELETE_PENDING으로 바꿔 커밋한 뒤 저장소에서 지운다.
 *       성공하면 DELETED·{@code deleted_at}·{@code deletion_reason}, 실패하면 DELETE_FAILED.</li>
 *   <li>재처리: 오래된 DELETE_PENDING(중단)과 DELETE_FAILED를 다시 고른다.</li>
 * </ul>
 *
 * <p>시각 비교는 DB 시각({@code created_at}·{@code updated_at}·{@code now()})끼리만 한다.
 * {@code updated_at}은 {@code tg_touch_updated_at}이 바꾼다. 정리 대상은 공고 첨부 영역 경로({@code notice-attachments/})인
 * 행만이라 다른 저장 영역 경로가 들어 있는 행은 고르지 않는다.</p>
 *
 * <p><b>전제</b>: 공용 DOMAIN {@code d_file_storage_status}에 UPLOAD_PENDING이 있어야 한다(BE1 공용 마이그레이션
 * {@code V202611031000_01}, backend 반영 2026-11-03). BE2는 공용 값을 추가하지 않는다.</p>
 */
public class StoredObjectStore {

	public static final String HASH_ALGORITHM = "SHA-256";
	private static final String AREA_LIKE = NoticeAttachmentStorageLocation.URI_PREFIX + "%";

	private final JdbcTemplate jdbcTemplate;

	public StoredObjectStore(JdbcTemplate jdbcTemplate) {
		this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate");
	}

	public void reserve(UUID id, String storageUri, String sha256, long byteSize, String mimeType,
		String retentionClass) {
		jdbcTemplate.update("""
				INSERT INTO stored_object (id, storage_uri, content_hash, hash_algorithm, byte_size, mime_type,
				                           storage_status, retention_class)
				VALUES (?, ?, ?, ?, ?, ?, 'UPLOAD_PENDING', ?)
				""", id, storageUri, sha256, HASH_ALGORITHM, byteSize, mimeType, retentionClass);
	}

	/**
	 * UPLOAD_PENDING → STORED. 다른 상태면 바꾸지 않고 false. 호출한 트랜잭션이 커밋될 때까지 행을 잠근다.
	 */
	public boolean markStored(UUID id) {
		return jdbcTemplate.update("""
				UPDATE stored_object SET storage_status = 'STORED'
				WHERE id = ? AND storage_status = 'UPLOAD_PENDING'
				""", id) == 1;
	}

	public Optional<Row> find(UUID id) {
		return jdbcTemplate.query("""
				SELECT id, storage_uri, storage_status, deletion_reason, deleted_at IS NOT NULL AS deleted
				FROM stored_object WHERE id = ?
				""", (rs, n) -> new Row(rs.getObject("id", UUID.class), rs.getString("storage_uri"),
				rs.getString("storage_status"), rs.getString("deletion_reason"), rs.getBoolean("deleted")), id)
			.stream().findFirst();
	}

	/**
	 * 예약 후 {@code abandonAfter}가 지난 UPLOAD_PENDING을 DELETE_PENDING으로 바꾸고 고른 행을 돌려준다.
	 * 완료 처리 중(행 잠금)인 예약은 건너뛴다.
	 */
	public List<Claimed> claimAbandoned(Duration abandonAfter, String deletionReason, int limit) {
		return jdbcTemplate.query("""
				WITH picked AS (
				    SELECT id FROM stored_object
				    WHERE storage_status = 'UPLOAD_PENDING'
				      AND created_at <= now() - make_interval(secs => ?)
				      AND storage_uri LIKE ?
				    ORDER BY created_at, id
				    FOR UPDATE SKIP LOCKED
				    LIMIT ?)
				UPDATE stored_object o
				SET storage_status = 'DELETE_PENDING', deletion_reason = ?
				FROM picked
				WHERE o.id = picked.id
				RETURNING o.id, o.storage_uri
				""", (rs, n) -> new Claimed(rs.getObject("id", UUID.class), rs.getString("storage_uri")),
			seconds(abandonAfter), AREA_LIKE, limit, deletionReason);
	}

	/**
	 * 마지막 변경 후 {@code retryAfter}가 지난 DELETE_PENDING(삭제 도중 중단)·DELETE_FAILED를 다시 DELETE_PENDING으로
	 * 잡는다({@code updated_at} 갱신 = 이번 작업자가 가져감). 사유는 처음 정리할 때 남긴 값을 유지한다.
	 */
	public List<Claimed> claimDeletionRetries(Duration retryAfter, int limit) {
		return jdbcTemplate.query("""
				WITH picked AS (
				    SELECT id FROM stored_object
				    WHERE storage_status IN ('DELETE_PENDING', 'DELETE_FAILED')
				      AND updated_at <= now() - make_interval(secs => ?)
				      AND storage_uri LIKE ?
				    ORDER BY updated_at, id
				    FOR UPDATE SKIP LOCKED
				    LIMIT ?)
				UPDATE stored_object o
				SET storage_status = 'DELETE_PENDING'
				FROM picked
				WHERE o.id = picked.id
				RETURNING o.id, o.storage_uri
				""", (rs, n) -> new Claimed(rs.getObject("id", UUID.class), rs.getString("storage_uri")),
			seconds(retryAfter), AREA_LIKE, limit);
	}

	/** DELETE_PENDING → DELETED(삭제 시각 기록). 이미 다른 작업자가 처리했으면 false. */
	public boolean markDeleted(UUID id) {
		return jdbcTemplate.update("""
				UPDATE stored_object SET storage_status = 'DELETED', deleted_at = now()
				WHERE id = ? AND storage_status = 'DELETE_PENDING'
				""", id) == 1;
	}

	/** DELETE_PENDING → DELETE_FAILED. 재처리 대상으로 남는다. */
	public boolean markDeleteFailed(UUID id) {
		return jdbcTemplate.update("""
				UPDATE stored_object SET storage_status = 'DELETE_FAILED'
				WHERE id = ? AND storage_status = 'DELETE_PENDING'
				""", id) == 1;
	}

	/**
	 * 정리가 끝난(DELETED) 예약에 업로드가 늦게 끝나 객체가 다시 생겼고 보상 삭제도 실패했을 때, 다시 지우도록 DELETE_FAILED로 되돌린다.
	 * 객체가 남아 있으므로 {@code deleted_at}을 비운다.
	 *
	 * <p>공용 상태 전이 DELETED → DELETE_FAILED는 <b>{@code deletion_reason}이 버려진 예약 정리 사유인 행에만</b> 허용한다
	 * (BE1 합의, 2026-11-03). 다른 사유로 DELETED가 된 행은 되돌리지 않고 false를 돌려준다.</p>
	 *
	 * @param deletionReason 되돌림을 허용하는 정리 사유({@link NoticeAttachmentStorageSettings#abandonedDeletionReason()})
	 */
	public boolean reopenForCleanup(UUID id, String deletionReason) {
		return jdbcTemplate.update("""
				UPDATE stored_object SET storage_status = 'DELETE_FAILED', deleted_at = NULL
				WHERE id = ? AND storage_status = 'DELETED' AND deletion_reason = ?
				""", id, deletionReason) == 1;
	}

	private static double seconds(Duration duration) {
		return duration.toNanos() / 1_000_000_000.0;
	}

	public record Row(UUID id, String storageUri, String storageStatus, String deletionReason, boolean deleted) {
	}

	public record Claimed(UUID id, String storageUri) {
	}
}
