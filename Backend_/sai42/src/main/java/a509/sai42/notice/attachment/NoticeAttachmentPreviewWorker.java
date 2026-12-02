package a509.sai42.notice.attachment;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.idempotency.RequestHasher;
import a509.sai42.integration.preview.PdfPreviewConverter;
import a509.sai42.integration.preview.PreviewResult;
import a509.sai42.integration.preview.PreviewResult.Outcome;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StorageArea;
import a509.sai42.integration.storage.StorageException;
import a509.sai42.integration.storage.StoredObjectNotFoundException;
import a509.sai42.notice.attachment.NoticeDocumentPreviewRepository.Claimed;

/**
 * 보기를 요청받은 공고 첨부(HWP·HWPX·DOCX)를 PDF로 바꿔 007({@code notice-attachments/})에 저장하는 백그라운드 작업. 주기마다 한 건.
 * 공용 변환 부품({@link PdfPreviewConverter}, BE1 182)의 사용 규칙을 따른다.
 * <ol>
 *   <li>정리(TX): 선점이 만료된 진행 중 행 중 시도 상한에 닿은 것은 FAILED(CONVERSION_INTERRUPTED)</li>
 *   <li>부품이 쉬는 중({@code ready()} false)이면 선점하지 않는다(대기 그대로)</li>
 *   <li>선점(TX) → TX 밖에서 원본을 열어 변환</li>
 *   <li>성공: 007 예약(UPLOAD_PENDING) 커밋 → 저장소 업로드 → 선점·첨부 확인과 함께 READY + 007 STORED. 그사이 첨부가
 *       지워졌거나 선점을 잃었으면 올린 파일을 지운다(남은 예약은 기존 007 정리 작업이 거둔다)</li>
 *   <li>실패: PERMANENT → FAILED, RETRYABLE → {@code max-attempts}번까지 PENDING(간격 늘림), SETUP·BUSY → 횟수 없이 미룸</li>
 * </ol>
 * 변환이 꺼져 있어 부품 빈이 없으면 아무것도 하지 않는다. 별도 스위치는 두지 않는다. 대상은 보기를 요청한 첨부와, 채택된 공고의
 * HWP·HWPX 첨부(1단계 추출이 변환본 PDF를 쓰므로 {@link #enqueueAdopted()}가 1분마다 미리 대기로 넣는다), 그리고 수집된 범위 안
 * 공고의 HWP·HWPX 첨부(같은 주기에 대기열이 {@code collected-queue} 미만일 때만 마감 가까운 순으로 조금씩, 11-16)다.
 */
@Component
class NoticeAttachmentPreviewWorker {

	static final String PERMANENT = "CONVERSION_PERMANENT";
	static final String RETRYABLE = "CONVERSION_RETRYABLE";
	static final String SETUP = "CONVERTER_SETUP";
	static final String BUSY = "CONVERTER_BUSY";
	static final String SOURCE_MISSING = "SOURCE_MISSING";
	static final String STORAGE_FAILED = "STORAGE_FAILED";
	static final String INTERRUPTED = "CONVERSION_INTERRUPTED";
	/** 변환본 007 retention_class(BE1 company-document-preview-v1과 같은 이름 규칙). 원본 첨부와 같은 정리 흐름을 따른다. */
	static final String RETENTION_CLASS = "notice-attachment-preview-v1";

	private static final Logger log = LoggerFactory.getLogger(NoticeAttachmentPreviewWorker.class);
	private static final StorageArea AREA = StorageArea.NOTICE_ATTACHMENTS;

	private final ObjectProvider<PdfPreviewConverter> converters;
	private final NoticeDocumentPreviewRepository previews;
	private final StoredObjectStore storedObjects;
	private final FileStorage storage;
	private final TransactionTemplate transactions;
	private final int maxAttempts;
	private final Duration lease;
	private final Duration retryBase;
	private final Duration busyRetry;
    private NoticeHwpNativePreview hwpPreview;
    @org.springframework.beans.factory.annotation.Autowired
    void hwpPreview(NoticeHwpNativePreview preview) { this.hwpPreview=preview; }

	/** 수집 공고 사전 변환에서 유지할 최대 대기 수(PENDING·PROCESSING). 0이면 수집 공고 사전 변환을 하지 않는다. */
	private int collectedQueue = 5;
	@Value("${sai42.notice.attachment-preview.collected-queue:5}")
	void collectedQueue(int collectedQueue) {
		this.collectedQueue = collectedQueue;
	}

