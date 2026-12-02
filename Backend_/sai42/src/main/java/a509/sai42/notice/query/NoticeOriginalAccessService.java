package a509.sai42.notice.query;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ContentDisposition;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.integration.procurement.attachment.AttachmentFileNames;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StorageArea;
import a509.sai42.notice.attachment.NoticeAttachmentStorageLocation;
import a509.sai42.notice.attachment.NoticeDocumentPreviewRepository;
import a509.sai42.notice.attachment.NoticeDocumentPreviewRepository.Preview;
import a509.sai42.notice.query.NoticeViews.Detail;

/**
 * 공고 원문 접근(ORG-001 {@code GET /notices/{noticeId}/original-access} 원문 조회).
 *
 * <ul>
 *   <li><b>대상·권한</b>: 7.2 상세와 같다({@link NoticeQueryService#get} — ACTIVE 계정, 없는 공고 404, 공개 버전 없음 409).
 *       첨부는 그 응답의 현재 공개 버전(currentVersionId)에 속한 006만 준다.</li>
 *   <li><b>나라장터 원문 링크</b>: 7.2 {@code originalUrl}과 같다(canonical v2 {@code link/NOTICE_DETAIL}, http(s)만).</li>
 *   <li><b>첨부 다운로드</b>: 내려받아 저장된(006 DOWNLOADED, 007 STORED, 문서 ACTIVE) 첨부에만 짧은 만료
 *       ({@value #DOWNLOAD_URL_TTL_MINUTES}분)의 읽기 전용 서명 URL을 발급한다. 공고 품질이 BLOCKED면 저장 첨부도 내려주지 않는다
 *       (3.12 근거 비노출과 같은 기준). 발급할 수 없으면 URL 없이 {@code unavailableReason}만 준다. URL 원문은 로그에 남기지 않는다.</li>
 *   <li><b>나라장터 원본 파일 링크</b>({@code sourceUrl}): 원천이 준 첨부 링크 원문이다(http(s)만). 저장 여부와 관계없이 준다.</li>
 *   <li><b>같은 파일</b>: 표준 공고서가 규격서 첨부와 같은 바이트(sha256 동일)면 {@code sameContentAs}에 먼저 나온 문서 ID를 준다.
 *       화면은 중복 표시를 피할 수 있다. 행을 합치지는 않는다.</li>
 * </ul>
 */
@Service
public class NoticeOriginalAccessService {

	static final long DOWNLOAD_URL_TTL_MINUTES = 5;
	static final Duration DOWNLOAD_URL_TTL = Duration.ofMinutes(DOWNLOAD_URL_TTL_MINUTES);
	private static final Logger log = LoggerFactory.getLogger(NoticeOriginalAccessService.class);

	private final NoticeQueryService notices;
	private final NamedParameterJdbcTemplate jdbc;
	private final FileStorage storage;
	private final Clock clock;
	private final NoticeAttachmentViewService views;
	private final NoticeDocumentPreviewRepository previews;

	public NoticeOriginalAccessService(NoticeQueryService notices, NamedParameterJdbcTemplate jdbc, FileStorage storage,
		Clock clock, NoticeAttachmentViewService views, NoticeDocumentPreviewRepository previews) {
		this.notices = notices;
		this.jdbc = jdbc;
		this.storage = storage;
		this.clock = clock;
		this.views = views;
		this.previews = previews;
	}

