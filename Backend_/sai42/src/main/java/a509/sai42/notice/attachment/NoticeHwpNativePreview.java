package a509.sai42.notice.attachment;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import a509.sai42.integration.ai.parse.DocumentParseApiClient;
import a509.sai42.integration.ai.parse.DocumentParseApiClient.PreviewCapability;
import a509.sai42.integration.ai.parse.DocumentParseApiException;
import a509.sai42.integration.ai.parse.DocumentProcessContract.FileFormat;
import a509.sai42.integration.ai.parse.DocumentProcessContract.FileRef;
import a509.sai42.integration.ai.parse.DocumentProcessContract.Request;
import a509.sai42.integration.preview.PdfPreviewConverter;
import a509.sai42.integration.preview.PreviewResult;
import a509.sai42.integration.preview.PreviewResult.Outcome;
import a509.sai42.integration.preview.PreviewSourceFormat;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StorageArea;
import a509.sai42.integration.storage.StorageException;
import a509.sai42.notice.attachment.NoticeDocumentPreviewRepository.Claimed;
import a509.sai42.notice.attachment.NoticeDocumentPreviewRepository.HwpJob;
import a509.sai42.notice.attachment.NoticeDocumentPreviewRepository.HwpSource;

/**
 * 공고 첨부 HWP 원본 보기 PDF. 공고 파싱의 AI 작업 결과를 재사용하고, 없으면 유료 모델 없이 미리보기 전용 파싱을 접수한다.
 * <ul>
 *   <li>HWPX 경로(11-16, 스위치 {@code sai42.notice.attachment-preview.hwpx-enabled}, 기본 꺼짐): AI가 같은 작업에서 hwp2hwpx로
 *       만들어 보관한 HWPX를 받아 백엔드 PDF 변환기로 PDF를 만든다. 개인 PC의 SDK 워커가 필요 없다. AI 준비 상태
 *       ({@code derivedHwpx})와 변환기가 준비됐을 때만 쓴다. 변환본이 없거나(SDK로만 처리된 이전 작업) 변환·무결성 실패,
 *       변환기의 영구 실패면 SDK 경로로 대체한다({@link DocumentParseApiClient#HWPX_FALLBACK_CODES}, 기업 자료함과 같은 목록).</li>
 *   <li>SDK 경로: AI가 Windows SDK 워커로 원본 페이지를 렌더한 PDF를 받는다. 이미 생성된 PDF는 워커가 내려가도 쓸 수 있다.</li>
 *   <li>AI 준비 상태는 한 건에 한 번만 읽는다.</li>
 * </ul>
 */
@Component
public class NoticeHwpNativePreview {
	private final ObjectProvider<DocumentParseApiClient> clients;
	private final NoticeDocumentPreviewRepository repository;
	private final FileStorage storage;
	private final boolean enabled;
	private final boolean hwpxEnabled;

	NoticeHwpNativePreview(ObjectProvider<DocumentParseApiClient> clients, NoticeDocumentPreviewRepository repository,
		FileStorage storage, @Value("${sai42.document.preview.enabled:false}") boolean enabled,
		@Value("${sai42.notice.attachment-preview.hwpx-enabled:false}") boolean hwpxEnabled) {
		this.clients = clients;
		this.repository = repository;
		this.storage = storage;
		this.enabled = enabled;
		this.hwpxEnabled = hwpxEnabled;
	}

	public boolean enabled() {
		return enabled && clients.getIfAvailable() != null;
	}

	/**
	 * @param converter 지금 쓸 수 있는 PDF 변환기(없거나 준비 전이면 null). null이면 SDK 경로만 쓴다
	 */
	PreviewResult fetch(Claimed claimed, PdfPreviewConverter converter) throws IOException {
		if (!enabled()) {
			return PreviewResult.of(Outcome.SETUP);
		}
		var client = clients.getIfAvailable();
		var source = repository.hwpSource(claimed);
		if (source.isEmpty()) {
			return PreviewResult.of(Outcome.PERMANENT);
		}
		HwpSource s = source.get();
		Optional<HwpJob> job = repository.reusableHwpJob(claimed, s);
		PreviewCapability capability;
		try {
			capability = client.previewCapability();
		} catch (DocumentParseApiException error) {
			return failure(error);
		}
		// AI가 HWPX를 만든다고 먼저 확인한다. 확인 없이 derived-hwpx를 부르면 AI 배포 전의 404를 "결과 만료"로 읽어
		// 멀쩡한 작업을 다시 접수하게 된다(기업 자료함과 같은 순서)
		if (hwpxEnabled && converter != null && converter.ready() && capability.hwpxReady()) {
			return fromHwpx(claimed, s, client, converter, job, capability.nativeReady());
		}
		return fromSdk(claimed, s, client, job, capability.nativeReady());
	}