	NoticeAttachmentPreviewWorker(ObjectProvider<PdfPreviewConverter> converters,
		NoticeDocumentPreviewRepository previews, JdbcTemplate jdbcTemplate, FileStorage storage,
		TransactionTemplate transactions,
		@Value("${sai42.notice.attachment-preview.max-attempts:3}") int maxAttempts,
		@Value("${sai42.notice.attachment-preview.lease:10m}") Duration lease,
		@Value("${sai42.notice.attachment-preview.retry-base:1m}") Duration retryBase,
		@Value("${sai42.notice.attachment-preview.busy-retry:30s}") Duration busyRetry) {
		this.converters = converters;
		this.previews = previews;
		this.storedObjects = new StoredObjectStore(jdbcTemplate);
		this.storage = storage;
		this.transactions = transactions;
		this.maxAttempts = maxAttempts;
		this.lease = lease;
		this.retryBase = retryBase;
		this.busyRetry = busyRetry;
	}

	@Scheduled(fixedDelayString = "${sai42.notice.attachment-preview.interval:5s}")
	void run() {
		try {
			runOnce();
		} catch (RuntimeException e) {
			log.warn("공고 첨부 PDF 변환 작업 실패(다음 주기에 다시 시도) cause={}", e.getClass().getSimpleName());
		}
	}

	/** 채택된 공고의 HWP·HWPX 첨부를 미리 변환 대기로 넣는다({@link NoticeDocumentPreviewRepository#enqueueAdopted}). */
	@Scheduled(fixedDelayString = "${sai42.notice.attachment-preview.adopted-interval:1m}",
		initialDelayString = "${sai42.notice.attachment-preview.adopted-interval:1m}")
	void enqueueAdopted() {
		try {
			enqueueAdoptedOnce();
		} catch (RuntimeException e) {
			log.warn("채택 공고 첨부 변환 사전 접수 실패(다음 주기에 다시 시도) cause={}", e.getClass().getSimpleName());
		}
	}

	/** 테스트도 이 메서드로 부른다. 변환기가 모두 쉬는 중이면 아무것도 하지 않는다. */
	NoticeDocumentPreviewRepository.Enqueued enqueueAdoptedOnce() {
		PdfPreviewConverter converter = converters.getIfAvailable();
		boolean officeReady = converter != null && converter.ready();
		boolean hwpReady = hwpPreview != null && hwpPreview.enabled();
		NoticeDocumentPreviewRepository.Enqueued result = transactions.execute(
			status -> previews.enqueueAdopted(officeReady, hwpReady));
		// 11-16: 수집된 범위 안 공고의 HWP·HWPX도 대기열이 짧을 때 조금씩 미리 넣는다
		Integer collected = transactions.execute(status -> previews.enqueueCollected(officeReady, hwpReady, collectedQueue));
		if (collected != null && collected > 0) {
			log.info("수집 공고 첨부 변환 사전 접수: 새 대기 {}건", collected);
		}
		if (result != null && (result.inserted() > 0 || result.requeued() > 0)) {
			log.info("채택 공고 첨부 변환 사전 접수: 새 대기 {}건, 원본 해시 없는 변환본 재변환 {}건(떼어 둔 기존 변환본 {})",
				result.inserted(), result.requeued(), result.detached());
		}
		return result;
	}

	/** @return 다룬 건이 있으면 true. 테스트도 이 메서드로 부른다. */
	boolean runOnce() {
		PdfPreviewConverter converter = converters.getIfAvailable();
		if (converter == null && hwpPreview == null) {
			return false;
		}
		Integer interrupted = transactions.execute(status -> previews.failInterrupted(maxAttempts, INTERRUPTED));
		if (interrupted != null && interrupted > 0) {
			log.warn("시도 중 작업이 거듭 중단된 공고 첨부 PDF 변환 {}건을 실패로 끝냈습니다", interrupted);
		}
		boolean officeReady=converter!=null && converter.ready();
		boolean hwpReady=hwpPreview!=null && hwpPreview.enabled();
		if (!officeReady && !hwpReady) {
			return false;
		}
		Optional<Claimed> claimed = transactions.execute(status -> previews.claimDue(lease, maxAttempts, officeReady, hwpReady));
		if (claimed == null || claimed.isEmpty()) {
			return false;
		}
		convert(officeReady ? converter : null, claimed.get());
		return true;
	}

