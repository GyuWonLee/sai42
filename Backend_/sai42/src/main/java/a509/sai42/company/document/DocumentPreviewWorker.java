package a509.sai42.company.document;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.idempotency.RequestHasher;
import a509.sai42.company.document.DocumentPreviewRepository.ClaimedPreview;
import a509.sai42.company.document.DocumentRepository.NewFile;
import a509.sai42.integration.preview.PdfPreviewConverter;
import a509.sai42.integration.preview.PreviewResult;
import a509.sai42.integration.preview.PreviewResult.Outcome;
import a509.sai42.integration.preview.PreviewSourceFormat;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StorageArea;
import a509.sai42.integration.storage.StorageException;
import a509.sai42.integration.storage.StoredObjectNotFoundException;

/**
 * 업로드된 HWPX·DOCX를 원본 보기용 PDF로 바꿔 저장하는 백그라운드 작업(API 6.12A, ERD 157). 주기마다 한 건만 다룬다.
 * <ol>
 *   <li>정리(트랜잭션): 선점이 만료된 진행 중 행 중 시도 상한에 닿은 것은 변환 없이 FAILED(CONVERSION_INTERRUPTED)</li>
 *   <li>선점(트랜잭션): 차례가 된 대기 한 건(시도 상한 미만)을 PROCESSING으로 두고 시도 수를 센다</li>
 *   <li>트랜잭션 밖: 원본을 열어 공용 변환 부품({@link PdfPreviewConverter})으로 바꾼다</li>
 *   <li>성공: 076 예약 → 저장소 업로드 → 선점·문서 확인과 함께 READY + 파일 STORED. 그사이 문서가 지워졌거나 선점을 잃었으면
 *       올린 파일을 바로 지운다(예약 행은 파일 정리 작업이 거둔다)</li>
 *   <li>실패: 다시 해도 안 되면 FAILED, 다시 하면 될 수 있으면 maxAttempts번까지 PENDING, 변환기 설정 오류·자리 없음은
 *       횟수를 세지 않고 미룬다</li>
 * </ol>
 * 변환이 꺼져 있어 부품 빈이 없거나, 변환기 설치·설정 오류로 부품이 쉬는 중이면({@link PdfPreviewConverter#ready()} false)
 * 아무것도 하지 않는다(대기는 쌓이고 다시 돌면 이어서 한다).
 */
@Component
@EnableConfigurationProperties(DocumentPreviewProperties.class)
class DocumentPreviewWorker {

	static final String PERMANENT = "CONVERSION_PERMANENT";
	static final String RETRYABLE = "CONVERSION_RETRYABLE";
	static final String SETUP = "CONVERTER_SETUP";
	static final String BUSY = "CONVERTER_BUSY";
	static final String SOURCE_MISSING = "SOURCE_MISSING";
	static final String STORAGE_FAILED = "STORAGE_FAILED";
	static final String INTERRUPTED = "CONVERSION_INTERRUPTED";

	private static final Logger log = LoggerFactory.getLogger(DocumentPreviewWorker.class);
	private static final StorageArea AREA = StorageArea.COMPANY_DOCUMENTS;

	private final ObjectProvider<PdfPreviewConverter> converters;
	private final DocumentPreviewRepository previews;
	private final DocumentRepository documents;
	private final FileStorage fileStorage;
	private final TransactionTemplate transactions;
	private final DocumentPreviewProperties properties;
	private final Clock clock;
	private final HwpNativePreview hwpPreview;

	DocumentPreviewWorker(ObjectProvider<PdfPreviewConverter> converters, HwpNativePreview hwpPreview,
		DocumentPreviewRepository previews, DocumentRepository documents, FileStorage fileStorage,
		TransactionTemplate transactions, DocumentPreviewProperties properties, Clock clock) {
		this.converters = converters;
		this.hwpPreview = hwpPreview;
		this.previews = previews;
		this.documents = documents;
		this.fileStorage = fileStorage;
		this.transactions = transactions;
		this.properties = properties;
		this.clock = clock;
	}