	@Transactional(readOnly = true)
	public OriginalAccess get(UUID userId, UUID noticeId) {
		Objects.requireNonNull(noticeId, "noticeId");
		Detail detail = notices.get(userId, noticeId);
		UUID versionId = detail.currentVersionId();
		boolean qualityBlocked = "BLOCKED".equals(jdbc.queryForObject(
			"SELECT overall_status FROM opportunity_revision WHERE id = :rev", new MapSqlParameterSource("rev", versionId),
			String.class));
		List<Map<String, Object>> rows = jdbc.queryForList("""
			SELECT d.id, d.document_role, d.original_name, d.source_url, d.download_status, d.document_status,
			       d.last_download_error_code, o.storage_status, o.storage_uri, o.mime_type, o.byte_size, o.content_hash
			FROM document d LEFT JOIN stored_object o ON o.id = d.stored_object_id
			WHERE d.opportunity_revision_id = :rev
			ORDER BY CASE d.document_role WHEN 'STANDARD_NOTICE' THEN 0 ELSE 1 END, d.source_document_key, d.id
			""", new MapSqlParameterSource("rev", versionId));
		Instant expiresAt = clock.instant().plus(DOWNLOAD_URL_TTL);
		Map<String, UUID> firstByHash = new HashMap<>();
		Map<UUID, Preview> previewRows = previews.findAll(rows.stream().map(r -> (UUID) r.get("id")).toList());
		List<Attachment> attachments = new ArrayList<>(rows.size());
		for (Map<String, Object> row : rows) {
			UUID documentId = (UUID) row.get("id");
			String originalName = (String) row.get("original_name");
			String hash = (String) row.get("content_hash");
			UUID sameContentAs = hash == null ? null : firstByHash.putIfAbsent(hash, documentId);
			String reason = unavailableReason((String) row.get("document_status"), (String) row.get("download_status"),
				(String) row.get("storage_status"), qualityBlocked);
			String downloadUrl = null;
			String originalDownloadUrl = null;
			String downloadFormat = null;
			if (reason == null) {
				Optional<String> key = NoticeAttachmentStorageLocation.keyOf((String) row.get("storage_uri"));
				if (key.isEmpty()) {
					reason = "STORAGE_UNAVAILABLE";
				} else {
					try {
						String fileName = AttachmentFileNames.displayName(originalName).orElse("공고첨부");
						String disposition = ContentDisposition.attachment().filename(fileName, StandardCharsets.UTF_8).build().toString();
						URI url = storage.createSignedReadUrl(StorageArea.NOTICE_ATTACHMENTS, key.get(), DOWNLOAD_URL_TTL, disposition);
						downloadUrl = url.toString();
						originalDownloadUrl = downloadUrl;
						downloadFormat = "ORIGINAL";
						// 11-16: HWP·HWPX·DOCX 변환본 PDF가 있으면 내려받기도 PDF로 준다(원본은 originalDownloadUrl)
						Optional<String> pdfUrl = convertedPdfUrl(previewRows.get(documentId), fileName);
						if (pdfUrl.isPresent()) {
							downloadUrl = pdfUrl.get();
							downloadFormat = "PDF";
						}
					} catch (RuntimeException e) {
						log.warn("공고 첨부 서명 URL 발급 실패 documentId={} error={}", documentId, e.getClass().getSimpleName());
						reason = "STORAGE_UNAVAILABLE";
					}
				}
			}
			boolean available = downloadUrl != null;
			Number size = (Number) row.get("byte_size");
			attachments.add(new Attachment(documentId, (String) row.get("document_role"), originalName,
				available ? (String) row.get("mime_type") : null, available && size != null ? size.longValue() : null,
				available ? hash : null, NoticeQueryService.originalUrl((String) row.get("source_url")), available,
				downloadUrl, available ? expiresAt : null, reason,
				failureReason(reason, (String) row.get("last_download_error_code")), available ? sameContentAs : null,
				available ? viewStatus(previewRows.get(documentId), originalName) : null,
				available ? downloadFormat : null, available ? originalDownloadUrl : null));
		}
		return new OriginalAccess(noticeId, versionId, detail.originalUrl(), attachments, detail.bidNoticeNumber(),
			detail.currentOrder(), detail.title(), detail.organization());
	}

	/** 변환본 PDF(보기 상태 CONVERSION_READY)의 내려받기 서명 URL. 파일 이름은 원본 이름의 확장자를 .pdf로 바꾼다. */
	private Optional<String> convertedPdfUrl(Preview preview, String fileName) {
		if (preview == null || !"READY".equals(preview.status()) || preview.previewUri() == null) {
			return Optional.empty();
		}
		Optional<String> key = NoticeAttachmentStorageLocation.keyOf(preview.previewUri());
		if (key.isEmpty()) {
			return Optional.empty();
		}
		String disposition = ContentDisposition.attachment().filename(pdfFileName(fileName), StandardCharsets.UTF_8).build()
			.toString();
		try {
			return Optional.of(storage.createSignedReadUrl(StorageArea.NOTICE_ATTACHMENTS, key.get(), DOWNLOAD_URL_TTL,
				disposition).toString());
		} catch (RuntimeException e) {
			log.warn("공고 첨부 변환본 서명 URL 발급 실패 documentId={} error={}", preview.documentId(),
				e.getClass().getSimpleName());
			return Optional.empty();
		}
	}

	/** "1. 입찰공고문.hwp" → "1. 입찰공고문.pdf", 확장자 없는 "표준공고서" → "표준공고서.pdf". */
	static String pdfFileName(String fileName) {
		String base = fileName.replaceFirst("(?i)\\.(hwp|hwpx|docx|doc)$", "");
		return base + ".pdf";
	}

	private String viewStatus(Preview preview, String originalName) {
		NoticeAttachmentViewService.ViewStatus status = views.listViewStatus(preview, originalName);
		return status == null ? null : status.name();
	}

