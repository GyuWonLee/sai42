package a509.sai42.notice.attachment;

import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 공고 첨부 원본 보기 상태({@code notice_document_preview}). 상태 변경은 모두 "현재 선점 토큰" 조건을 붙인 UPDATE라서
 * 선점을 잃은 작업자의 늦은 결과는 0행이 된다. 시각은 DB 시각({@code now()})끼리만 비교한다.
 */
@Repository
public class NoticeDocumentPreviewRepository {

	private final NamedParameterJdbcTemplate jdbc;

	public NoticeDocumentPreviewRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * @param status         ORIGINAL·PENDING·PROCESSING·READY·FAILED·NOT_SUPPORTED
	 * @param format         판별한 형식(없으면 null)
	 * @param previewUri     변환본 007 storage_uri(READY이고 STORED일 때만)
	 */
	public record Preview(UUID documentId, String status, NoticeAttachmentFormat format, String previewUri) {
	}

	/** 선점한 변환 대상. */
	public record Claimed(UUID documentId, UUID leaseToken, NoticeAttachmentFormat format, String sourceUri,
						  int attempts) {
	}

	public Optional<Preview> find(UUID documentId) {
		return findAll(List.of(documentId)).values().stream().findFirst();
	}

	public Map<UUID, Preview> findAll(Collection<UUID> documentIds) {
		Map<UUID, Preview> previews = new HashMap<>();
		if (documentIds.isEmpty()) {
			return previews;
		}
		jdbc.query("""
			SELECT p.document_id, p.preview_status, p.source_format,
			       CASE WHEN o.storage_status = 'STORED' THEN o.storage_uri END AS preview_uri
			FROM notice_document_preview p LEFT JOIN stored_object o ON o.id = p.stored_object_id
			WHERE p.document_id IN (:ids)
			""", new MapSqlParameterSource("ids", documentIds), rs -> {
			String format = rs.getString("source_format");
			UUID id = rs.getObject("document_id", UUID.class);
			previews.put(id, new Preview(id, rs.getString("preview_status"),
				format == null ? null : NoticeAttachmentFormat.valueOf(format), rs.getString("preview_uri")));
		});
		return previews;
	}

	/**
	 * 처음 보기를 누른 첨부의 행을 만든다(판별 결과로 ORIGINAL·PENDING·NOT_SUPPORTED). 이미 있으면 그대로 둔다.
	 */
	public void insertIfAbsent(UUID documentId, NoticeAttachmentFormat format) {
		String status = format == null ? "NOT_SUPPORTED" : format.viewable() ? "ORIGINAL" : "PENDING";
		jdbc.update("""
			INSERT INTO notice_document_preview (document_id, source_format, preview_status)
			VALUES (:id, :format, :status)
			ON CONFLICT (document_id) DO NOTHING
			""", new MapSqlParameterSource("id", documentId).addValue("format", format == null ? null : format.name())
			.addValue("status", status));
	}

	/**
	 * 사전 접수 결과.
	 *
	 * @param inserted  변환본 행이 없어 새로 PENDING으로 넣은 문서 수
	 * @param requeued  원본 해시({@code source_sha256}) 없이 READY였던 변환본을 다시 변환 대기로 돌린 문서 수
	 * @param detached  다시 변환 대기로 돌리며 연결을 뗀 기존 변환본 007 id(지우지 않고 STORED로 남는다. 운영 로그용)
	 */
	public record Enqueued(int inserted, int requeued, List<UUID> detached) {
	}

	/** 현재 채택 포인터 묶음의 S1 필수 문서 중, 고정 파싱 형식이 HWP·HWPX인 살아 있는 첨부(고정 문서 포트와 같은 기준). */
	private static final String ADOPTED_CONVERTIBLE = """
		SELECT DISTINCT ON (d.id) d.id AS document_id, pr.input_format
		FROM notice_adoption_pointer ap
		JOIN notice_adoption_bundle b ON b.id = ap.adoption_bundle_id AND b.opportunity_revision_id = ap.opportunity_revision_id
		JOIN notice_review_snapshot s ON s.id = b.review_snapshot_id
		JOIN notice_input_selection_item i ON i.input_selection_id = s.input_selection_id
		     AND i.requiredness = 'REQUIRED' AND i.input_kind = 'DOCUMENT' AND i.input_key LIKE 'PARSE:%'
		JOIN notice_document_parse_result pr ON pr.parse_result_id = substr(i.input_key, 7)
		JOIN document d ON d.id = pr.document_id AND d.opportunity_revision_id = ap.opportunity_revision_id
		     AND d.document_status = 'ACTIVE' AND d.download_status = 'DOWNLOADED'
		WHERE (pr.input_format = 'HWP' AND :hwpReady) OR (pr.input_format = 'HWPX' AND :officeReady)
		ORDER BY d.id
		""";

