package a509.sai42.company.document;

import java.io.InputStream;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.annotation.JsonUnwrapped;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.response.CursorCodec;
import a509.sai42.common.response.CursorPage;
import a509.sai42.company.api.CompanyAccess;
import a509.sai42.company.api.CompanyDocumentValidityQueryService;
import a509.sai42.company.api.DocumentValidity;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.company.document.DocumentRepository.LatestRun;
import a509.sai42.company.document.DocumentRepository.Position;
import a509.sai42.company.document.DocumentRepository.Row;
import a509.sai42.company.profile.supplement.DocumentReviewSupplements;
import a509.sai42.company.profile.supplement.DocumentReviewSupplements.DocumentItems;
import a509.sai42.integration.preview.PdfPreviewConverter;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StorageArea;
import a509.sai42.integration.storage.StoredObjectNotFoundException;
import tools.jackson.databind.json.JsonMapper;

/**
 * 자료 보관함 목록·상세·원본 보기(API 명세 6.12·6.12A, DOC-001~003). 기업 연결 사용자(일반 회원·관리자)가 같은 기업 문서를 모두 본다.
 * 상세에는 AI 처리로 뽑은 값 후보 목록을 더한다(확인은 6.13).
 */
@Service
public class DocumentQueryService {

	private static final Logger log = LoggerFactory.getLogger(DocumentQueryService.class);
	private static final String STORED = "STORED";
	// 유효기간 표시 기준 날짜(오늘)의 시간대
	private static final ZoneId KST = ZoneId.of("Asia/Seoul");

	private final MembershipQueryService memberships;
	private final DocumentRepository documents;
	private final ObjectProvider<PdfPreviewConverter> converters;
	private final HwpNativePreview hwpPreview;
	private final FileStorage fileStorage;
	private final JsonMapper jsonMapper;
	private final CompanyDocumentValidityQueryService validities;
	private final DocumentReviewSupplements reviewSupplements;
	private final Clock clock;

	DocumentQueryService(MembershipQueryService memberships, DocumentRepository documents,
		ObjectProvider<PdfPreviewConverter> converters, HwpNativePreview hwpPreview, FileStorage fileStorage,
		JsonMapper jsonMapper, CompanyDocumentValidityQueryService validities, DocumentReviewSupplements reviewSupplements,
		Clock clock) {
		this.reviewSupplements = reviewSupplements;
		this.memberships = memberships;
		this.documents = documents;
		this.converters = converters;
		this.hwpPreview = hwpPreview;
		this.fileStorage = fileStorage;
		this.jsonMapper = jsonMapper;
		this.validities = validities;
		this.clock = clock;
	}

	/**
	 * 최신 업로드순 한 페이지. 삭제된 문서는 빠진다.
	 *
	 * @param documentType 종류 필터. 없으면 null
	 * @param keyword      표시 이름·원본 이름 검색어. 없거나 공백이면 전체
	 * @param cursor       이전 페이지의 nextCursor. 첫 페이지면 null
	 * @param size         1~100
	 */
	@Transactional(readOnly = true)
	public CursorPage<DocumentView> list(UUID userId, UUID companyId, DocumentType documentType, String keyword,
		String cursor, int size) {
		CompanyAccess access = memberships.requireConnectedMember(userId, companyId);
		String search = keyword == null || keyword.isBlank() ? null : keyword.strip();
		List<Row> fetched = documents.find(companyId, documentType, search, decodeCursor(cursor), size + 1);
		boolean hasNext = fetched.size() > size;
		List<Row> page = hasNext ? fetched.subList(0, size) : fetched;
		List<UUID> ids = page.stream().map(Row::id).toList();
		Map<UUID, DocumentValidity> confirmed = validities(companyId, ids);
		Map<UUID, DocumentItems> applied = reviewSupplements.appliedByDocument(companyId, ids);
		LocalDate today = today();
		return new CursorPage<>(page.stream().map(row -> view(row, access,
				confirmed.getOrDefault(row.id(), none(row.id())), applied.get(row.id()), today)).toList(),
			hasNext ? encodeCursor(page.getLast().position()) : null, hasNext);
	}

