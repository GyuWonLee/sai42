package a509.sai42.notice.query;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.exception.ErrorCode;
import a509.sai42.integration.preview.PdfPreviewConverter;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StorageArea;
import a509.sai42.integration.storage.StorageException;
import a509.sai42.integration.storage.StoredObjectNotFoundException;
import a509.sai42.notice.attachment.NoticeAttachmentFormat;
import a509.sai42.notice.attachment.NoticeAttachmentStorageLocation;
import a509.sai42.notice.attachment.NoticeDocumentPreviewRepository;
import a509.sai42.notice.attachment.NoticeDocumentPreviewRepository.Preview;

/**
 * 공고 첨부 원본 보기(ORG-001 보강, 기업 문서 6.12A와 같은 FE 계약). 화면 표시용(inline) 응답만 주고 저장용 다운로드는
 * 기존 {@code original-access}의 서명 URL을 쓴다.
 *
 * <ul>
 *   <li><b>대상·권한</b>: {@code original-access}와 같다 — 공고 상세를 볼 수 있는 회원, 현재 공개 버전의 첨부만, 내려받아 저장된
 *       첨부만(품질 BLOCKED·삭제·미저장은 404).</li>
 *   <li><b>지연 판별·변환</b>: 처음 보기를 누르면 내용으로 형식을 판별해 {@code notice_document_preview} 행을 만든다. PDF·PNG·JPEG는
 *       원본을, HWP·HWPX·DOCX는 변환본 PDF를 보여준다. 변환은 백그라운드 작업이 하고 그동안은 409({@code viewStatus}).</li>
 *   <li><b>보기 상태</b>({@link ViewStatus}, 기업 문서와 같은 값): 변환본이 있으면 변환기를 꺼도 보여주고, 없는데 변환기가 꺼져
 *       있으면 NOT_SUPPORTED. HWP는 별도 SDK 경로를 쓰며 클라이언트/미리보기 설정이 없으면 NOT_SUPPORTED.</li>
 * </ul>
 */
@Service
public class NoticeAttachmentViewService {

	private static final Logger log = LoggerFactory.getLogger(NoticeAttachmentViewService.class);
	private static final StorageArea AREA = StorageArea.NOTICE_ATTACHMENTS;

	private final NoticeQueryService notices;
	private final NamedParameterJdbcTemplate jdbc;
	private final FileStorage storage;
	private final NoticeDocumentPreviewRepository previews;
	private final ObjectProvider<PdfPreviewConverter> converters;
    private a509.sai42.notice.attachment.NoticeHwpNativePreview hwpPreview;
    @org.springframework.beans.factory.annotation.Autowired
    void hwpPreview(a509.sai42.notice.attachment.NoticeHwpNativePreview preview) { this.hwpPreview=preview; }

	public NoticeAttachmentViewService(NoticeQueryService notices, NamedParameterJdbcTemplate jdbc, FileStorage storage,
		NoticeDocumentPreviewRepository previews, ObjectProvider<PdfPreviewConverter> converters) {
		this.notices = notices;
		this.jdbc = jdbc;
		this.storage = storage;
		this.previews = previews;
		this.converters = converters;
	}

	/** 원본 보기 상태(기업 문서 DocumentViewStatus와 같은 값). */
	public enum ViewStatus {
		ORIGINAL, CONVERSION_PENDING, CONVERSION_PROCESSING, CONVERSION_READY, CONVERSION_FAILED, NOT_SUPPORTED
	}

	/** 보기 불가 오류(기업 문서와 같은 코드 이름). {@code error.details.viewStatus}에 보기 상태를 담는다. */
	enum ViewErrorCode implements ErrorCode {
		DOCUMENT_VIEW_NOT_AVAILABLE(HttpStatus.CONFLICT, "이 첨부는 화면에서 바로 볼 수 없습니다.");

		private final HttpStatus status;
		private final String message;

		ViewErrorCode(HttpStatus status, String message) {
			this.status = status;
			this.message = message;
		}

		@Override
		public HttpStatus status() {
			return status;
		}

		@Override
		public String code() {
			return name();
		}

		@Override
		public String message() {
			return message;
		}
	}

	/**
	 * @param converted 변환본 PDF면 true(응답 헤더 {@code X-Document-Preview: converted})
	 */
	public record Content(InputStream stream, String mediaType, String fileName, boolean converted) {
	}

