package a509.sai42.notice.parse;

import java.io.IOException;
import java.io.InputStream;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import a509.sai42.integration.ai.parse.DocumentProcessContract.FileFormat;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StorageArea;
import a509.sai42.notice.attachment.NoticeAttachmentStorageLocation;
import a509.sai42.notice.parse.NoticeDocumentParseConfiguration.Properties;
import a509.sai42.notice.structuring.NoticeStructuringTargetQuery;

/**
 * 지정한 최신 DRAFT의 최초 접수와 같은 키의 응답 미확인 재접수만 한다. 종료 실패의 새 시도는 만들지 않는다.
 * 확정 공고 모드({@code finalized-backfill})를 켜면 공고의 현재 확정 버전 문서도 접수한다: 현재 파싱이 없고 006이 NOT_STARTED·FAILED,
 * 문서당 최대 {@code max-attempts}번(서명 URL 만료 실패는 따로 {@value #SIGNED_URL_EXPIRED_RETRIES}번), 종료 실패 뒤 {@code retry-backoff}가
 * 지나야 새 시도(형식 미지원·부분 결과는 다시 보내지 않음). 서비스 범위 안이고 대표 마감이 12시간 넘게 남은 공고 문서를 먼저 고른다
 * (그 안에서는 마감 가까운 순), 나머지는 최근 확정 순.
 * <p>형식 신고(11-15): 확장자·MIME으로 형식을 모르면 저장 파일 앞부분으로 정한다({@link NoticeFileFormatSniffer}).
 * 확정 공고 모드에서 AI가 DECLARED_FORMAT_MISMATCH로 거절하면서 지원 형식으로 판정한 문서는 형식 미지원 제외에서 빼고,
 * 그 판정 형식으로 다시 신고한다(같은 max-attempts 안에서).
 */
public class NoticeDocumentParseScheduler {

	private static final Logger log = LoggerFactory.getLogger(NoticeDocumentParseScheduler.class);
	/**
	 * 확정 공고 모드에서 서명 URL 만료(SIGNED_URL_EXPIRED)로 끝난 시도의 별도 상한. 원격 파서 대기가 길어 URL이 먼저 만료된 실패는
	 * 문서 문제가 아니므로 max-attempts에 세지 않고 이만큼 더 보낸다(AI 11-14: 18시 수집 뒤 첨부 273개가 이 사유로 끝남).
	 */
	static final int SIGNED_URL_EXPIRED_RETRIES = 3;
	/** AI가 판정해 다시 신고할 수 있는 지원 형식(015 input_format 값). 형식 불일치 재접수 후보와 판정 형식 조회가 같이 쓴다. */
	static final String SUPPORTED_FORMATS_SQL = "('PDF', 'HWP', 'HWPX', 'DOCX', 'PNG', 'JPG', 'JPEG')";
	private final NoticeDocumentParseRunner runner;
	private final JdbcTemplate jdbc;
	private final Clock clock;
	private final Properties properties;
	/** 형식을 모르는 첨부의 앞부분을 읽는 저장소. 없으면(시험) 앞부분 판정을 하지 않는다. */
	private final FileStorage storage;

	public NoticeDocumentParseScheduler(NoticeDocumentParseRunner runner, JdbcTemplate jdbc, Clock clock,
		Properties properties) {
		this(runner, jdbc, clock, properties, null);
	}

	public NoticeDocumentParseScheduler(NoticeDocumentParseRunner runner, JdbcTemplate jdbc, Clock clock,
		Properties properties, FileStorage storage) {
		this.storage = storage;
		this.runner = runner;
		this.jdbc = jdbc;
		this.clock = clock;
		this.properties = properties;
	}

	@Scheduled(fixedDelayString = "${sai42.notice.parse.interval:30s}",
		initialDelayString = "${sai42.notice.parse.interval:30s}")
	public void run() {
		Summary summary = runOnce();
		if (summary.submitted() + summary.polled() + summary.closed() + summary.failed() > 0) {
			log.info("공고 파싱 실행: 접수 {}, 폴링 {}, 미확인 종료 {}, 실패 {}", summary.submitted(), summary.polled(),
				summary.closed(), summary.failed());
		}
	}