	/**
	 * 채택된 공고의 HWP·HWPX 첨부를 사용자가 보기를 누르기 전에 변환 대기로 넣는다(1단계 추출은 검증된 변환본 PDF만 쓴다, AI).
	 * <ul>
	 *   <li>변환본 행이 없으면 고정 파싱 형식으로 PENDING을 넣는다. 이미 행이 있으면(어떤 상태든) 넣지 않는다</li>
	 *   <li>READY지만 {@code source_sha256}이 없는 옛 변환본은, 형식이 고정 파싱과 같고 선점이 없을 때만 PENDING으로 되돌린다.
	 *       원본 해시를 지금 값으로 채우지 않는다(당시 변환 원본과 같다는 보장이 없음). 다시 변환이 끝날 때 {@link #complete}가
	 *       원본을 대조해 기록한다. 예전 HWP 작업 결과를 재사용하지 않도록 HWP 작업 id도 새로 받는다</li>
	 *   <li>기존 변환본 PDF(007)는 지우지 않는다. READY가 아니면 연결을 둘 수 없어(ck_notice_document_preview_ready_file) 떼기만 한다</li>
	 *   <li>PENDING·PROCESSING·FAILED·NOT_SUPPORTED 행은 건드리지 않는다</li>
	 *   <li>그 형식의 변환기가 쉬는 중이면 넣지도 되돌리지도 않는다(변환되지 않을 대기로 화면 보기만 막지 않게)</li>
	 * </ul>
	 */
	/**
	 * 수집된 공고의 HWP·HWPX 첨부도 보기를 누르기 전에 변환 대기로 넣는다(11-16, 공고가 들어오면 PDF로 미리 바꿔 둔다).
	 * <ul>
	 *   <li>대상: 서비스 범위 안(IN_SERVICE_SCOPE)이고 대표 마감이 지나지 않은 공고(ANNOUNCEMENT, 취소 제외)의 현재 확정 버전에서
	 *       내려받아 저장된 살아 있는 첨부. 형식은 같은 파일의 파싱 판정 형식(HWP·HWPX)을 먼저, 없으면 파일 이름 확장자로 정한다</li>
	 *   <li>변환본 행이 이미 있으면(어떤 상태든) 넣지 않는다</li>
	 *   <li>대기열을 짧게 유지한다: 지금 PENDING·PROCESSING 행이 {@code maxQueue} 미만일 때 그만큼만, 마감 가까운 순으로 넣는다.
	 *       사용자가 누른 보기가 미리 넣은 대기 뒤로 오래 밀리지 않게 하려는 것이다</li>
	 *   <li>그 형식의 변환기가 쉬는 중이면 넣지 않는다</li>
	 * </ul>
	 *
	 * @return 새로 넣은 대기 수
	 */
	public int enqueueCollected(boolean officeReady, boolean hwpReady, int maxQueue) {
		if ((!officeReady && !hwpReady) || maxQueue <= 0) {
			return 0;
		}
		return jdbc.update("""
			INSERT INTO notice_document_preview (document_id, source_format, preview_status)
			SELECT c.document_id, c.fmt, 'PENDING' FROM (
			    SELECT d.id AS document_id, deadline.closes_at,
			           COALESCE((SELECT pr.input_format FROM notice_document_parse_result pr
			                     WHERE pr.document_id = d.id AND pr.input_file_sha256 = d.content_hash
			                       AND pr.input_format IN ('HWP', 'HWPX')
			                     LIMIT 1),
			                    CASE lower(substring(d.original_name FROM '\\.([A-Za-z0-9]+)$'))
			                         WHEN 'hwp' THEN 'HWP' WHEN 'hwpx' THEN 'HWPX' END) AS fmt
			    FROM opportunity op
			    JOIN opportunity_revision r ON r.opportunity_id = op.id AND r.revision_status = 'FINALIZED'
			     AND r.revision_no = (SELECT max(x.revision_no) FROM opportunity_revision x
			                          WHERE x.opportunity_id = op.id AND x.revision_status = 'FINALIZED')
			    JOIN LATERAL (
			        SELECT CASE WHEN count(dl.id) > 0 AND bool_and(dl.interpretation_status = 'SUCCEEDED' AND dl.ends_at IS NOT NULL)
			                    THEN min(dl.ends_at) END AS closes_at
			        FROM opportunity_deadlines dl
			        WHERE dl.opportunity_revision_id = r.id AND dl.is_required IS TRUE
			          AND dl.requirement_policy_version = 'notice-deadline/v1') deadline ON true
			    JOIN document d ON d.opportunity_revision_id = r.id AND d.document_status = 'ACTIVE'
			     AND d.download_status = 'DOWNLOADED'
			    JOIN stored_object o ON o.id = d.stored_object_id AND o.storage_status = 'STORED'
			    WHERE op.unit_type = 'ANNOUNCEMENT' AND op.record_status <> 'CANCELLED'
			      AND EXISTS (SELECT 1 FROM opportunity_classifications sc
			                  WHERE sc.opportunity_revision_id = r.id AND sc.scope_status = 'IN_SERVICE_SCOPE')
			      AND deadline.closes_at > now()
			      AND NOT EXISTS (SELECT 1 FROM notice_document_preview p WHERE p.document_id = d.id)) c
			WHERE (c.fmt = 'HWP' AND :hwpReady) OR (c.fmt = 'HWPX' AND :officeReady)
			ORDER BY c.closes_at, c.document_id
			LIMIT GREATEST(:maxQueue - (SELECT count(*) FROM notice_document_preview
			                              WHERE preview_status IN ('PENDING', 'PROCESSING')), 0)
			ON CONFLICT (document_id) DO NOTHING
			""", new MapSqlParameterSource("officeReady", officeReady).addValue("hwpReady", hwpReady)
			.addValue("maxQueue", maxQueue));
	}