	@Scheduled(fixedDelayString = "${sai42.document.preview.company.interval:5s}")
	void run() {
		try {
			runOnce();
		} catch (RuntimeException e) {
			log.warn("기업 문서 PDF 변환 작업 실패(다음 주기에 다시 시도) cause={}", e.getClass().getSimpleName());
		}
	}

	/**
	 * 한 건을 다룬다. 테스트도 이 메서드로 부른다.
	 *
	 * @return 다룬 건이 있으면 true
	 */
	boolean runOnce() {
		PdfPreviewConverter converter = converters.getIfAvailable();
		boolean hwpAvailable = hwpPreview.available();
		if (converter == null && !hwpAvailable) {
			return false;
		}
		Instant now = now();
		// 시도 중 작업이 거듭 중단돼 상한에 닿은 진행 중 행은 다시 변환하지 않고 실패로 끝낸다(화면에 진행 중으로 남지 않게)
		Integer interrupted = transactions.execute(status ->
			previews.failInterrupted(now, properties.maxAttempts(), INTERRUPTED));
		if (interrupted != null && interrupted > 0) {
			log.warn("시도 중 작업이 거듭 중단된 PDF 변환 {}건을 실패로 끝냈습니다", interrupted);
		}
		boolean converterReady = converter != null && converter.ready();
		if (!converterReady && !hwpAvailable) {
			// 설정 오류로 쉬는 중이면 선점하지 않는다(대기 그대로, 원본도 받지 않음)
			return false;
		}
		// PDF 변환기가 없거나 쉬면 AI SDK 경로(HWP)만 선점한다
		Optional<ClaimedPreview> claimed = transactions.execute(status -> converterReady
			? previews.claimDue(now, now.plus(properties.lease()), properties.maxAttempts())
			: previews.claimHwpDue(now, now.plus(properties.lease()), properties.maxAttempts()));
		if (claimed == null || claimed.isEmpty()) {
			return false;
		}
		convert(converter, claimed.get());
		return true;
	}

	private void convert(PdfPreviewConverter converter, ClaimedPreview preview) {
		if (preview.format() == DocumentFormat.HWP) {
			// 변환기가 쉬는 중이면 HWP도 AI SDK PDF만 쓴다
			convertHwp(preview, converter != null && converter.ready() ? converter : null);
			return;
		}
		PreviewSourceFormat format = preview.format().previewSource();
		if (format == null) {
			// 대기는 HWPX·DOCX·HWP만 넣는다. 들어왔다면 바꿀 수 없는 형식이다
			release(preview, Outcome.PERMANENT, PERMANENT);
			return;
		}
		try (InputStream source = fileStorage.open(AREA, key(preview.storageUri()));
			 PreviewResult result = converter.convert(source, format)) {
			if (result.outcome() == Outcome.OK) {
				store(preview, result.pdf());
			} else {
				release(preview, result.outcome(), errorCode(result.outcome()));
			}
		} catch (StoredObjectNotFoundException e) {
			log.error("변환할 기업 문서 원본이 저장소에 없습니다: documentId={}", preview.documentId());
			release(preview, Outcome.PERMANENT, SOURCE_MISSING);
		} catch (StorageException | IOException e) {
			log.warn("기업 문서 원본을 읽지 못했습니다: documentId={} cause={}", preview.documentId(),
				e.getClass().getSimpleName());
			release(preview, Outcome.RETRYABLE, STORAGE_FAILED);
		}
	}

	// HWP는 AI가 보관한 HWPX를 변환기로 바꾸거나(스위치 켜짐) AI SDK가 만든 PDF를 받아 같은 방식으로 저장한다
	// (AI 연결이 없으면 SETUP으로 미룬다)
	private void convertHwp(ClaimedPreview preview, PdfPreviewConverter converter) {
		try (PreviewResult result = hwpPreview.fetch(preview, converter)) {
			if (result.outcome() == Outcome.OK) {
				store(preview, result.pdf());
			} else {
				release(preview, result.outcome(), errorCode(result.outcome()));
			}
		} catch (IOException e) {
			release(preview, Outcome.RETRYABLE, STORAGE_FAILED);
		}
	}

