package a509.sai42.company.document;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import com.fasterxml.jackson.annotation.JsonUnwrapped;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.idempotency.ClaimResult.Claim;
import a509.sai42.common.idempotency.IdempotencyService;
import a509.sai42.common.idempotency.RequestHasher;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.company.document.DocumentQueryService.DocumentView;
import a509.sai42.company.document.DocumentRepository.FileState;
import a509.sai42.company.document.DocumentRepository.NewDocument;
import a509.sai42.company.document.DocumentRepository.NewFile;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StorageArea;
import a509.sai42.integration.storage.StorageException;

/**
 * 기업 문서 업로드(API 명세 6.12, DOC-001). `company`·`notice` 공통 업로드 규칙(ERD 076)을 따른다.
 * <ol>
 *   <li>076 예약(UPLOAD_PENDING)을 커밋한다(저장 키를 남김)</li>
 *   <li>트랜잭션 밖에서 저장소에 올린다. 실패하면 503(예약은 정리 작업이 지운다)</li>
 *   <li>예약을 조건부로 STORED로 바꾸고 075 문서와 멱등 완료를 같은 트랜잭션에 남긴다. 정리 작업이 먼저 가져갔으면
 *       올린 객체를 지우고 503</li>
 * </ol>
 * 첨부만으로는 프로필·추천이 바뀌지 않아 재분석 요청은 만들지 않는다. AI 처리는 백그라운드 작업으로 시작하고,
 * 진행은 목록·상세의 processing으로 본다.
 */
@Service
public class DocumentUploadService {

	static final String RESOURCE_TYPE = "COMPANY_DOCUMENT";
	private static final Logger log = LoggerFactory.getLogger(DocumentUploadService.class);
	private static final StorageArea AREA = StorageArea.COMPANY_DOCUMENTS;
	private static final List<String> PREEMPTED = List.of("DELETE_PENDING", "DELETE_FAILED", "DELETED");

	private final MembershipQueryService memberships;
	private final DocumentRepository documents;
	private final DocumentQueryService queries;
	private final FileStorage fileStorage;
	private final IdempotencyService idempotency;
	private final TransactionTemplate transactions;
	private final Clock clock;
	private final CompanyRepository companies;
	private final DocumentPreviewRepository previews;

	DocumentUploadService(MembershipQueryService memberships, DocumentRepository documents,
		DocumentQueryService queries, FileStorage fileStorage, IdempotencyService idempotency,
		TransactionTemplate transactions, Clock clock, CompanyRepository companies,
		DocumentPreviewRepository previews) {
		this.memberships = memberships;
		this.documents = documents;
		this.queries = queries;
		this.fileStorage = fileStorage;
		this.idempotency = idempotency;
		this.transactions = transactions;
		this.clock = clock;
		this.companies = companies;
		this.previews = previews;
	}

	/**
	 * 업로드 진입 직후 권한 확인. 파일을 읽고 판별하거나 멱등 키를 선점하기 전에 연결 회원이 아니면 막는다.
	 *
	 * @throws BusinessException 403(관리자 후보·가입 승인 대기·다른 기업)
	 */
	public void requireUploader(UUID userId, UUID companyId) {
		memberships.requireConnectedMember(userId, companyId);
	}

	/**
	 * 트랜잭션 밖(멱등 실행기 안)에서 부른다. 권한은 진입 때({@link #requireUploader}) 확인했고 완료 때 다시 확인한다.
	 *
	 * @throws BusinessException 403(그사이 연결이 끊김), 503 TEMPORARILY_UNAVAILABLE(저장소 실패, 정리 작업과 겹침)
	 */
	public UploadedDocument upload(Claim claim, UUID userId, UUID companyId, Upload upload) {
		UUID fileId = IdGenerator.newId();
		String key = FileStorage.newKey(AREA, upload.format().extension());
		transactions.executeWithoutResult(status -> documents.reserveFile(new NewFile(fileId,
			AREA.prefix() + "/" + key, upload.sha256(), upload.content().length, upload.clientContentType(),
			upload.format())));
		try {
			fileStorage.store(AREA, key, new ByteArrayInputStream(upload.content()), upload.format().mediaType());
		} catch (StorageException e) {
			log.warn("기업 문서를 저장소에 올리지 못했습니다: fileId={}", fileId, e);
			throw unavailable();
		}
		UUID documentId;
		try {
			documentId = transactions.execute(status -> complete(claim, userId, companyId, fileId, upload));
		} catch (RuntimeException e) {
			// 연결이 끊기는 등 완료하지 못했다. 기업 자료가 정리 전까지 남지 않게 바로 지운다(예약 행은 정리 작업이 맡는다)
			deleteQuietly(fileId, key);
			throw e;
		}
		if (documentId == null) {
			// 정리 작업이 예약을 먼저 가져갔다. 올린 객체를 지우고 다시 시도하게 한다
			if (!deleteQuietly(fileId, key)) {
				transactions.executeWithoutResult(status -> documents.reopenAbandoned(fileId));
			}
			throw unavailable();
		}
		return replay(userId, companyId, documentId);
	}