	/**
	 * @throws BusinessException 404 RESOURCE_NOT_FOUND. 없거나 삭제된 문서, 다른 기업 문서
	 */
	@Transactional(readOnly = true)
	public DocumentView get(UUID userId, UUID companyId, UUID documentId) {
		CompanyAccess access = memberships.requireConnectedMember(userId, companyId);
		Row row = find(companyId, documentId);
		return view(row, access, validity(companyId, row.id()), reviewSupplements.applied(companyId, row.id()),
			today());
	}

	/**
	 * 상세(6.12-1). 목록 행과 같은 문서 정보에 최신 처리 시도가 성공했으면 값 후보 목록(extraction)을 더한다.
	 *
	 * @throws BusinessException 404 RESOURCE_NOT_FOUND. 없거나 삭제된 문서, 다른 기업 문서
	 */
	@Transactional(readOnly = true)
	public DocumentDetail detail(UUID userId, UUID companyId, UUID documentId) {
		CompanyAccess access = memberships.requireConnectedMember(userId, companyId);
		Row row = find(companyId, documentId);
		DocumentValidity confirmed = validity(companyId, row.id());
		LocalDate today = today();
		DocumentView view = view(row, access, confirmed, reviewSupplements.applied(companyId, row.id()), today);
		List<DocumentValidityView.Certification> validity = DocumentValidityView.Certification.of(
			confirmed.certifications(), today);
		LatestRun run = row.latestRun();
		if (run == null || !"SUCCEEDED".equals(run.runStatus())) {
			return new DocumentDetail(view, validity, null);
		}
		return new DocumentDetail(view, validity, DocumentExtractionView.of(run.runId(), run.confirmationStatus(),
			documents.candidateRows(run.runId()), jsonMapper));
	}

	// 회원이 확인한 인증 값과 관리자 변경 재확인 보류 여부(6.12D). 결과에 없는 문서는 값 없음·보류 없음
	private Map<UUID, DocumentValidity> validities(UUID companyId, List<UUID> documentIds) {
		return validities.findConfirmed(companyId, documentIds).stream()
			.collect(Collectors.toMap(DocumentValidity::documentId, Function.identity()));
	}

	private DocumentValidity validity(UUID companyId, UUID documentId) {
		return validities(companyId, List.of(documentId)).getOrDefault(documentId, none(documentId));
	}

	private static DocumentValidity none(UUID documentId) {
		return new DocumentValidity(documentId, List.of());
	}

	private LocalDate today() {
		return LocalDate.now(clock.withZone(KST));
	}

