package a509.sai42.notice.fixedinput;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.analysis.input.StoredNoticeAssessmentDocumentSource;
import a509.sai42.analysis.input.StoredNoticeAssessmentDocumentSource.StoredDocument;
import a509.sai42.notice.attachment.NoticeAttachmentStorageLocation;
import a509.sai42.analysis.input.StoredNoticeAssessmentDocumentSource.ParsedReference;
import a509.sai42.analysis.llm.api.CanonicalHashing;
import a509.sai42.common.idempotency.RequestHasher;
import tools.jackson.databind.json.JsonMapper;

/**
 * BE3 3단계 추출용 고정 문서 목록 포트(BE3 11-11 요청) — BE3가 BE2 표를 SQL로 직접 읽지 않도록 BE2가 구현한다.
 *
 * <ul>
 *   <li><b>고르는 기준</b>: 공고 버전의 채택 묶음(S0 → 묶음 → S2 → S1)이 필수(REQUIRED)로 고른 문서 입력({@code PARSE:<parseResultId>})
 *       전부. 신청 단위 버전이면 부모 공고 버전의 채택을 따른다(고정 입력과 같은 규칙). 돌려주는 {@code noticeVersionId}는 요청한 버전이다.</li>
 *   <li><b>조건</b>: 006 문서가 ACTIVE·DOWNLOADED, 007 저장 객체가 STORED·SHA-256·만료 전이고, S1 지문 = 007 해시 = 006 해시.
 *       하나라도 어긋나거나 채택·필수 문서가 없으면 <b>빈 목록</b>(BE3가 유료 호출 전에 보류).</li>
 *   <li>{@code storageKey}는 007 {@code storage_uri}에서 영역 접두사({@code notice-attachments/})를 뗀 키
 *       ({@link NoticeAttachmentStorageLocation#keyOf}) — {@code FileStorage.open(NOTICE_ATTACHMENTS, key)}에 그대로 쓴다.</li>
 *   <li>역할은 006 {@code document_role} 원값(STANDARD_NOTICE·SPECIFICATION_ATTACHMENT).</li>
 * </ul>
 * 인터페이스는 버전만 받아 <b>지금 채택</b> 기준이다. 고정 입력의 묶음과 같은 묶음을 보장하려면 {@link #findAuthorizedFixedDocuments(UUID, UUID, long)}
 * (포인터 이력으로 그 묶음의 S1을 찾음) — BE3가 11-11 이 시그니처로 바꾸기로 했다. BE3 변경이 backend에 들어가면 1인자 메서드를 지우고 이 메서드에 @Override를 붙인다.
 */
@Component
public class NoticeFixedDocumentPortAdapter implements StoredNoticeAssessmentDocumentSource.References {

	private final NamedParameterJdbcTemplate jdbc;
	private final Clock clock;
	public NoticeFixedDocumentPortAdapter(NamedParameterJdbcTemplate jdbc, Clock clock) {
		this.jdbc = jdbc;
		this.clock = clock;
	}

	/** 고정 입력과 같은 묶음 기준(포인터 이력의 그 세대가 그 묶음일 때만). 어긋나면 빈 목록. */
	@Override
	@Transactional(readOnly = true)
	public List<StoredDocument> findAuthorizedFixedDocuments(UUID noticeVersionId, UUID bundleId, long pointerSeq) {
		return adoptionRevision(noticeVersionId).filter(rev -> {
			Integer n = jdbc.queryForObject("""
				SELECT count(*) FROM notice_adoption_pointer_history
				WHERE opportunity_revision_id = :rev AND pointer_seq = :seq AND adoption_bundle_id = :bundle
				""", new MapSqlParameterSource("rev", rev).addValue("seq", pointerSeq).addValue("bundle", bundleId),
				Integer.class);
			return n != null && n == 1;
		}).map(rev -> documents(noticeVersionId, rev, bundleId)).orElse(List.of());
	}

	/** 채택을 가진 버전: 신청 단위면 부모 공고 버전, 아니면 자기 자신. 버전이 없으면 empty. */
	private Optional<UUID> adoptionRevision(UUID noticeVersionId) {
		return jdbc.query("SELECT COALESCE(parent_opportunity_revision_id, id) FROM opportunity_revision WHERE id = :rev",
			new MapSqlParameterSource("rev", noticeVersionId), (rs, n) -> rs.getObject(1, UUID.class)).stream().findFirst();
	}