	private PreviewResult fromHwpx(Claimed claimed, HwpSource s, DocumentParseApiClient client,
		PdfPreviewConverter converter, Optional<HwpJob> job, boolean sdkReady) throws IOException {
		if (job.isEmpty()) {
			// SDK 워커가 없어도 된다: 이 접수 결과에서 AI가 HWPX를 만든다
			return start(claimed, s, client);
		}
		try {
			byte[] hwpx = client.derivedHwpxBytes(job.get().aiJobId(), s.sha256());
			PreviewResult result = converter.convert(new ByteArrayInputStream(hwpx), PreviewSourceFormat.HWPX);
			if (result.outcome() != Outcome.PERMANENT) {
				return result;
			}
			result.close();
		} catch (DocumentParseApiException error) {
			if (!DocumentParseApiClient.HWPX_FALLBACK_CODES.contains(error.code())) {
				return aiFailure(claimed, s, client, job, error, true);
			}
		}
		return fromSdk(claimed, s, client, job, sdkReady);
	}

	private PreviewResult fromSdk(Claimed claimed, HwpSource s, DocumentParseApiClient client, Optional<HwpJob> job,
		boolean sdkReady) throws IOException {
		try {
			// 이미 생성된 PDF는 SDK 워커가 내려가도 사용할 수 있다.
			if (job.isEmpty()) {
				return sdkReady ? start(claimed, s, client) : PreviewResult.of(Outcome.SETUP);
			}
			byte[] bytes = client.previewBytes(job.get().aiJobId(), s.sha256());
			var folder = Files.createTempDirectory("notice-hwp-preview-");
			var pdf = folder.resolve("native.pdf");
			try {
				Files.write(pdf, bytes);
			} catch (IOException failure) {
				Files.deleteIfExists(pdf);
				Files.deleteIfExists(folder);
				throw failure;
			}
			return PreviewResult.ok(pdf, folder);
		} catch (DocumentParseApiException error) {
			if (job.isPresent() && !job.get().nativeJob() && "HWP_PREVIEW_NOT_AVAILABLE".equals(error.code())) {
				return sdkReady ? start(claimed, s, client) : PreviewResult.of(Outcome.SETUP);
			}
			return aiFailure(claimed, s, client, job, error, sdkReady);
		}
	}

	// 두 경로 공통: 결과 만료면 다시 접수, 처리 중이면 미룸, 나머지는 재시도 여부대로
	private PreviewResult aiFailure(Claimed claimed, HwpSource s, DocumentParseApiClient client, Optional<HwpJob> job,
		DocumentParseApiException error, boolean canStart) {
		if (job.isPresent() && (Integer.valueOf(410).equals(error.httpStatus())
			|| Integer.valueOf(404).equals(error.httpStatus()))) {
			if (job.get().nativeJob()) {
				return PreviewResult.of(repository.rotateNativeJob(claimed) ? Outcome.BUSY : Outcome.PERMANENT);
			}
			return canStart ? start(claimed, s, client) : PreviewResult.of(Outcome.SETUP);
		}
		if ("AI_JOB_NOT_COMPLETED".equals(error.code())) {
			return PreviewResult.of(Outcome.BUSY);
		}
		return failure(error);
	}

	/** 원본 보기 전용 파싱을 접수한다. 준비 상태는 호출자가 이미 확인했다(HWPX 경로는 SDK 워커가 없어도 접수한다). */
	private PreviewResult start(Claimed claimed, HwpSource source, DocumentParseApiClient client) {
		try {
			var key = NoticeAttachmentStorageLocation.keyOf(source.storageUri());
			if (key.isEmpty() || source.byteSize() > 50L * 1024 * 1024) {
				return PreviewResult.of(Outcome.PERMANENT);
			}
			var ttl = Duration.ofMinutes(5);
			var url = storage.createSignedReadUrl(StorageArea.NOTICE_ATTACHMENTS, key.get(), ttl);
			var file = new FileRef(url.toString(), Instant.now().plus(ttl), FileFormat.HWP, "source.hwp",
				source.byteSize(), source.sha256());
			var request = Request.notice(source.requestId().toString(), 1, claimed.documentId().toString(),
				source.contentVersion(), source.revisionId().toString(), file);
			var accepted = client.submit(request);
			return PreviewResult.of(repository.bindNativeJob(claimed, accepted.aiJobId()) ? Outcome.BUSY : Outcome.PERMANENT);
		} catch (StorageException error) {
			return PreviewResult.of(Outcome.RETRYABLE);
		} catch (DocumentParseApiException error) {
			return failure(error);
		}
	}

	private static PreviewResult failure(DocumentParseApiException error) {
		return PreviewResult.of(Boolean.TRUE.equals(error.retryable()) || error.httpStatus() == null
			|| error.httpStatus() >= 500 ? Outcome.RETRYABLE : Outcome.PERMANENT);
	}
}