	/**
	 * 원본 보기(6.12A). PDF·이미지는 원본, HWPX·DOCX는 저장해 둔 변환본 PDF(157)를 연다. 스트림은 호출자가 닫는다.
	 * 보기 요청이 변환을 시작하지는 않는다(업로드 때 변환 대기로 넣는다).
	 * 스트림은 이 읽기 트랜잭션이 끝난 뒤 컨트롤러가 응답에 쓴다. 저장소(로컬 파일·S3) 스트림이 DB 트랜잭션·연결과
	 * 무관하다는 전제다. DB에 묶인 저장소로 바꾸면 내용을 트랜잭션 안에서 다 읽거나 트랜잭션 밖에서 열어야 한다.
	 *
	 * @throws BusinessException 409 DOCUMENT_VIEW_NOT_AVAILABLE(details.viewStatus), 404 RESOURCE_NOT_FOUND(없는·삭제된·
	 *                           다른 기업 문서, 저장이 끝나지 않았거나 저장소에 파일이 없음)
	 */
	@Transactional(readOnly = true)
	public DocumentContent openContent(UUID userId, UUID companyId, UUID documentId) {
		memberships.requireConnectedMember(userId, companyId);
		Row row = find(companyId, documentId);
		String prefix = StorageArea.COMPANY_DOCUMENTS.prefix() + "/";
		if (!STORED.equals(row.storageStatus()) || row.storageUri() == null || !row.storageUri().startsWith(prefix)) {
			throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);
		}
		String name = row.displayName() == null ? row.originalName() : row.displayName();
		DocumentViewStatus status = viewStatus(row);
		if (status == DocumentViewStatus.ORIGINAL) {
			return new DocumentContent(open(row.storageUri(), documentId), row.format().mediaType(), name);
		}
		if (status == DocumentViewStatus.CONVERSION_READY) {
			return new DocumentContent(open(row.preview().storageUri(), documentId), DocumentFormat.PDF.mediaType(),
				name + ".pdf", true);
		}
		throw new BusinessException(DocumentErrorCode.DOCUMENT_VIEW_NOT_AVAILABLE,
			DocumentErrorCode.DOCUMENT_VIEW_NOT_AVAILABLE.message(), List.of(), Map.of("viewStatus", status.name()));
	}

	private InputStream open(String storageUri, UUID documentId) {
		try {
			return fileStorage.open(StorageArea.COMPANY_DOCUMENTS,
				storageUri.substring(StorageArea.COMPANY_DOCUMENTS.prefix().length() + 1));
		} catch (StoredObjectNotFoundException e) {
			// DB는 저장 완료인데 저장소에 파일이 없다(정합성 문제). 사용자에게는 없는 문서로 보인다
			log.error("기업 문서 파일이 저장소에 없습니다: documentId={}", documentId, e);
			throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);
		}
	}

	private Row find(UUID companyId, UUID documentId) {
		return documents.findOne(companyId, documentId)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
	}

	private DocumentView view(Row row, CompanyAccess access, DocumentValidity confirmed, DocumentItems applied,
		LocalDate today) {
		DocumentValidityView.Summary validity = DocumentValidityView.Summary.of(confirmed.certifications(), today);
		boolean mine = row.uploaderId().equals(access.userId());
		return new DocumentView(row.id(), row.displayName() == null ? row.originalName() : row.displayName(),
			row.originalName(), row.documentType(), row.format(), row.byteSize(), row.documentStatus(),
			row.latestRun() == null ? null : row.latestRun().confirmationStatus(), new Uploader(row.uploaderName()),
			mine, true, row.uploadedAt(), new View(viewStatus(row)),
			DocumentProcessingView.of(row.documentType(), row.latestRun()), validity.validity(),
			validity.validUntil(), confirmed.adminChangeReviewPending(), AppliedItem.of(applied), applied.editedCount());
	}

	// PDF·이미지는 원본, HWPX·DOCX·HWP는 변환 상태(157). 변환본이 있으면 변환 경로를 꺼도 보여 주고, 없는데 그 형식의 변환 경로가
	// 꺼져 있으면 미지원. HWPX·DOCX는 PDF 변환기, HWP는 AI SDK 변환(AI 연결 설정 여부만 본다. Windows 워커가 꺼져 있으면 대기로 남는다)
	DocumentViewStatus viewStatus(Row row) {
		if (row.format() == null) {
			return DocumentViewStatus.NOT_SUPPORTED;
		}
		if (row.format().viewable()) {
			return DocumentViewStatus.ORIGINAL;
		}
		String status = row.preview() == null ? null : row.preview().status();
		if ("READY".equals(status)) {
			return DocumentViewStatus.CONVERSION_READY;
		}
		if (!conversionAvailable(row.format())) {
			return DocumentViewStatus.NOT_SUPPORTED;
		}
		return switch (status == null ? "PENDING" : status) {
			case "PROCESSING" -> DocumentViewStatus.CONVERSION_PROCESSING;
			case "FAILED" -> DocumentViewStatus.CONVERSION_FAILED;
			default -> DocumentViewStatus.CONVERSION_PENDING;
		};
	}

	private boolean conversionAvailable(DocumentFormat format) {
		return format == DocumentFormat.HWP ? hwpPreview.available() : converters.getIfAvailable() != null;
	}

	// 커서는 마지막 문서의 업로드 시각과 ID(정렬 키)다
	private static String encodeCursor(Position position) {
		return CursorCodec.encode(position.uploadedAt(), position.id());
	}

	private static Position decodeCursor(String cursor) {
		return CursorCodec.decode(cursor, 2, parts -> new Position(Instant.parse(parts[0]), UUID.fromString(parts[1])));
	}

	/**
	 * 문서 한 건(목록·상세 공통).
	 *
	 * @param displayName        표시 이름. 정하지 않았으면 원본 이름
	 * @param fileFormat         서버가 내용으로 판별한 형식. 파일이 아직 없으면 null
	 * @param confirmationStatus 최신 처리 시도의 후보 확인 상태(PENDING·PARTIALLY_CONFIRMED·CONFIRMED). 처리 전이면 null
	 * @param uploadedByMe       요청한 회원이 올린 문서면 true
	 * @param canManage          삭제·다시 처리 버튼을 보일지. 기업 연결 회원이면 누구나 할 수 있어 항상 true(호환용)
	 * @param processing         AI 처리 상태·사유·다음 행동
	 * @param validity           회원이 확인한 인증 유효기간 기준 상태(오늘 기준). 인증이 여러 개면 가장 빨리 끝나는 것
	 * @param validUntil         그 유효기간 마지막 날. 값이 없으면 null(validity UNKNOWN)
	 * @param adminChangeReviewPending 관리자 이의제기 인정 뒤 새 관리자의 재확인을 기다리는 문서(6.18A). 보류 중인 인증은
	 *                                 validity·certifications에서 빠진다
	 * @param appliedItems       이 문서 확인값으로 지금 프로필에 들어가 있는 항목(삭제 영향 removedProfileItems와 같은 기준).
	 *                           확인 전이면 빈 목록
	 * @param editedItemCount    이 문서에서 나왔지만 회원이 고친 항목 수(삭제 영향 keptEditedItemCount와 같은 기준)
	 */
	public record DocumentView(UUID documentId, String displayName, String originalName, DocumentType documentType,
							   DocumentFormat fileFormat, Long byteSize, String documentStatus,
							   String confirmationStatus, Uploader uploadedBy, boolean uploadedByMe, boolean canManage,
							   Instant uploadedAt, View view, DocumentProcessingView processing,
							   DocumentValidityView.Status validity, LocalDate validUntil,
							   boolean adminChangeReviewPending, List<AppliedItem> appliedItems,
							   int editedItemCount) {
	}

	/**
	 * 문서 상세: 목록 행과 같은 필드 + 인증별 유효기간 + 값 후보 목록.
	 *
	 * @param certifications 회원이 확인한 인증별 유효기간(없으면 빈 목록)
	 * @param extraction     최신 처리 시도가 성공했을 때만. 처리 중·실패·미지원이면 null
	 */
	public record DocumentDetail(@JsonUnwrapped DocumentView document,
								 List<DocumentValidityView.Certification> certifications,
								 DocumentExtractionView extraction) {
	}

	/**
	 * @param name 올린 회원 이름(탈퇴 회원은 "탈퇴한 회원")
	 */
	public record Uploader(String name) {
	}

	public record View(DocumentViewStatus status, String warning) {
		View(DocumentViewStatus status) {
			this(status, status.name().startsWith("CONVERSION_")
				? "변환 미리보기는 표·기호·쪽 나눔이 원문과 다를 수 있습니다. 중요한 내용은 원본과 확인하세요." : null);
		}
	}

	/**
	 * @param stream    원본 내용. 호출한 쪽이 닫는다
	 * @param mediaType 서버가 판별한 형식의 Content-Type
	 * @param fileName  표시 이름(없으면 원본 이름)
	 */
	public record DocumentContent(InputStream stream, String mediaType, String fileName, boolean converted) {
		public DocumentContent(InputStream stream, String mediaType, String fileName) {
			this(stream, mediaType, fileName, false);
		}
	}
}
