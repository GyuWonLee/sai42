package a509.sai42.company.affiliation;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.idempotency.ClaimResult.Claim;
import a509.sai42.common.idempotency.RequestHasher;
import a509.sai42.common.response.ErrorBody.FieldErrorDetail;
import a509.sai42.company.affiliation.AffiliationEnums.SubmittedDocumentType;
import a509.sai42.company.affiliation.AffiliationVerificationService.StoredDocument;
import a509.sai42.company.document.DocumentFormat;
import a509.sai42.company.document.DocumentFormatDetector;
import a509.sai42.company.document.DocumentRepository;
import a509.sai42.company.document.DocumentRepository.NewFile;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StorageArea;
import a509.sai42.integration.storage.StorageException;

/**
 * 소속 확인 서류 제출(API 명세 6.6). 기업 문서와 같은 업로드 순서(ERD 076)를 따르되 저장 영역은 분리한다.
 * <ol>
 *   <li>서류마다 076 예약(UPLOAD_PENDING)을 커밋한다. 서버가 어디서 멈춰도 예약이 남아 정리 작업이 저장소 파일까지 지운다</li>
 *   <li>트랜잭션 밖에서 제한 영역(서명 URL 금지)에 올린다. 실패하면 503</li>
 *   <li>예약을 STORED로 바꾸고 요청에 이번 회차 서류를 붙인다({@link AffiliationVerificationService#completeSubmission}).
 *       완료하지 못하면 올린 파일을 바로 지운다(076 예약은 정리 작업이 닫는다)</li>
 * </ol>
 * 원본 파일 이름은 저장하지 않는다(저장 키는 무작위).
 */
@Component
public class AffiliationDocumentUpload {

	// 파일당 상한. 두 파일을 한 요청으로 받으므로 요청 전체 상한(spring.servlet.multipart.max-request-size 25MB) 안에 든다
	static final long MAX_FILE_BYTES = 10L * 1024 * 1024;
	// 076 retention_policy_version
	static final String RETENTION_POLICY = "affiliation-document-v1";
	private static final StorageArea AREA = StorageArea.AFFILIATION_DOCUMENTS;
	// 운영자가 브라우저에서 바로 보는 형식만 받는다(변환 불필요)
	private static final Set<DocumentFormat> ALLOWED = Set.of(DocumentFormat.PDF, DocumentFormat.PNG,
		DocumentFormat.JPEG);
	private static final Logger log = LoggerFactory.getLogger(AffiliationDocumentUpload.class);

	private final AffiliationVerificationService verifications;
	private final DocumentRepository files;
	private final FileStorage fileStorage;
	private final TransactionTemplate transactions;

	AffiliationDocumentUpload(AffiliationVerificationService verifications, DocumentRepository files,
		FileStorage fileStorage, TransactionTemplate transactions) {
		this.verifications = verifications;
		this.files = files;
		this.fileStorage = fileStorage;
		this.transactions = transactions;
	}

	/**
	 * 트랜잭션 밖(멱등 실행기 안, 새 키일 때만)에서 부른다. 올리기 전에 상태를 보고, 완료 때 잠근 뒤 다시 본다.
	 *
	 * @throws BusinessException 409·403(받을 수 없는 상태), 503 TEMPORARILY_UNAVAILABLE(저장소 실패, 정리 작업과 겹침)
	 */
	public AffiliationVerificationView submit(Claim claim, UUID userId, UUID verificationId,
		List<Submission> submissions) {
		UUID companyId = verifications.requireSubmittable(userId, verificationId);
		List<Reserved> reserved = submissions.stream().map(Reserved::of).toList();
		transactions.executeWithoutResult(status -> reserved.forEach(item -> files.reserveFile(item.file(),
			RETENTION_POLICY)));
		List<Reserved> stored = new ArrayList<>();
		try {
			for (Reserved item : reserved) {
				fileStorage.store(AREA, item.key(), new ByteArrayInputStream(item.submission().content()),
					item.submission().format().mediaType());
				stored.add(item);
			}
		} catch (StorageException e) {
			log.warn("소속 확인 서류를 저장소에 올리지 못했습니다: verificationId={}", verificationId, e);
			stored.forEach(this::deleteQuietly);
			throw unavailable();
		}
		AffiliationVerificationView view;
		try {
			view = verifications.completeSubmission(claim, userId, companyId, verificationId,
				reserved.stream().map(Reserved::stored).toList());
		} catch (RuntimeException e) {
			// 그사이 철회·대체됐거나 먼저 제출됐다. 민감 서류가 남지 않게 바로 지운다
			stored.forEach(this::deleteQuietly);
			throw e;
		}
		if (view == null) {
			// 정리 작업이 예약을 먼저 가져갔다. 지우지 못한 파일은 정리 작업이 다시 지우게 한다
			stored.stream().filter(item -> !deleteQuietly(item))
				.forEach(item -> files.reopenAbandoned(item.file().id()));
			throw unavailable();
		}
		return view;
	}