	public synchronized Summary runOnce() {
		if (TransactionSynchronizationManager.isActualTransactionActive()) {
			throw new IllegalStateException("공고 파싱 스케줄은 트랜잭션 밖에서 실행해야 합니다.");
		}
		// 확정 공고 모드는 여러 버전을 다루므로 폴링·미확인 정리를 버전으로 좁히지 않는다
		UUID scope = properties.finalizedBackfill() ? null : properties.revisionId();
		int polled = runner.pollDue(properties.pollBatchSize(), scope).size();
		int submitted = 0;
		int failed = 0;
		List<Candidate> due = new java.util.ArrayList<>(properties.revisionId() == null ? List.of() : candidates());
		if (properties.finalizedBackfill()) {
			due.addAll(finalizedCandidates());
		}
		for (Candidate candidate : due) {
			try {
				if (runner.submit(candidate.documentId(), candidate.contentVersion(),
					declaredFormat(candidate), candidate.finalized())
					instanceof NoticeDocumentParseRunner.SubmitOutcome.Submitted) {
					submitted++;
				}
			} catch (RuntimeException exception) {
				// 예외 본문에는 URL·원문·인증정보가 들어갈 수 있으므로 수치와 타입만 기록한다.
				failed++;
				log.warn("공고 파싱 접수 실패 유형: {}", exception.getClass().getSimpleName());
			}
		}
		int closed = runner.closeUnconfirmedSubmissions(properties.unconfirmedTimeout(), properties.batchSize(),
			scope).size();
		return new Summary(submitted, polled, closed, failed);
	}

	List<Candidate> candidates() {
		return jdbc.query("""
			SELECT d.id, d.original_name, o.mime_type, r.revision_no
			FROM document d JOIN opportunity_revision r ON r.id = d.opportunity_revision_id
			JOIN stored_object o ON o.id = d.stored_object_id
			WHERE r.id = ? AND r.revision_status = 'DRAFT'
			  AND NOT EXISTS (SELECT 1 FROM opportunity_revision n
			                  WHERE n.opportunity_id = r.opportunity_id AND n.revision_no > r.revision_no)
			  AND d.document_status = 'ACTIVE' AND d.download_status = 'DOWNLOADED'
			  AND d.extraction_status = 'NOT_STARTED' AND o.storage_status = 'STORED'
			  AND o.storage_uri IS NOT NULL AND d.content_hash = o.content_hash
			  AND NOT EXISTS (SELECT 1 FROM notice_document_current_parse p WHERE p.document_id = d.id)
			  AND (NOT EXISTS (SELECT 1 FROM processing_run p WHERE p.document_id = d.id AND p.event_type = 'PROCESSING')
			       OR EXISTS (SELECT 1 FROM processing_run p WHERE p.document_id = d.id AND p.event_type = 'PROCESSING'
			                  AND p.run_status = 'QUEUED' AND p.ai_job_id IS NULL AND p.created_at <= ?
			                  AND NOT EXISTS (SELECT 1 FROM processing_run n WHERE n.document_id = d.id
			                                  AND n.event_type = 'PROCESSING' AND n.attempt_no > p.attempt_no))
			       OR (? AND lower(split_part(o.mime_type,';',1)) = 'application/pdf'
			           AND lower(split_part(d.original_name,'.',-1)) NOT IN ('pdf','hwp','hwpx','docx','png','jpg','jpeg')
			           AND EXISTS (SELECT 1 FROM notice_document_parse_result p
			                       JOIN processing_run pr ON pr.id=p.processing_run_id
			                       WHERE p.document_id=d.id AND p.document_status='UNSUPPORTED_FORMAT'
			                         AND p.coverage_state='NOT_PROCESSED' AND p.input_format='PDF'
			                         AND p.coverage_reason_codes=ARRAY['DECLARED_FORMAT_MISMATCH']::text[]
			                         AND pr.run_status='SUCCEEDED' AND pr.policy_version <> ?
			                         AND NOT EXISTS (SELECT 1 FROM processing_run n WHERE n.document_id=d.id
			                                         AND n.event_type='PROCESSING' AND n.attempt_no>pr.attempt_no))))
			ORDER BY d.created_at, d.id LIMIT ?
			""", (rs, i) -> new Candidate(rs.getObject("id", UUID.class), rs.getString("original_name"),
				rs.getLong("revision_no"), rs.getString("mime_type"), false), properties.revisionId(),
			Timestamp.from(clock.instant().minus(properties.submitTimeout())), properties.retryFormatMismatch(),
			properties.policyVersion(), properties.batchSize());
	}