	/**
	 * 같은 멱등 키 재요청(업로드 응답도 같은 모양). 저장된 문서를 현재 권한으로 다시 읽는다.
	 */
	public UploadedDocument replay(UUID userId, UUID companyId, UUID documentId) {
		return new UploadedDocument(queries.get(userId, companyId, documentId), null);
	}

	/**
	 * @return 완료한 문서 ID. 정리 작업이 먼저 가져갔으면 null
	 */
	private UUID complete(Claim claim, UUID userId, UUID companyId, UUID fileId, Upload upload) {
		// 업로드하는 동안 연결이 끊겼을 수 있어 다시 확인한다. 기업 행을 잠가 내보내기·탈퇴와 겹치지 않게 한다
		companies.findByIdForUpdate(companyId).orElseThrow();
		memberships.requireConnectedMember(userId, companyId);
		if (documents.markStored(fileId)) {
			UUID documentId = IdGenerator.newId();
			documents.insertDocument(new NewDocument(documentId, companyId, userId, fileId, upload.documentType(),
				upload.originalName(), upload.displayName(), clock.instant().truncatedTo(ChronoUnit.MICROS)));
			if (upload.format().needsPreview()) {
				// 브라우저가 바로 못 보여주는 형식(HWPX·DOCX·HWP)은 원본 보기용 PDF 변환 대기로 넣는다(157)
				previews.enqueue(documentId);
			}
			idempotency.complete(claim, RESOURCE_TYPE, documentId, 202);
			return documentId;
		}
		FileState state = documents.fileState(fileId)
			.orElseThrow(() -> new IllegalStateException("업로드 예약이 없습니다: " + fileId));
		if ("STORED".equals(state.storageStatus()) && state.documentId() != null) {
			// 이미 완료됐다(중복 완료). 객체를 유지한다
			idempotency.complete(claim, RESOURCE_TYPE, state.documentId(), 202);
			return state.documentId();
		}
		if (PREEMPTED.contains(state.storageStatus())) {
			return null;
		}
		throw new IllegalStateException("업로드 예약 상태를 알 수 없습니다: " + fileId + " " + state.storageStatus());
	}

	// 실패해도 예외를 던지지 않는다(정리 작업이 다시 지운다)
	private boolean deleteQuietly(UUID fileId, String key) {
		try {
			fileStorage.delete(AREA, key);
			return true;
		} catch (StorageException e) {
			log.warn("업로드한 기업 문서를 지우지 못했습니다: fileId={}", fileId, e);
			return false;
		}
	}

	private static BusinessException unavailable() {
		return new BusinessException(CommonErrorCode.TEMPORARILY_UNAVAILABLE,
			"파일을 저장하지 못했습니다. 잠시 후 다시 시도해 주세요.");
	}

	/**
	 * @param sha256            내용 해시(16진수)
	 * @param format            서버가 내용으로 판별한 형식
	 * @param originalName      정리한 원본 이름
	 * @param displayName       정리한 표시 이름. 없으면 null
	 * @param clientContentType 클라이언트가 보낸 Content-Type(참고용). 없으면 null
	 */
	public record Upload(byte[] content, String sha256, DocumentFormat format, DocumentType documentType,
						 String originalName, String displayName, String clientContentType) {

		/**
		 * 내용으로 형식을 판별하고(415) 해시를 계산하며 이름을 정리한다.
		 */
		public static Upload from(MultipartFile file, DocumentType documentType, String displayName)
			throws IOException {
			byte[] content = file.getBytes();
			return new Upload(content, RequestHasher.sha256(content), DocumentFormatDetector.detect(content, true),
				documentType, DocumentNames.original(file.getOriginalFilename()), DocumentNames.display(displayName),
				file.getContentType());
		}
	}

	/**
	 * 업로드 응답(202). 문서 정보는 목록·상세와 같다. 맨 위 processingJobId는 이전 응답과의 호환용이라 항상 null이다
	 * (처리 시도 ID는 processing.processingJobId).
	 */
	public record UploadedDocument(@JsonUnwrapped DocumentView document, UUID processingJobId) {
	}
}
