package a509.sai42.notice.attachment;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.integration.procurement.attachment.AttachmentDownloadFailure;
import a509.sai42.integration.procurement.attachment.AttachmentDownloadOutcome;
import a509.sai42.integration.procurement.attachment.AttachmentDownloadStatusPolicy;
import a509.sai42.integration.procurement.attachment.AttachmentDownloadStatusPolicy.Decision;
import a509.sai42.integration.procurement.attachment.NoticeAttachmentRole;
import a509.sai42.integration.procurement.attachment.NoticeAttachmentSource;
import a509.sai42.notice.attachment.NoticeAttachmentStorer.Result;

/**
 * 006 PENDING 문서를 골라 {@link NoticeAttachmentStorer}로 원천 다운로드 → 007 저장 → 006 연결을 하는 처리 단위.
 * 수집 페이지 트랜잭션과 분리된 별도 작업이다(수집은 006 PENDING 등록까지만, {@code NoticeDocumentRegistrar}).
 *
 * <ul>
 *   <li><b>실행 연결</b>: {@link NoticeAttachmentRunConfig}가 {@code sai42.notice.attachment.enabled=true}일 때만 빈으로 만들고
 *       {@link NoticeAttachmentScheduler}가 주기 실행한다(기본 꺼짐). 재시도 설정·{@code retention_class}·실행 주기는 기본값이 없다.</li>
 *   <li>대상: download PENDING·저장 객체 없음·ACTIVE·원천 URL 있음, 소속 003이 DRAFT, 마지막 시도로부터 {@code retryInterval}이
 *       지난 행(시도 기록이 없으면 바로). 시도 횟수가 한도에 닿은 PENDING도 고른다(영구 대기 금지 — 다음 다운로드 실패에서
 *       FAILED로 끝난다).</li>
 *   <li><b>점유</b>: 짧은 트랜잭션에서 {@code FOR UPDATE OF document SKIP LOCKED}로 골라 시도 횟수 +1·시도 시각을 먼저 기록한다.
 *       시도 시각이 {@code retryInterval} 동안 다른 실행의 선택을 막는다. 외부 호출 중 실행기가 멈춰도 횟수는 이미 남아 있어
 *       간격 뒤 다시 고르며, 다운로드 실패가 한도에 닿으면 FAILED로 끝난다.</li>
 *   <li>외부 호출(다운로드·저장)은 트랜잭션 밖에서 한다(저장기와 같은 경계).</li>
 *   <li>결과 반영: 별도 트랜잭션에서 003 {@code FOR SHARE} → 006 순으로 잠그고 003이 여전히 DRAFT이며 006이 PENDING일 때만
 *       바꾼다. 다운로드 실패는 {@link AttachmentDownloadStatusPolicy}로 URL_INVALID·FAILED·PENDING(재시도)을 정하고 최근 오류 코드를
 *       남긴다. 성공하면 저장기가 DOWNLOADED로 바꾸며 최근 오류 코드를 비운다.</li>
 *   <li><b>횟수 = 다운로드 처리 시도 횟수</b>(BE3 11-04): 성공·원천 실패·호출 전 차단(허용 안 된 호스트 등, 차단 검사는
 *       우회하지 않음)을 센다. 호출 전에 발견한 URL 형식 오류(INVALID_URL, HTTP 상태 없음)는 세지 않고(점유 때 올린 횟수·시각을
 *       되돌림) URL_INVALID로 바꾼다. 원인은 최근 오류 코드로 구분한다.</li>
 *   <li><b>저장소 쪽 실패</b>(원천 다운로드 뒤 업로드 실패·연결 거절 등)는 원천 재시도 예산을 쓰지 않는다: 횟수·시각을 되돌리고
 *       006은 PENDING 그대로, 최근 오류만 {@code STORAGE_*}로 남긴다. 그 실행은 남은 점유 행을 처리하지 않고 되돌린 뒤 멈춘다
 *       ({@link RunResult#storageUnavailable()}) — 저장 장애 중 반복은 실행 주기로 제한된다. 실패한 007 예약은 기존 정리 작업이
 *       회수하고, 행은 한도와 관계없이 다음 실행에서 다시 고른다(영구 방치 없음).</li>
 * </ul>
 */