	private void convert(PdfPreviewConverter converter, Claimed claimed) {
        if (claimed.format()==NoticeAttachmentFormat.HWP) {
            // HWPX 경로는 이 변환기로 PDF를 만든다(준비 전이면 null이라 SDK 경로만)
            try (PreviewResult result=hwpPreview.fetch(claimed, converter)) {
                if (result.outcome()==Outcome.OK) store(claimed,result.pdf());
                else release(claimed,result.outcome(),errorCode(result.outcome()));
            } catch (IOException e) { release(claimed,Outcome.RETRYABLE,STORAGE_FAILED); }
            return;
        }
		Optional<String> key = NoticeAttachmentStorageLocation.keyOf(claimed.sourceUri());
		if (key.isEmpty() || claimed.format().previewSource() == null) {
			release(claimed, Outcome.PERMANENT, key.isEmpty() ? SOURCE_MISSING : PERMANENT);
			return;
		}
		try (InputStream source = storage.open(AREA, key.get());
			 PreviewResult result = converter.convert(source, claimed.format().previewSource())) {
			if (result.outcome() == Outcome.OK) {
				store(claimed, result.pdf());
			} else {
				release(claimed, result.outcome(), errorCode(result.outcome()));
			}
		} catch (StoredObjectNotFoundException e) {
			log.error("변환할 공고 첨부 원본이 저장소에 없습니다: documentId={}", claimed.documentId());
			release(claimed, Outcome.PERMANENT, SOURCE_MISSING);
		} catch (StorageException | IOException e) {
			log.warn("공고 첨부 원본을 읽지 못했습니다: documentId={} cause={}", claimed.documentId(),
				e.getClass().getSimpleName());
			release(claimed, Outcome.RETRYABLE, STORAGE_FAILED);
		}
	}

	private void store(Claimed claimed, Path pdf) throws IOException {
		UUID fileId = IdGenerator.newId();
		String key = FileStorage.newKey(AREA, "pdf");
		String sha256;
		try (InputStream in = Files.newInputStream(pdf)) {
			sha256 = RequestHasher.sha256(in);
		}
		long size = Files.size(pdf);
		// 007 예약을 먼저 커밋한다(남으면 기존 007 정리 작업이 지운다)
		transactions.executeWithoutResult(status -> storedObjects.reserve(fileId,
			NoticeAttachmentStorageLocation.toStorageUri(key), sha256, size, NoticeAttachmentFormat.PDF.mediaType(),
			RETENTION_CLASS));
		try (InputStream in = Files.newInputStream(pdf)) {
			storage.store(AREA, key, in, NoticeAttachmentFormat.PDF.mediaType());
		} catch (StorageException e) {
			log.warn("변환한 PDF를 저장소에 올리지 못했습니다: documentId={} cause={}", claimed.documentId(),
				e.getClass().getSimpleName());
			release(claimed, Outcome.RETRYABLE, STORAGE_FAILED);
			return;
		}
		Boolean completed = transactions.execute(status -> {
			if (!storedObjects.markStored(fileId)) {
				// 정리 작업이 예약을 먼저 가져갔다. 선점이 만료되면 다시 한다
				return false;
			}
			if (!previews.complete(claimed, fileId)) {
				status.setRollbackOnly();
				return false;
			}
			return true;
		});
		if (!Boolean.TRUE.equals(completed)) {
			log.info("공고 첨부가 지워졌거나 선점을 잃어 변환본을 저장하지 않았습니다: documentId={}", claimed.documentId());
			deleteQuietly(key);
		}
	}

	private void release(Claimed claimed, Outcome outcome, String errorCode) {
		boolean written = Boolean.TRUE.equals(transactions.execute(status -> switch (outcome) {
			case PERMANENT -> previews.release(claimed, "FAILED", false, Duration.ZERO, errorCode);
			case RETRYABLE -> claimed.attempts() < maxAttempts
				? previews.release(claimed, "PENDING", false, retryBase.multipliedBy(claimed.attempts()), errorCode)
				: previews.release(claimed, "FAILED", false, Duration.ZERO, errorCode);
			// 횟수를 세지 않고 미룬다
			case SETUP, BUSY -> previews.release(claimed, "PENDING", true, busyRetry, errorCode);
			case OK -> throw new IllegalArgumentException("성공은 실패 기록 대상이 아닙니다");
		}));
		if (!written) {
			log.info("공고 첨부 PDF 변환 선점을 잃어 결과를 기록하지 않았습니다: documentId={}", claimed.documentId());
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

	private void deleteQuietly(String key) {
		try {
			storage.delete(AREA, key);
		} catch (StorageException e) {
			log.warn("저장하지 않은 공고 첨부 변환본을 지우지 못했습니다(007 정리 작업이 다시 시도)");
		}
	}
}