	/**
	 * 내려받지 못한 원인(NTC-004: 링크 없음·URL 오류·다운로드 실패 구분). 다운로드 단계 문제(NOT_DOWNLOADED·DOWNLOAD_FAILED)일 때만
	 * 006 최근 오류 코드로 나누고, 그 밖(내려받을 수 있음·삭제·품질 차단·저장소 문제·아직 시도 전)은 null.
	 *
	 * @return URL_MISSING(원천에 링크 없음)·URL_INVALID(링크 형식 오류·허용 안 된 주소·리다이렉트 과다)·ACCESS_DENIED(401·403)·
	 *         NOT_FOUND(404·410)·DOWNLOAD_ERROR(시간 초과·서버 오류·용량 초과·빈 파일 등) 또는 null
	 */
	static String failureReason(String unavailableReason, String errorCode) {
		if (errorCode == null
			|| !("NOT_DOWNLOADED".equals(unavailableReason) || "DOWNLOAD_FAILED".equals(unavailableReason))) {
			return null;
		}
		return switch (errorCode) {
			case "URL_MISSING" -> "URL_MISSING";
			case "INVALID_URL", "HOST_NOT_ALLOWED", "TOO_MANY_REDIRECTS" -> "URL_INVALID";
			case "ACCESS_DENIED" -> "ACCESS_DENIED";
			case "NOT_FOUND" -> "NOT_FOUND";
			default -> "DOWNLOAD_ERROR";
		};
	}

	/** null이면 내려받을 수 있음. */
	static String unavailableReason(String documentStatus, String downloadStatus, String storageStatus,
		boolean qualityBlocked) {
		if (!"ACTIVE".equals(documentStatus) || "DELETED".equals(storageStatus)) {
			return "DELETED";
		}
		if (qualityBlocked) {
			return "QUALITY_BLOCKED";
		}
		if ("PENDING".equals(downloadStatus)) {
			return "NOT_DOWNLOADED";
		}
		if (!"DOWNLOADED".equals(downloadStatus)) {
			return "DOWNLOAD_FAILED";
		}
		if (!"STORED".equals(storageStatus)) {
			return "STORAGE_UNAVAILABLE";
		}
		return null;
	}

	/**
	 * @param noticeVersionId 첨부가 속한 공개 버전(7.2 currentVersionId)
	 * @param sourceUrl       나라장터 공고 상세 원문 링크(7.2 originalUrl과 같음). 없으면 null
	 * @param bidNoticeNumber 대체 확인 정보(ORG-001): URL이 없거나 열 수 없을 때 나라장터에서 직접 찾을 공고 번호
	 * @param noticeOrder     대체 확인 정보: 현재 차수(원천 bidNtceOrd)
	 * @param title           대체 확인 정보: 공고명
	 * @param organization    대체 확인 정보: 공고 기관(없으면 null)
	 */
	public record OriginalAccess(UUID noticeId, UUID noticeVersionId, String sourceUrl, List<Attachment> attachments,
								 String bidNoticeNumber, String noticeOrder, String title, String organization) {

		public OriginalAccess {
			attachments = List.copyOf(attachments);
		}
	}

	/**
	 * 내려받을 수 없으면 mimeType·byteSize·sha256·downloadUrl·expiresAt·sameContentAs는 null이고 {@code unavailableReason}이 있다.
	 *
	 * @param role              STANDARD_NOTICE(표준 공고서)·SPECIFICATION_ATTACHMENT(규격서 첨부)
	 * @param sourceUrl         나라장터가 준 첨부 링크 원문(http(s)만)
	 * @param unavailableReason NOT_DOWNLOADED·DOWNLOAD_FAILED·DELETED·QUALITY_BLOCKED·STORAGE_UNAVAILABLE
	 * @param failureReason     다운로드 실패 원인(URL_MISSING·URL_INVALID·ACCESS_DENIED·NOT_FOUND·DOWNLOAD_ERROR), 없으면 null
	 * @param sameContentAs     같은 바이트의 다른 첨부(먼저 나온 것) 문서 ID
	 * @param viewStatus        화면 보기 상태({@code GET …/attachments/{documentId}/content}, 기업 문서와 같은 값):
	 *                          ORIGINAL·CONVERSION_PENDING·CONVERSION_PROCESSING·CONVERSION_READY·CONVERSION_FAILED·
	 *                          NOT_SUPPORTED. 아직 보기를 누르지 않아 판별 전이거나 내려받을 수 없으면 null
	 * @param downloadFormat    downloadUrl이 주는 파일(11-16): ORIGINAL(원본) 또는 PDF(HWP·HWPX·DOCX 변환본, 파일 이름 확장자 .pdf).
	 *                          mimeType·byteSize·sha256은 언제나 원본 기준이다. 내려받을 수 없으면 null
	 * @param originalDownloadUrl 원본 파일 내려받기 서명 URL(변환본이 없으면 downloadUrl과 같다). 내려받을 수 없으면 null
	 */
	public record Attachment(UUID documentId, String role, String originalName, String mimeType, Long byteSize,
							 String sha256, String sourceUrl, boolean available, String downloadUrl, Instant expiresAt,
							 String unavailableReason, String failureReason, UUID sameContentAs, String viewStatus,
							 String downloadFormat, String originalDownloadUrl) {
	}
}