public class NoticeAttachmentPendingDownloads {

	private final JdbcTemplate jdbc;
	private final NoticeAttachmentStorer storer;
	private final NoticeAttachmentRetrySettings settings;
	private final TransactionTemplate tx;
	private final Clock clock;

	public NoticeAttachmentPendingDownloads(JdbcTemplate jdbc, NoticeAttachmentStorer storer,
		NoticeAttachmentRetrySettings settings, TransactionTemplate tx, Clock clock) {
		this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
		this.storer = Objects.requireNonNull(storer, "storer");
		this.settings = Objects.requireNonNull(settings, "settings");
		this.tx = Objects.requireNonNull(tx, "tx");
		this.clock = Objects.requireNonNull(clock, "clock");
	}

	/** 지금 고를 수 있는 PENDING(읽기만, 점유하지 않음). */
	public List<PendingDocument> findPending(int limit) {
		requirePositive(limit);
		return jdbc.query("SELECT d.id, d.source_document_key, d.document_role, d.original_name, d.source_url, "
				+ "d.download_attempt_count, d.last_download_attempted_at " + CANDIDATES + " ORDER BY d.created_at, d.id LIMIT ?",
			NoticeAttachmentPendingDownloads::pending, readyBefore(clock.instant()), limit);
	}

	/**
	 * 고를 수 있는 PENDING을 최대 {@code limit}건 점유해 차례로 저장하고 결과를 반영한다. 저장소 쪽 실패가 한 번이라도 나면
	 * 남은 점유 행은 처리하지 않고 점유를 되돌린 뒤 멈춘다({@link RunResult#storageUnavailable()}).
	 */
	public RunResult run(int limit) {
		requirePositive(limit);
		TransactionBoundaries.requireNoActiveTransaction("공고 첨부 PENDING 처리");
		List<PendingDocument> claimed = claim(limit);
		List<Processed> processed = new ArrayList<>();
		for (int i = 0; i < claimed.size(); i++) {
			PendingDocument document = claimed.get(i);
			Result result = storer.store(document.documentId(), document.toSource());
			Reflected reflected = reflect(document, result);
			processed.add(new Processed(document.documentId(), result, reflected));
			if (reflected == Reflected.STORAGE_FAILED) {
				List<UUID> released = new ArrayList<>();
				for (PendingDocument rest : claimed.subList(i + 1, claimed.size())) {
					release(rest);
					released.add(rest.documentId());
				}
				return new RunResult(List.copyOf(processed), true, List.copyOf(released));
			}
		}
		return new RunResult(List.copyOf(processed), false, List.of());
	}

	private static final String CANDIDATES = """
		FROM document d JOIN opportunity_revision r ON r.id = d.opportunity_revision_id
		WHERE d.download_status = 'PENDING' AND d.stored_object_id IS NULL AND d.document_status = 'ACTIVE'
		  AND d.source_url IS NOT NULL AND btrim(d.source_url) <> '' AND r.revision_status = 'DRAFT'
		  AND (d.last_download_attempted_at IS NULL OR d.last_download_attempted_at <= ?)
		""";