	public Enqueued enqueueAdopted(boolean officeReady, boolean hwpReady) {
		if (!officeReady && !hwpReady) {
			return new Enqueued(0, 0, List.of());
		}
		MapSqlParameterSource params = new MapSqlParameterSource("officeReady", officeReady).addValue("hwpReady", hwpReady);
		int inserted = jdbc.update("""
			INSERT INTO notice_document_preview (document_id, source_format, preview_status)
			SELECT a.document_id, a.input_format, 'PENDING' FROM (""" + ADOPTED_CONVERTIBLE + """
			) a
			ON CONFLICT (document_id) DO NOTHING
			""", params);
		List<UUID> detached = jdbc.query("""
			WITH adopted AS (""" + ADOPTED_CONVERTIBLE + """
			), target AS (
			    SELECT p.document_id, p.stored_object_id
			    FROM notice_document_preview p JOIN adopted a ON a.document_id = p.document_id
			    WHERE p.preview_status = 'READY' AND p.source_sha256 IS NULL AND p.lease_token IS NULL
			      AND p.source_format = a.input_format
			    FOR UPDATE OF p SKIP LOCKED)
			UPDATE notice_document_preview p
			SET preview_status = 'PENDING', stored_object_id = NULL, attempt_count = 0, next_attempt_at = now(),
			    last_error_code = NULL, native_ai_job_id = NULL, native_request_id = gen_random_uuid()
			FROM target
			WHERE p.document_id = target.document_id
			RETURNING target.stored_object_id
			""", params, (rs, n) -> rs.getObject(1, UUID.class));
		return new Enqueued(inserted, detached.size(), List.copyOf(detached));
	}