	private List<StoredDocument> documents(UUID noticeVersionId, UUID adoptionRevision, UUID bundleId) {
		List<Map<String, Object>> items = jdbc.queryForList("""
			SELECT i.input_key, i.content_fingerprint,
			       d.id AS document_id, d.document_role, d.content_hash AS document_hash,
			       o.id AS original_object_id,o.storage_uri, o.content_hash AS object_hash, o.byte_size, o.mime_type,
			       p.id AS parse_row_id,p.parse_result_id,p.input_format,p.input_file_sha256,p.response_body_sha256,
			       p.blocks_sha256,p.document_status AS parse_status,p.coverage_state,
			       pb.body_text,pb.purged_at,
			       po.id AS pdf_object_id,po.storage_uri AS pdf_uri,po.content_hash AS pdf_hash,po.byte_size AS pdf_size
			FROM notice_adoption_bundle b
			JOIN notice_review_snapshot s ON s.id = b.review_snapshot_id
			JOIN notice_input_selection_item i ON i.input_selection_id = s.input_selection_id
			LEFT JOIN notice_document_parse_result p
			       ON i.input_key LIKE 'PARSE:%' AND p.parse_result_id = substr(i.input_key, 7)
			LEFT JOIN document d
			       ON d.id = p.document_id AND d.opportunity_revision_id = :rev
			      AND d.document_status = 'ACTIVE' AND d.download_status = 'DOWNLOADED'
			LEFT JOIN stored_object o
			       ON o.id = d.stored_object_id AND o.storage_status = 'STORED' AND o.hash_algorithm = 'SHA-256'
			      AND (o.expires_at IS NULL OR o.expires_at > :now)
			LEFT JOIN notice_document_parse_body pb ON pb.parse_result_id=p.id
			LEFT JOIN notice_document_preview pv ON pv.document_id=d.id AND pv.preview_status='READY'
			     AND pv.source_format=p.input_format AND pv.source_sha256=p.input_file_sha256
			LEFT JOIN stored_object po ON po.id=pv.stored_object_id AND po.storage_status='STORED'
			     AND po.hash_algorithm='SHA-256' AND po.mime_type='application/pdf'
			     AND (po.expires_at IS NULL OR po.expires_at>:now)
			WHERE b.id = :bundle AND b.opportunity_revision_id = :rev
			  AND i.requiredness = 'REQUIRED' AND i.input_kind = 'DOCUMENT'
			ORDER BY i.input_key
			""", new MapSqlParameterSource("bundle", bundleId).addValue("rev", adoptionRevision)
			.addValue("now", Timestamp.from(clock.instant())));
		if (items.isEmpty()) {
			return List.of();
		}
		List<StoredDocument> result = new ArrayList<>();
		for (Map<String, Object> item : items) {
			String fingerprint = (String) item.get("content_fingerprint");
			Optional<String> key = NoticeAttachmentStorageLocation.keyOf((String) item.get("storage_uri"));
			if (item.get("document_id") == null || key.isEmpty() || item.get("byte_size") == null
				|| !fingerprint.equals(item.get("object_hash")) || !fingerprint.equals(item.get("document_hash"))) {
				return List.of();
			}
			String format=(String)item.get("input_format");
			if ("HWP".equals(format) || "HWPX".equals(format)) {
				var pdfKey=NoticeAttachmentStorageLocation.keyOf((String)item.get("pdf_uri"));
				if(pdfKey.isEmpty() || item.get("pdf_object_id")==null || item.get("pdf_size")==null
					|| !CanonicalHashing.isSha256Hex((String)item.get("pdf_hash"))
					|| !fingerprint.equals(item.get("input_file_sha256")) || !"PARSED".equals(item.get("parse_status"))
					|| !"COMPLETE".equals(item.get("coverage_state")) || item.get("purged_at")!=null
					|| !(item.get("body_text") instanceof String body)
					|| !RequestHasher.sha256(body).equals(item.get("response_body_sha256"))) return List.of();
				var envelope=new JsonMapper().readTree(body);
				var parsed=envelope.path("parsedDocument");
				if(!fingerprint.equals(parsed.path("fileSha256").asString())
					|| !item.get("document_id").toString().equals(parsed.path("documentId").asString())
					|| !item.get("blocks_sha256").equals(parsed.path("blocksSha256").asString())) return List.of();
				var source=new ParsedReference((UUID)item.get("original_object_id"),key.get(),fingerprint,
					((Number)item.get("byte_size")).longValue(),(String)item.get("mime_type"),
					(UUID)item.get("parse_row_id"),(String)item.get("parse_result_id"),(String)item.get("response_body_sha256"),
					(String)item.get("blocks_sha256"),(UUID)item.get("pdf_object_id"));
				result.add(new StoredDocument((UUID)item.get("document_id"),noticeVersionId,(String)item.get("document_role"),
					pdfKey.get(),(String)item.get("pdf_hash"),((Number)item.get("pdf_size")).longValue(),"application/pdf",source));
			} else {
				result.add(new StoredDocument((UUID) item.get("document_id"), noticeVersionId, (String) item.get("document_role"),
					key.get(), fingerprint, ((Number) item.get("byte_size")).longValue(), (String) item.get("mime_type")));
			}
		}
		return result;
	}

}