	private List<PendingDocument> claim(int limit) {
		Instant now = clock.instant();
		List<PendingDocument> claimed = tx.execute(status -> jdbc.query("""
			WITH picked AS (
			    SELECT d.id, d.download_attempt_count AS previous_count,
			           d.last_download_attempted_at AS previous_attempted_at
			    """ + CANDIDATES + """
			    ORDER BY d.created_at, d.id
			    LIMIT ?
			    FOR UPDATE OF d SKIP LOCKED
			)
			UPDATE document d
			SET download_attempt_count = d.download_attempt_count + 1, last_download_attempted_at = ?
			FROM picked p
			WHERE d.id = p.id
			RETURNING d.id, d.source_document_key, d.document_role, d.original_name, d.source_url,
			          p.previous_count AS download_attempt_count, p.previous_attempted_at AS last_download_attempted_at
			""", NoticeAttachmentPendingDownloads::pending, readyBefore(now), limit, Timestamp.from(now)));
		List<PendingDocument> ordered = new ArrayList<>(claimed == null ? List.of() : claimed);
		ordered.sort(java.util.Comparator.comparing(PendingDocument::documentId));
		return List.copyOf(ordered);
	}

	private Reflected reflect(PendingDocument document, Result result) {
		return tx.execute(status -> {
			List<String> revision = jdbc.queryForList("""
				SELECT r.revision_status FROM opportunity_revision r JOIN document d ON d.opportunity_revision_id = r.id
				WHERE d.id = ? FOR SHARE OF r
				""", String.class, document.documentId());
			List<String> current = jdbc.queryForList("SELECT download_status FROM document WHERE id = ? FOR UPDATE",
				String.class, document.documentId());
			if (revision.isEmpty() || !"DRAFT".equals(revision.getFirst()) || current.isEmpty()
				|| !"PENDING".equals(current.getFirst())) {
				// 저장 성공(DOWNLOADED)·이미 끝남·확정된 버전은 그대로 둔다
				return Reflected.UNCHANGED;
			}
			if (result instanceof Result.DownloadFailed failed) {
				AttachmentDownloadFailure reason = failed.failure().reason();
				if (reason == AttachmentDownloadFailure.INVALID_URL && failed.failure().httpStatus() == null) {
					// 원천 호출 전 URL 형식 오류: 점유 때 올린 횟수·시각을 되돌린다
					jdbc.update("""
						UPDATE document SET download_status = 'URL_INVALID', download_attempt_count = ?,
						       last_download_attempted_at = ?, last_download_error_code = ?
						WHERE id = ?
						""", document.previousAttemptCount(), document.previousAttemptedAt() == null ? null
						: Timestamp.from(document.previousAttemptedAt()), reason.name(), document.documentId());
					return Reflected.URL_INVALID;
				}
				boolean limitReached = document.previousAttemptCount() + 1 >= settings.maxAttempts();
				Decision decision = AttachmentDownloadStatusPolicy.decide(
					new AttachmentDownloadOutcome.Failed(reason, failed.failure().httpStatus()), limitReached);
				String next = switch (decision) {
					case URL_INVALID -> "URL_INVALID";
					case FAILED -> "FAILED";
					case RETRY -> "PENDING";
				};
				jdbc.update("UPDATE document SET download_status = ?, last_download_error_code = ? WHERE id = ?", next,
					reason.name(), document.documentId());
				return switch (decision) {
					case URL_INVALID -> Reflected.URL_INVALID;
					case FAILED -> Reflected.FAILED;
					case RETRY -> Reflected.RETRY;
				};
			}
			if (result instanceof Result.Stored || result instanceof Result.AlreadyCompleted) {
				return Reflected.UNCHANGED;
			}
			// 저장소 쪽 실패: 다운로드 처리 시도로 세지 않는다(점유 때 올린 횟수·시각을 되돌림). 006은 PENDING 그대로,
			// 최근 오류만 남긴다. 실패한 007 예약은 기존 정리 작업이 회수하고, 행은 다음 실행에서 다시 고른다
			jdbc.update("""
				UPDATE document SET download_attempt_count = ?, last_download_attempted_at = ?, last_download_error_code = ?
				WHERE id = ?
				""", document.previousAttemptCount(), timestamp(document.previousAttemptedAt()), storageErrorCode(result),
				document.documentId());
			return Reflected.STORAGE_FAILED;
		});
	}