	/**
	 * @throws BusinessException 404 RESOURCE_NOT_FOUND(없는·다른 버전·보기 불가 첨부), 409 DOCUMENT_VIEW_NOT_AVAILABLE
	 */
	// 409(변환 대기)여도 처음 판별해 만든 행은 남겨야 변환 작업이 집어 간다
	@Transactional(noRollbackFor = BusinessException.class)
	public Content open(UUID userId, UUID noticeId, UUID documentId) {
		Objects.requireNonNull(documentId, "documentId");
		UUID versionId = notices.get(userId, noticeId).currentVersionId();
		List<Map<String, Object>> rows = jdbc.queryForList("""
			SELECT d.original_name, d.document_status, d.download_status, o.storage_status, o.storage_uri,
			       r.overall_status
			FROM document d JOIN opportunity_revision r ON r.id = d.opportunity_revision_id
			LEFT JOIN stored_object o ON o.id = d.stored_object_id
			WHERE d.id = :doc AND d.opportunity_revision_id = :rev
			""", new MapSqlParameterSource("doc", documentId).addValue("rev", versionId));
		if (rows.isEmpty()) {
			throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);
		}
		Map<String, Object> row = rows.getFirst();
		String reason = NoticeOriginalAccessService.unavailableReason((String) row.get("document_status"),
			(String) row.get("download_status"), (String) row.get("storage_status"),
			"BLOCKED".equals(row.get("overall_status")));
		Optional<String> sourceKey = NoticeAttachmentStorageLocation.keyOf((String) row.get("storage_uri"));
		if (reason != null || sourceKey.isEmpty()) {
			throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);
		}
		Preview preview = previews.find(documentId).orElseGet(() -> {
			previews.insertIfAbsent(documentId, detect(documentId, sourceKey.get()));
			return previews.find(documentId).orElseThrow();
		});
        if ("NOT_SUPPORTED".equals(preview.status())
            && detect(documentId,sourceKey.get())==NoticeAttachmentFormat.HWP) {
            previews.reopenUnsupportedHwp(documentId);
            preview=previews.find(documentId).orElseThrow();
        }
		String name = row.get("original_name") == null ? "공고첨부" : (String) row.get("original_name");
		ViewStatus status = viewStatus(preview);
		if (status == ViewStatus.ORIGINAL) {
			return new Content(open(sourceKey.get(), documentId), preview.format().mediaType(), name, false);
		}
		if (status == ViewStatus.CONVERSION_READY) {
			String previewKey = NoticeAttachmentStorageLocation.keyOf(preview.previewUri()).orElseThrow(() ->
				new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
			return new Content(open(previewKey, documentId), NoticeAttachmentFormat.PDF.mediaType(), name + ".pdf", true);
		}
		throw new BusinessException(ViewErrorCode.DOCUMENT_VIEW_NOT_AVAILABLE,
			ViewErrorCode.DOCUMENT_VIEW_NOT_AVAILABLE.message(), List.of(), Map.of("viewStatus", status.name()));
	}

	/**
	 * 목록용 보기 상태: 판별한 적이 있으면 그 상태, 아직 판별 전이면 파일명 확장자로 미리 정한 상태(FE 11-12 — "보기"를 누르기 전에도
	 * 볼 수 없는 파일의 버튼을 끄게). 실제 형식은 "보기"를 누를 때 내용으로 다시 판별하므로 이 값은 예측이다.
	 * <ul>
	 *   <li>PDF·PNG·JPG·JPEG → ORIGINAL(바로 보기)</li>
	 *   <li>DOCX·HWPX → 변환기가 있으면 CONVERSION_PENDING(변환 대상, READY를 미리 주지 않음), 없으면 NOT_SUPPORTED</li>
	 *   <li>HWP → HWP SDK 미리보기 경로가 켜져 있으면 CONVERSION_PENDING, 아니면 NOT_SUPPORTED(AI 11-12 공고 첨부 연결)</li>
	 *   <li>그 밖의 확장자 → NOT_SUPPORTED</li>
	 *   <li>확장자가 없으면 null(내용을 봐야 알 수 있음)</li>
	 * </ul>
	 */
	ViewStatus listViewStatus(Preview preview, String originalName) {
		if (preview != null) {
			return viewStatus(preview);
		}
		String name = originalName == null ? "" : originalName.strip();
		int dot = name.lastIndexOf('.');
		if (dot < 0 || dot == name.length() - 1) {
			return null;
		}
		return switch (name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT)) {
			case "pdf", "png", "jpg", "jpeg" -> ViewStatus.ORIGINAL;
			case "docx", "hwpx" -> converters.getIfAvailable() == null ? ViewStatus.NOT_SUPPORTED : ViewStatus.CONVERSION_PENDING;
			// HWP는 별도 SDK 경로(AI 11-12 공고 첨부 연결) — 그 경로가 켜져 있을 때만 변환 대상
			case "hwp" -> hwpPreview != null && hwpPreview.enabled() ? ViewStatus.CONVERSION_PENDING : ViewStatus.NOT_SUPPORTED;
			default -> ViewStatus.NOT_SUPPORTED;
		};
	}

	/**
	 * 보기 상태. 아직 보기를 누르지 않아 판별 전이면 null(누르면 판별한다).
	 */
	ViewStatus viewStatus(Preview preview) {
		if (preview == null) {
			return null;
		}
		return switch (preview.status()) {
			case "ORIGINAL" -> ViewStatus.ORIGINAL;
			case "READY" -> preview.previewUri() == null ? ViewStatus.CONVERSION_FAILED : ViewStatus.CONVERSION_READY;
			case "NOT_SUPPORTED" -> ViewStatus.NOT_SUPPORTED;
			default -> !(preview.format()==NoticeAttachmentFormat.HWP
                ? hwpPreview!=null && hwpPreview.enabled() : converters.getIfAvailable()!=null)
                ? ViewStatus.NOT_SUPPORTED : switch (preview.status()) {
				case "PROCESSING" -> ViewStatus.CONVERSION_PROCESSING;
				case "FAILED" -> ViewStatus.CONVERSION_FAILED;
				default -> ViewStatus.CONVERSION_PENDING;
			};
		};
	}

	private NoticeAttachmentFormat detect(UUID documentId, String key) {
		try (InputStream in = open(key, documentId)) {
			return NoticeAttachmentFormat.detect(in).orElse(null);
		} catch (IOException e) {
			log.warn("공고 첨부 형식을 판별하지 못했습니다: documentId={} cause={}", documentId, e.getClass().getSimpleName());
			throw new BusinessException(CommonErrorCode.TEMPORARILY_UNAVAILABLE);
		}
	}

	private InputStream open(String key, UUID documentId) {
		try {
			return storage.open(AREA, key);
		} catch (StoredObjectNotFoundException e) {
			log.error("공고 첨부 파일이 저장소에 없습니다: documentId={}", documentId);
			throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);
		} catch (StorageException e) {
			log.warn("공고 첨부 파일을 열지 못했습니다: documentId={} cause={}", documentId, e.getClass().getSimpleName());
			throw new BusinessException(CommonErrorCode.TEMPORARILY_UNAVAILABLE);
		}
	}
}