	private void store(ClaimedPreview preview, Path pdf) throws IOException {
		UUID fileId = IdGenerator.newId();
		String key = FileStorage.newKey(AREA, "pdf");
		String sha256;
		try (InputStream in = Files.newInputStream(pdf)) {
			sha256 = RequestHasher.sha256(in);
		}
		long size = Files.size(pdf);
		// 076 예약(UPLOAD_PENDING)을 먼저 커밋한다(남으면 파일 정리 작업이 지운다)
		transactions.executeWithoutResult(status -> documents.reserveFile(new NewFile(fileId,
			AREA.prefix() + "/" + key, sha256, size, DocumentFormat.PDF.mediaType(), DocumentFormat.PDF),
			DocumentPreviewRepository.RETENTION_POLICY));
		try (InputStream in = Files.newInputStream(pdf)) {
			fileStorage.store(AREA, key, in, "application/pdf");
		} catch (StorageException e) {
			log.warn("변환한 PDF를 저장소에 올리지 못했습니다: documentId={}", preview.documentId(), e);
			release(preview, Outcome.RETRYABLE, STORAGE_FAILED);
			return;
		}
		Boolean completed = transactions.execute(status -> {
			if (!previews.complete(preview, fileId)) {
				return false;
			}
			if (!documents.markStored(fileId)) {
				// 파일 정리 작업이 예약을 먼저 가져갔다. READY를 되돌리고 선점이 만료되면 다시 한다
				status.setRollbackOnly();
				return false;
			}
			return true;
		});
		if (!Boolean.TRUE.equals(completed)) {
			log.info("기업 문서가 지워졌거나 선점을 잃어 변환본을 저장하지 않았습니다: documentId={}", preview.documentId());
			deleteQuietly(key);
		}
	}

	private void release(ClaimedPreview preview, Outcome outcome, String errorCode) {
		Instant now = now();
		boolean written = Boolean.TRUE.equals(transactions.execute(status -> switch (outcome) {
			case PERMANENT -> previews.release(preview, "FAILED", false, now, errorCode);
			case RETRYABLE -> preview.attempts() < properties.maxAttempts()
				? previews.release(preview, "PENDING", false, properties.retryAt(now, preview.attempts()), errorCode)
				: previews.release(preview, "FAILED", false, now, errorCode);
			// 횟수를 세지 않고 미룬다
			case SETUP, BUSY -> previews.release(preview, "PENDING", true, now.plus(properties.busyRetry()), errorCode);
			case OK -> throw new IllegalArgumentException("성공은 실패 기록 대상이 아닙니다");
		}));
		if (!written) {
			log.info("기업 문서 PDF 변환 선점을 잃어 결과를 기록하지 않았습니다: documentId={}", preview.documentId());
		}
	}

	private static String errorCode(Outcome outcome) {
		return switch (outcome) {
			case PERMANENT -> PERMANENT;
			case SETUP -> SETUP;
			case BUSY -> BUSY;
			default -> RETRYABLE;
		};
	}

	// 실패해도 예외를 던지지 않는다(예약 행이 남아 파일 정리 작업이 다시 지운다)
	private void deleteQuietly(String key) {
		try {
			fileStorage.delete(AREA, key);
		} catch (StorageException e) {
			log.warn("저장하지 않은 변환본 PDF를 지우지 못했습니다(파일 정리 작업이 다시 시도) key={}", key);
		}
	}

	private static String key(String storageUri) {
		return storageUri.substring(AREA.prefix().length() + 1);
	}

	private Instant now() {
		return clock.instant().truncatedTo(ChronoUnit.MICROS);
	}
}