	/** 선점이 만료된 진행 중 행 중 시도 상한에 닿은 것을 변환 없이 FAILED로 끝낸다. */
	public int failInterrupted(int maxAttempts, String errorCode) {
		return jdbc.update("""
			UPDATE notice_document_preview
			SET preview_status = 'FAILED', lease_token = NULL, lease_expires_at = NULL, last_error_code = :code
			WHERE preview_status = 'PROCESSING' AND lease_expires_at <= now() AND attempt_count >= :max
			""", new MapSqlParameterSource("max", maxAttempts).addValue("code", errorCode));
	}

	/**
	 * 차례가 된 대기(또는 선점이 만료된 진행 중) 한 건을 PROCESSING으로 잡고 시도 수를 센다. 첨부가 지워졌거나 원본이 저장되지
	 * 않은 행은 고르지 않는다.
	 */
	public Optional<Claimed> claimDue(Duration lease, int maxAttempts) {
		return claimDue(lease, maxAttempts, true, true);
	}

	Optional<Claimed> claimDue(Duration lease, int maxAttempts, boolean officeReady, boolean hwpReady) {
		UUID token = UUID.randomUUID();
		return jdbc.query("""
			WITH picked AS (
			    SELECT p.document_id, o.storage_uri
			    FROM notice_document_preview p
			    JOIN document d ON d.id = p.document_id
			    JOIN stored_object o ON o.id = d.stored_object_id
			    WHERE ((p.preview_status = 'PENDING' AND p.next_attempt_at <= now())
			        OR (p.preview_status = 'PROCESSING' AND p.lease_expires_at <= now()))
			      AND p.attempt_count < :max
			      AND d.document_status = 'ACTIVE' AND o.storage_status = 'STORED'
			      AND ((p.source_format = 'HWP' AND :hwpReady)
			        OR (p.source_format IN ('HWPX','DOCX') AND :officeReady))
			    ORDER BY p.next_attempt_at, p.document_id
			    FOR UPDATE OF p SKIP LOCKED
			    LIMIT 1)
			UPDATE notice_document_preview p
			SET preview_status = 'PROCESSING', attempt_count = p.attempt_count + 1, lease_token = :token,
			    lease_expires_at = now() + make_interval(secs => :lease)
			FROM picked
			WHERE p.document_id = picked.document_id
			RETURNING p.document_id, p.source_format, p.attempt_count, picked.storage_uri
			""", new MapSqlParameterSource("max", maxAttempts).addValue("token", token)
			.addValue("officeReady", officeReady).addValue("hwpReady", hwpReady)
			.addValue("lease", lease.toMillis() / 1000.0), (rs, n) -> new Claimed(rs.getObject("document_id", UUID.class),
			token, NoticeAttachmentFormat.valueOf(rs.getString("source_format")), rs.getString("storage_uri"),
			rs.getInt("attempt_count"))).stream().findFirst();
	}

	/**
	 * 실패·미룸 기록. {@code uncount}면 이번 선점의 시도 수를 되돌린다(설정 오류·자리 없음).
	 *
	 * @return 선점을 잃었으면 false
	 */
	public boolean release(Claimed claimed, String status, boolean uncount, Duration retryAfter, String errorCode) {
		return jdbc.update("""
			UPDATE notice_document_preview
			SET preview_status = :status, lease_token = NULL, lease_expires_at = NULL, last_error_code = :code,
			    attempt_count = attempt_count - CASE WHEN :uncount THEN 1 ELSE 0 END,
			    next_attempt_at = now() + make_interval(secs => :after)
			WHERE document_id = :id AND lease_token = :token
			""", new MapSqlParameterSource("id", claimed.documentId()).addValue("token", claimed.leaseToken())
			.addValue("status", status).addValue("uncount", uncount).addValue("code", errorCode)
			.addValue("after", retryAfter.toMillis() / 1000.0)) == 1;
	}