	/**
	 * 확정 공고 모드 대상: 구조화 대상과 같은 범위(공고(ANNOUNCEMENT)의 현재 확정 버전 = 가장 높은 FINALIZED revision_no, 취소 제외)의
	 * 저장 문서 중 현재 파싱 결과가 없고 006이 NOT_STARTED·FAILED인 것. 접수 미확인(015 QUEUED, AI 작업 id 없음)은 submit-timeout 뒤
	 * 같은 키로 재접수, 그 밖엔 끝나지 않은 시도가 없고 시도가 max-attempts번 미만이며 마지막 종료 뒤 retry-backoff가 지났을 때만.
	 */
	List<Candidate> finalizedCandidates() {
		java.time.Instant now = clock.instant();
		return jdbc.query("""
			SELECT d.id, d.original_name, o.mime_type, r.revision_no, o.storage_uri,
			       -- AI가 신고 형식 불일치로 거절하면서 판정한 지원 형식(같은 파일의 가장 최근 시도). 있으면 그 형식으로 다시 신고한다
			       (SELECT p.input_format FROM notice_document_parse_result p
			        JOIN processing_run pr ON pr.id = p.processing_run_id
			        WHERE p.document_id = d.id AND p.input_file_sha256 = d.content_hash
			          AND p.coverage_reason_codes = ARRAY['DECLARED_FORMAT_MISMATCH']::text[]
			          AND p.input_format IN """ + SUPPORTED_FORMATS_SQL + """
			        ORDER BY pr.attempt_no DESC LIMIT 1) AS detected_format
			FROM opportunity_revision r
			JOIN opportunity op ON op.id = r.opportunity_id
			JOIN document d ON d.opportunity_revision_id = r.id
			JOIN stored_object o ON o.id = d.stored_object_id
			-- 우선순위(AI 11-14): 구조화 전체 모드 후보와 같은 기준(서비스 범위 안 + 대표 마감이 여유 시간 뒤)인 공고부터
			LEFT JOIN LATERAL (
			    SELECT CASE WHEN count(dl.id) > 0 AND bool_and(dl.interpretation_status = 'SUCCEEDED' AND dl.ends_at IS NOT NULL)
			                THEN min(dl.ends_at) END AS closes_at
			    FROM opportunity_deadlines dl
			    WHERE dl.opportunity_revision_id = r.id AND dl.is_required IS TRUE
			      AND dl.requirement_policy_version = 'notice-deadline/v1') deadline ON true
			LEFT JOIN LATERAL (
			    SELECT (EXISTS (SELECT 1 FROM opportunity_classifications sc
			                    WHERE sc.opportunity_revision_id = r.id AND sc.scope_status = 'IN_SERVICE_SCOPE')
			            AND deadline.closes_at > ?) AS first) priority ON true
			WHERE r.revision_status = 'FINALIZED' AND op.unit_type = 'ANNOUNCEMENT' AND op.record_status <> 'CANCELLED'
			  AND r.revision_no = (SELECT max(x.revision_no) FROM opportunity_revision x
			                       WHERE x.opportunity_id = r.opportunity_id AND x.revision_status = 'FINALIZED')
			  AND d.document_status = 'ACTIVE' AND d.download_status = 'DOWNLOADED'
			  AND d.extraction_status IN ('NOT_STARTED', 'FAILED')
			  AND o.storage_status = 'STORED' AND o.storage_uri IS NOT NULL AND d.content_hash = o.content_hash
			  AND NOT EXISTS (SELECT 1 FROM notice_document_current_parse c WHERE c.document_id = d.id)
			  AND NOT EXISTS (
			    SELECT 1 FROM notice_document_parse_result p
			    JOIN processing_run pr ON pr.id = p.processing_run_id
			    WHERE p.document_id = d.id AND p.document_status = 'UNSUPPORTED_FORMAT'
			      AND p.coverage_state = 'NOT_PROCESSED' AND p.input_file_sha256 = d.content_hash
			      AND pr.content_version = r.revision_no AND pr.run_status = 'SUCCEEDED'
			      -- 신고 형식 불일치이고 AI가 지원 형식으로 판정했으면 그 형식으로 다시 보낼 수 있어 제외하지 않는다
			      AND NOT (p.coverage_reason_codes = ARRAY['DECLARED_FORMAT_MISMATCH']::text[] AND p.input_format IN """ + SUPPORTED_FORMATS_SQL + """
			      )
			      AND NOT EXISTS (SELECT 1 FROM processing_run newer
			                      WHERE newer.document_id = d.id AND newer.event_type = 'PROCESSING'
			                        AND newer.attempt_no > pr.attempt_no))
			  AND (
			    EXISTS (SELECT 1 FROM processing_run a
			            WHERE a.document_id = d.id AND a.event_type = 'PROCESSING' AND a.run_status = 'QUEUED'
			              AND a.ai_job_id IS NULL AND a.created_at <= ?)
			    OR (NOT EXISTS (SELECT 1 FROM processing_run a
			                    WHERE a.document_id = d.id AND a.event_type = 'PROCESSING'
			                      AND a.run_status IN ('QUEUED', 'PROCESSING'))
			        -- 서명 URL 만료(SIGNED_URL_EXPIRED)는 우리 쪽 대기로 생긴 실패라 시도 수에 세지 않고 따로 상한을 둔다
			        AND (SELECT count(*) FROM processing_run a
			             WHERE a.document_id = d.id AND a.event_type = 'PROCESSING'
			               AND a.error_code IS DISTINCT FROM 'SIGNED_URL_EXPIRED') < ?
			        AND (SELECT count(*) FROM processing_run a
			             WHERE a.document_id = d.id AND a.event_type = 'PROCESSING'
			               AND a.error_code = 'SIGNED_URL_EXPIRED') < ?
			        AND coalesce((SELECT max(a.completed_at) FROM processing_run a
			                      WHERE a.document_id = d.id AND a.event_type = 'PROCESSING'), '-infinity') <= ?)
			  )
			ORDER BY priority.first DESC NULLS LAST, CASE WHEN priority.first THEN deadline.closes_at END NULLS LAST,
			         r.finalized_at DESC NULLS LAST, d.id
			LIMIT ?
			""", (rs, i) -> new Candidate(rs.getObject("id", UUID.class), rs.getString("original_name"),
				rs.getLong("revision_no"), rs.getString("mime_type"), true, rs.getString("detected_format"),
				rs.getString("storage_uri")),
			Timestamp.from(now.plus(java.time.Duration.ofHours(NoticeStructuringTargetQuery.DEADLINE_MARGIN_HOURS))),
			Timestamp.from(now.minus(properties.submitTimeout())), properties.maxAttempts(), SIGNED_URL_EXPIRED_RETRIES,
			Timestamp.from(now.minus(properties.retryBackoff())), properties.batchSize());
	}