	/** 처리하지 않은 점유 행의 횟수·시각을 점유 전으로 되돌린다(다른 쓰기가 없었을 때만). */
	private void release(PendingDocument document) {
		tx.executeWithoutResult(status -> jdbc.update("""
			UPDATE document SET download_attempt_count = ?, last_download_attempted_at = ?
			WHERE id = ? AND download_status = 'PENDING' AND download_attempt_count = ?
			""", document.previousAttemptCount(), timestamp(document.previousAttemptedAt()), document.documentId(),
			document.previousAttemptCount() + 1));
	}

	private static Timestamp timestamp(Instant instant) {
		return instant == null ? null : Timestamp.from(instant);
	}

	private static String storageErrorCode(Result result) {
		return "STORAGE_" + result.getClass().getSimpleName().replaceAll("([a-z])([A-Z])", "$1_$2").toUpperCase();
	}

	private Timestamp readyBefore(Instant now) {
		return Timestamp.from(now.minus(settings.retryInterval()));
	}

	private static void requirePositive(int limit) {
		if (limit <= 0) {
			throw new IllegalArgumentException("limit은 1 이상이어야 합니다.");
		}
	}

	private static PendingDocument pending(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
		Timestamp attempted = rs.getTimestamp("last_download_attempted_at");
		return new PendingDocument(rs.getObject("id", UUID.class), rs.getString("source_document_key"),
			NoticeAttachmentRole.valueOf(rs.getString("document_role")), rs.getString("original_name"),
			rs.getString("source_url"), rs.getInt("download_attempt_count"), attempted == null ? null : attempted.toInstant());
	}

	/**
	 * 006 PENDING 한 건(원문 그대로).
	 *
	 * @param previousAttemptCount 이번 점유 전 시도 횟수(findPending에서는 현재 값)
	 * @param previousAttemptedAt  이번 점유 전 마지막 시도 시각
	 */
	public record PendingDocument(UUID documentId, String sourceDocumentKey, NoticeAttachmentRole role,
								  String originalName, String sourceUrl, int previousAttemptCount,
								  Instant previousAttemptedAt) {

		NoticeAttachmentSource toSource() {
			int slot = sourceDocumentKey.startsWith("ntceSpecDocUrl")
				? Integer.parseInt(sourceDocumentKey.substring("ntceSpecDocUrl".length()))
				: 0;
			// 표준 공고서의 006 이름은 BE2 대체 이름이라 원천 파일명으로 넘기지 않는다(저장 확장자는 응답 파일명에서 읽는다)
			String sourceFileName = role == NoticeAttachmentRole.STANDARD_NOTICE ? null : originalName;
			return new NoticeAttachmentSource(role, slot, sourceDocumentKey, sourceUrl.strip(), sourceFileName);
		}
	}

	/** 결과 반영으로 006이 어떻게 됐는지 */
	public enum Reflected {
		/** 다시 시도(PENDING 유지) */
		RETRY,
		/** 재시도 소진으로 FAILED */
		FAILED,
		/** 확정된 재시도 불가 오류로 URL_INVALID */
		URL_INVALID,
		/** 저장소 쪽 실패. 시도로 세지 않고 PENDING 유지, 이 실행은 여기서 멈춘다 */
		STORAGE_FAILED,
		/** 006을 바꾸지 않음(저장 성공·이미 끝남·확정된 버전) */
		UNCHANGED
	}

	public record Processed(UUID documentId, NoticeAttachmentStorer.Result result, Reflected reflected) {
	}

	/**
	 * @param storageUnavailable 저장소 쪽 실패로 실행을 멈췄음(호출자는 다음 실행까지 기다린다)
	 * @param released           처리하지 않고 점유를 되돌린 행
	 */
	public record RunResult(List<Processed> processed, boolean storageUnavailable, List<UUID> released) {
	}
}
