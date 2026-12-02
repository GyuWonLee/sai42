package a509.sai42.notice.preorder;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.integration.procurement.attachment.AttachmentDownloadFailure;
import a509.sai42.integration.procurement.attachment.NoticeAttachmentRole;
import a509.sai42.integration.procurement.attachment.NoticeAttachmentSource;
import a509.sai42.notice.attachment.NoticeAttachmentStorer;
import a509.sai42.notice.attachment.NoticeAttachmentStorer.AttachmentLink;
import a509.sai42.notice.attachment.NoticeAttachmentStorer.Result;

/**
 * 사전규격 첨부(021 URL) → 022 {@code pre_spec_documents} 다운로드(NTC-009 후속).
 *
 * <ul>
 *   <li>대상: 사전규격의 <b>현재 관측 버전</b> 021 행 중 022가 없는 것. 022 행(PENDING)을 먼저 만들고, 공고 첨부와 같은 저장기
 *       ({@link NoticeAttachmentStorer}: 임시 파일 → 007 예약 → 업로드 → 007 STORED와 022 연결을 한 TX)로 받는다.</li>
 *   <li>원천 URL에 파일명이 없어(예: {@code downloadFile.do?bfSpecRegNo=…&fileSeq=1}) 022 {@code original_name}은
 *       {@code 사전규격_<등록번호>_<순번>}으로 둔다.</li>
 *   <li>다운로드 실패: URL이 잘못되면 URL_INVALID, 그 밖은 FAILED(v1은 자동 재시도 없음). 저장소 쪽 실패는 PENDING으로 남겨 다음 실행이
 *       다시 받는다.</li>
 *   <li>저장기 빈은 공고 첨부 스위치({@code sai42.notice.attachment.enabled})가 켜져야 생긴다. 없으면 아무것도 하지 않는다.</li>
 *   <li>트랜잭션 밖에서 부른다(저장기가 트랜잭션 안 호출을 거절).</li>
 * </ul>
 */
@Component
public class PreSpecAttachmentDownloads {

	private static final Logger log = LoggerFactory.getLogger(PreSpecAttachmentDownloads.class);

	private final JdbcTemplate jdbc;
	private final TransactionTemplate transaction;
	private final ObjectProvider<NoticeAttachmentStorer> storers;

	public PreSpecAttachmentDownloads(JdbcTemplate jdbc, TransactionTemplate transaction,
		ObjectProvider<NoticeAttachmentStorer> storers) {
		this.jdbc = jdbc;
		this.transaction = transaction;
		this.storers = storers;
	}

	/** @return 이번 실행에서 처리한 022 행 결과(문서 id → 상태) */
	public List<Outcome> run(int limit) {
		NoticeAttachmentStorer storer = storers.getIfAvailable();
		if (storer == null) {
			return List.of();
		}
		transaction.executeWithoutResult(status -> registerMissing(limit));
		List<Map<String, Object>> pending = jdbc.queryForList("""
			SELECT d.id, a.source_url, a.attachment_seq
			FROM pre_spec_documents d JOIN pre_spec_attachment a ON a.id = d.pre_spec_attachment_id
			WHERE d.download_status = 'PENDING' AND d.stored_object_id IS NULL AND d.document_status = 'ACTIVE'
			ORDER BY d.created_at, d.id LIMIT ?
			""", limit);
		List<Outcome> outcomes = new ArrayList<>();
		for (Map<String, Object> row : pending) {
			UUID documentId = (UUID) row.get("id");
			int seq = ((Number) row.get("attachment_seq")).intValue();
			NoticeAttachmentSource source = new NoticeAttachmentSource(NoticeAttachmentRole.SPECIFICATION_ATTACHMENT, seq,
				"specDocFileUrl" + seq, (String) row.get("source_url"), null);
			Result result = storer.storeTo(link(documentId), source);
			String status = switch (result) {
				case Result.Stored stored -> "DOWNLOADED";
				case Result.AlreadyCompleted done -> "DOWNLOADED";
				case Result.DownloadFailed failed -> failure(documentId, failed.failure().reason());
				default -> "PENDING"; // 저장소·정리 경합: 다음 실행이 다시 받는다
			};
			outcomes.add(new Outcome(documentId, status));
		}
		if (!outcomes.isEmpty()) {
			log.info("사전규격 첨부 다운로드: {}건", outcomes.size());
		}
		return outcomes;
	}

	/** 현재 관측 버전 021 중 022가 없는 것에 PENDING 행을 만든다. */
	int registerMissing(int limit) {
		List<Map<String, Object>> missing = jdbc.queryForList("""
			SELECT a.id, a.attachment_seq, s.registration_no
			FROM pre_spec_attachment a JOIN pre_spec s ON s.id = a.pre_spec_id
			WHERE a.observation_version = s.observation_version
			  AND NOT EXISTS (SELECT 1 FROM pre_spec_documents d WHERE d.pre_spec_attachment_id = a.id)
			ORDER BY a.created_at, a.id LIMIT ?
			""", limit);
		for (Map<String, Object> row : missing) {
			jdbc.update("""
				INSERT INTO pre_spec_documents (id, pre_spec_attachment_id, original_name, download_status,
				    extraction_status, document_status)
				VALUES (?, ?, ?, 'PENDING', 'NOT_STARTED', 'ACTIVE')
				ON CONFLICT (pre_spec_attachment_id) DO NOTHING
				""", IdGenerator.newId(), row.get("id"),
				"사전규격_" + row.get("registration_no") + "_" + row.get("attachment_seq"));
		}
		return missing.size();
	}

	private String failure(UUID documentId, AttachmentDownloadFailure reason) {
		String status = reason == AttachmentDownloadFailure.INVALID_URL || reason == AttachmentDownloadFailure.URL_MISSING
			|| reason == AttachmentDownloadFailure.HOST_NOT_ALLOWED
			? "URL_INVALID" : "FAILED";
		jdbc.update("UPDATE pre_spec_documents SET download_status = ? WHERE id = ? AND download_status = 'PENDING'",
			status, documentId);
		return status;
	}

	static AttachmentLink link(UUID preSpecDocumentId) {
		return new AttachmentLink() {
			@Override
			public boolean link(JdbcTemplate jdbc, UUID storedObjectId, String sha256) {
				return jdbc.update("""
					UPDATE pre_spec_documents SET stored_object_id = ?, download_status = 'DOWNLOADED'
					WHERE id = ? AND stored_object_id IS NULL AND download_status = 'PENDING' AND document_status = 'ACTIVE'
					""", storedObjectId, preSpecDocumentId) == 1;
			}

			@Override
			public boolean linkedTo(JdbcTemplate jdbc, UUID storedObjectId) {
				Integer count = jdbc.queryForObject(
					"SELECT count(*) FROM pre_spec_documents WHERE id = ? AND stored_object_id = ?", Integer.class,
					preSpecDocumentId, storedObjectId);
				return count != null && count > 0;
			}
		};
	}

	/** @param status DOWNLOADED / URL_INVALID / FAILED / PENDING(다음 실행에 다시) */
	public record Outcome(UUID documentId, String status) {
	}
}