	/** AI 판정 형식 → 확장자·MIME → 저장 파일 앞부분 순으로 신고 형식을 정한다. */
	FileFormat declaredFormat(Candidate candidate) {
		if (candidate.detectedFormat() != null) {
			return FileFormat.valueOf(candidate.detectedFormat());
		}
		FileFormat format = declaredFormat(candidate.name(), candidate.mimeType());
		if (format != FileFormat.OTHER || storage == null || candidate.storageUri() == null) {
			return format;
		}
		var key = NoticeAttachmentStorageLocation.keyOf(candidate.storageUri());
		if (key.isEmpty()) {
			return format;
		}
		try (InputStream in = storage.open(StorageArea.NOTICE_ATTACHMENTS, key.get())) {
			return NoticeFileFormatSniffer.sniff(in.readNBytes(NoticeFileFormatSniffer.HEAD_BYTES));
		} catch (IOException | RuntimeException exception) {
			// 못 읽으면 지금처럼 OTHER로 신고한다(AI가 판정해 거절하면 다음 시도에서 그 형식으로 다시 보낸다)
			log.warn("공고 첨부 앞부분 판정 실패 유형: {}", exception.getClass().getSimpleName());
			return format;
		}
	}

	/** 원본 파일명에서 얻은 신고 형식. 실제 형식 판정은 AI가 수행한다. */
	static FileFormat declaredFormat(String name) {
		return declaredFormat(name, null);
	}

	static FileFormat declaredFormat(String name, String mimeType) {
		int dot = name == null ? -1 : name.lastIndexOf('.');
		if (dot >= 0) {
			try {
				FileFormat format = FileFormat.valueOf(name.substring(dot + 1).toUpperCase(Locale.ROOT));
				if (format != FileFormat.OTHER) {
					return format;
				}
			} catch (IllegalArgumentException ignored) {
				// 원본 확장자가 없거나 불명이면 저장 시 보존한 MIME을 신고 형식으로 쓴다.
			}
		}
		String mime = mimeType == null ? "" : mimeType.split(";",2)[0].trim().toLowerCase(Locale.ROOT);
		return switch (mime) {
			case "application/pdf" -> FileFormat.PDF;
			case "application/hwp", "application/x-hwp", "application/vnd.hancom.hwp" -> FileFormat.HWP;
			case "application/hwp+zip", "application/vnd.hancom.hwpx" -> FileFormat.HWPX;
			case "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> FileFormat.DOCX;
			case "image/png" -> FileFormat.PNG;
			case "image/jpeg" -> FileFormat.JPEG;
			default -> FileFormat.OTHER;
		};
	}

	/**
	 * @param detectedFormat AI가 신고 형식 불일치로 거절하며 판정한 지원 형식(확정 공고 모드만, 없으면 null)
	 * @param storageUri     형식을 모를 때 앞부분을 읽을 저장 위치(없으면 앞부분 판정 안 함)
	 */
	record Candidate(UUID documentId, String name, long contentVersion, String mimeType, boolean finalized,
		String detectedFormat, String storageUri) {
		Candidate(UUID documentId, String name, long contentVersion, String mimeType, boolean finalized) {
			this(documentId, name, contentVersion, mimeType, finalized, null, null);
		}
	}

	public record Summary(int submitted, int polled, int closed, int failed) {
	}
}