	// 실패해도 예외를 던지지 않는다(076 예약이 남아 정리 작업이 다시 지운다)
	private boolean deleteQuietly(Reserved item) {
		try {
			fileStorage.delete(AREA, item.key());
			return true;
		} catch (StorageException e) {
			log.warn("소속 확인 서류를 지우지 못했습니다: fileId={}", item.file().id(), e);
			return false;
		}
	}

	private static BusinessException unavailable() {
		return new BusinessException(CommonErrorCode.TEMPORARILY_UNAVAILABLE,
			"서류를 저장하지 못했습니다. 잠시 후 다시 시도해 주세요.");
	}

	/**
	 * 받은 서류 하나. 내용으로 형식을 판별하고(PDF·PNG·JPG만, 415) 크기를 확인한다(10MB, 413).
	 *
	 * @param sha256            내용 해시(16진수)
	 * @param clientContentType 클라이언트가 보낸 Content-Type(참고용). 없으면 null
	 */
	public record Submission(SubmittedDocumentType documentType, byte[] content, String sha256,
							 DocumentFormat format, String clientContentType) {

		/**
		 * @param field 요청 part 이름(오류 표시용)
		 */
		public static Submission from(MultipartFile file, SubmittedDocumentType documentType, String field)
			throws IOException {
			if (file.isEmpty()) {
				throw new BusinessException(CommonErrorCode.VALIDATION_ERROR,
					CommonErrorCode.VALIDATION_ERROR.message(), List.of(new FieldErrorDetail(field, "빈 파일입니다.")));
			}
			if (file.getSize() > MAX_FILE_BYTES) {
				throw new BusinessException(CommonErrorCode.FILE_SIZE_EXCEEDED, "서류는 파일마다 10MB 이하여야 합니다.");
			}
			byte[] content = file.getBytes();
			return new Submission(documentType, content, RequestHasher.sha256(content), detect(content),
				file.getContentType());
		}

		long byteSize() {
			return content.length;
		}

		private static DocumentFormat detect(byte[] content) {
			DocumentFormat format;
			try {
				format = DocumentFormatDetector.detect(content);
			} catch (BusinessException e) {
				throw unsupported();
			}
			if (!ALLOWED.contains(format)) {
				throw unsupported();
			}
			return format;
		}

		private static BusinessException unsupported() {
			return new BusinessException(CommonErrorCode.FILE_TYPE_NOT_SUPPORTED,
				"소속 확인 서류는 PDF, PNG, JPG 파일만 제출할 수 있습니다.");
		}
	}

	// 076 예약과 저장 키
	private record Reserved(Submission submission, NewFile file, String key) {

		static Reserved of(Submission submission) {
			String key = FileStorage.newKey(AREA, submission.format().extension());
			return new Reserved(submission, new NewFile(IdGenerator.newId(), AREA.prefix() + "/" + key,
				submission.sha256(), submission.byteSize(), submission.clientContentType(), submission.format()), key);
		}

		StoredDocument stored() {
			return new StoredDocument(file.id(), submission.documentType(), submission.sha256(), submission.format(),
				submission.byteSize());
		}
	}
}