	/**
	 * 변환본을 연결해 READY로 둔다. 선점을 잃었거나 첨부가 지워졌으면 false.
	 */
	public boolean complete(Claimed claimed, UUID storedObjectId) {
		return jdbc.update("""
			UPDATE notice_document_preview p
			SET preview_status = 'READY', stored_object_id = :file, lease_token = NULL, lease_expires_at = NULL,
			    last_error_code = NULL, source_sha256 = (SELECT d.content_hash FROM document d WHERE d.id=p.document_id)
			WHERE p.document_id = :id AND p.lease_token = :token
			  AND EXISTS (SELECT 1 FROM document d JOIN stored_object o ON o.id=d.stored_object_id
			      WHERE d.id=p.document_id AND d.document_status='ACTIVE' AND d.download_status='DOWNLOADED'
			      AND o.storage_status='STORED' AND o.storage_uri=:sourceUri AND d.content_hash=o.content_hash
			      AND o.content_hash ~ '^[0-9a-f]{64}$')
			""", new MapSqlParameterSource("id", claimed.documentId()).addValue("token", claimed.leaseToken()).addValue("sourceUri",claimed.sourceUri())
			.addValue("file", storedObjectId)) == 1;
	}

    /** 과거 HWP 미지원 판정만 내용 재확인 후 되돌린다. 기존 변환 결과/실패는 보존한다. */
    public void reopenUnsupportedHwp(UUID documentId) {
        jdbc.update("""
            UPDATE notice_document_preview SET source_format='HWP', preview_status='PENDING',
                attempt_count=0, next_attempt_at=now(), last_error_code=NULL
            WHERE document_id=:id AND preview_status='NOT_SUPPORTED' AND stored_object_id IS NULL
            """, new MapSqlParameterSource("id", documentId));
    }

    record HwpSource(UUID revisionId, long contentVersion, String storageUri, long byteSize,
                     String sha256, UUID requestId, String nativeJobId) {}
    record HwpJob(String aiJobId, boolean nativeJob) {}

    Optional<HwpSource> hwpSource(Claimed claimed) {
        return jdbc.query("""
            SELECT d.opportunity_revision_id,r.revision_no,o.storage_uri,o.byte_size,o.content_hash,
                   p.native_request_id,p.native_ai_job_id
            FROM notice_document_preview p JOIN document d ON d.id=p.document_id
            JOIN opportunity_revision r ON r.id=d.opportunity_revision_id
            JOIN stored_object o ON o.id=d.stored_object_id
            WHERE p.document_id=:id AND p.lease_token=:token AND p.source_format='HWP'
              AND d.document_status='ACTIVE' AND d.download_status='DOWNLOADED'
              AND o.storage_status='STORED' AND d.content_hash=o.content_hash AND o.storage_uri=:uri
            """, lease(claimed).addValue("uri", claimed.sourceUri()), (rs,n) -> new HwpSource(
                rs.getObject(1,UUID.class),rs.getLong(2),rs.getString(3),rs.getLong(4),rs.getString(5),
                rs.getObject(6,UUID.class),rs.getString(7))).stream().findFirst();
    }

    Optional<HwpJob> reusableHwpJob(Claimed claimed, HwpSource source) {
        if (source.nativeJobId()!=null) return Optional.of(new HwpJob(source.nativeJobId(),true));
        return jdbc.query("""
            SELECT ai_job_id FROM processing_run
            WHERE document_id=:id AND event_type='PROCESSING' AND content_version=:version
              AND file_hash=:sha AND ai_job_id IS NOT NULL AND run_status IN ('QUEUED','PROCESSING','SUCCEEDED')
            ORDER BY attempt_no DESC LIMIT 1
            """, new MapSqlParameterSource("id",claimed.documentId()).addValue("version",source.contentVersion())
                .addValue("sha",source.sha256()), (rs,n)->new HwpJob(rs.getString(1),false)).stream().findFirst();
    }

    boolean bindNativeJob(Claimed claimed, String jobId) {
        return jdbc.update("""
            UPDATE notice_document_preview SET native_ai_job_id=:job
            WHERE document_id=:id AND lease_token=:token
            """,lease(claimed).addValue("job",jobId))==1;
    }

    boolean rotateNativeJob(Claimed claimed) {
        return jdbc.update("""
            UPDATE notice_document_preview SET native_ai_job_id=NULL,native_request_id=gen_random_uuid()
            WHERE document_id=:id AND lease_token=:token
            """,lease(claimed))==1;
    }

    private static MapSqlParameterSource lease(Claimed claimed) {
        return new MapSqlParameterSource("id",claimed.documentId()).addValue("token",claimed.leaseToken());
    }
}
