package a509.sai42.company.document;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import a509.sai42.company.document.DocumentPreviewRepository.ClaimedPreview;
import a509.sai42.company.document.DocumentPreviewRepository.HwpJob;
import a509.sai42.company.document.DocumentPreviewRepository.HwpSource;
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

/**
 * HWP 원본 보기용 PDF(157)를 만든다. HWP는 PDF 변환기가 바로 읽지 못해 AI 작업 결과를 거친다.
 * <ul>
 *   <li>HWPX 경로(스위치 {@link DocumentPreviewProperties#hwpxEnabled()}, 기본 꺼짐): AI가 같은 작업에서 hwp2hwpx로
 *       만들어 보관한 HWPX를 받아 백엔드 PDF 변환기(HWPX 원본 보기와 같은 경로)로 PDF를 만든다. Windows SDK 워커가 필요 없다.
 *       변환본이 없거나(SDK로만 처리된 이전 작업) 변환·무결성 실패, 변환기가 영구 실패로 판정하면 아래 SDK 경로로 대체한다.</li>
 *   <li>SDK 경로: AI가 Windows SDK 워커로 원본 페이지를 렌더한 PDF를 받는다.</li>
 *   <li>같은 원문의 AI 작업이 있으면 그 결과를 쓴다. 값 추출 작업(075)을 먼저 찾고, 없으면 원본 보기 전용으로 파싱을
 *       접수한다(전용 요청 ID {@code native_request_id}, 같은 ID로 다시 보내면 AI가 멱등 처리). 이 접수 결과에 HWPX도 남는다.</li>
 *   <li>워커가 준비되지 않았으면 SETUP, 접수했거나 결과를 기다리면 BUSY(둘 다 시도 횟수를 세지 않고 미룬다)</li>
 *   <li>전용 작업 결과가 만료(404·410)되면 새 요청 ID로 바꿔 다시 접수한다</li>
 * </ul>
 */
@Component
class HwpNativePreview {

	private static final StorageArea AREA = StorageArea.COMPANY_DOCUMENTS;
	private static final Duration SIGNED_URL_TTL = Duration.ofMinutes(5);

	private final ObjectProvider<DocumentParseApiClient> clients;
	private final DocumentPreviewRepository repository;
	private final FileStorage storage;
	private final DocumentPreviewProperties properties;

	HwpNativePreview(ObjectProvider<DocumentParseApiClient> clients, DocumentPreviewRepository repository,
		FileStorage storage, DocumentPreviewProperties properties) {
		this.clients = clients;
		this.repository = repository;
		this.storage = storage;
		this.properties = properties;
	}

	/** AI 연결이 설정돼 있으면 true(워커 상태는 보지 않는다). 화면의 보기 상태 계산과 작업 선점 여부에 쓴다. */
	boolean available() {
		return clients.getIfAvailable() != null;
	}

	/**
	 * 선점한 HWP 한 건의 PDF를 만든다. 결과가 OK면 임시 파일이고, 호출자가 닫으면 지워진다.
	 *
	 * @param converter 지금 쓸 수 있는 PDF 변환기(없거나 쉬는 중이면 null). null이면 SDK 경로만 쓴다
	 */
	PreviewResult fetch(ClaimedPreview preview, PdfPreviewConverter converter) throws IOException {
		DocumentParseApiClient client = clients.getIfAvailable();
		if (client == null) {
			return PreviewResult.of(Outcome.SETUP);
		}
		Optional<HwpJob> job = repository.hwpJob(preview.documentId());
		// 준비 상태는 한 건에 한 번만 읽는다(두 경로가 같이 쓴다). 못 읽으면 다시 하면 될 수 있는 실패로 센다
		PreviewCapability capability;
		try {
			capability = client.previewCapability();
		} catch (DocumentParseApiException e) {
			return PreviewResult.of(failure(e));
		}
		// AI가 HWPX를 만든다고 먼저 확인한다. AI가 이 기능 배포 전이면 derived-hwpx가 404인데, 404는 아래에서 "결과 만료"로
		// 다시 접수하는 신호라 확인 없이 부르면 멀쩡한 작업을 다시 접수하게 된다
		if (properties.hwpxEnabled() && converter != null && capability.hwpxReady()) {
			return fromHwpx(preview, client, converter, job, capability.nativeReady());
		}
		return fromSdk(preview, client, job, capability.nativeReady());
	}

	// AI가 보관한 HWPX를 PDF 변환기로 바꾼다. HWPX를 쓸 수 없으면 SDK PDF로 대체한다
	private PreviewResult fromHwpx(ClaimedPreview preview, DocumentParseApiClient client, PdfPreviewConverter converter,
		Optional<HwpJob> job, boolean sdkReady) throws IOException {
		if (job.isEmpty()) {
			// SDK 워커가 없어도 된다: 이 접수 결과에서 AI가 HWPX를 만든다
			return start(preview, client);
		}
		try {
			byte[] hwpx = client.derivedHwpxBytes(job.get().aiJobId(), job.get().fileSha256());
			PreviewResult result = converter.convert(new ByteArrayInputStream(hwpx), PreviewSourceFormat.HWPX);
			if (result.outcome() != Outcome.PERMANENT) {
				return result;
			}
			result.close();
		} catch (DocumentParseApiException e) {
			// HWPX를 받지 못했거나 쓸 수 없으면(공고 첨부와 같은 공용 목록) SDK PDF로 대체한다
			if (!DocumentParseApiClient.HWPX_FALLBACK_CODES.contains(e.code())) {
				return aiFailure(preview, client, job, e);
			}
		}
		return fromSdk(preview, client, job, sdkReady);
	}

	// AI가 SDK로 그린 PDF를 받는다
	private PreviewResult fromSdk(ClaimedPreview preview, DocumentParseApiClient client, Optional<HwpJob> job,
		boolean sdkReady) throws IOException {
		if (!sdkReady) {
			return PreviewResult.of(Outcome.SETUP);
		}
		try {
			if (job.isEmpty()) {
				return start(preview, client);
			}
			byte[] bytes = client.previewBytes(job.get().aiJobId(), job.get().fileSha256());
			Path folder = Files.createTempDirectory("hwp-native-preview-");
			Path pdf = folder.resolve("native.pdf");
			Files.write(pdf, bytes);
			return PreviewResult.ok(pdf, folder);
		} catch (StorageException e) {
			return PreviewResult.of(Outcome.RETRYABLE);
		} catch (DocumentParseApiException e) {
			if (job.isPresent() && !job.get().nativeJob() && "HWP_PREVIEW_NOT_AVAILABLE".equals(e.code())) {
				return start(preview, client);
			}
			return aiFailure(preview, client, job, e);
		}
	}

	// 두 경로 공통: 결과 만료면 다시 접수, 처리 중이면 미룸, 나머지는 재시도 여부대로
	private PreviewResult aiFailure(ClaimedPreview preview, DocumentParseApiClient client, Optional<HwpJob> job,
		DocumentParseApiException e) {
		if (job.isPresent() && (Integer.valueOf(410).equals(e.httpStatus())
			|| Integer.valueOf(404).equals(e.httpStatus()))) {
			// 값 추출 작업의 결과가 만료됐으면 전용 접수, 전용 작업이 만료됐으면 새 요청 ID로 바꿔 다음 차례에 접수
			if (!job.get().nativeJob()) {
				return start(preview, client);
			}
			return PreviewResult.of(repository.rotateNativeJob(preview) ? Outcome.BUSY : Outcome.PERMANENT);
		}
		if ("AI_JOB_NOT_COMPLETED".equals(e.code())) {
			return PreviewResult.of(Outcome.BUSY);
		}
		return PreviewResult.of(failure(e));
	}

	// 원본 보기 전용 파싱을 접수하고 작업 ID를 157에 묶는다
	private PreviewResult start(ClaimedPreview preview, DocumentParseApiClient client) {
		Optional<HwpSource> found = repository.hwpSource(preview.documentId());
		if (found.isEmpty()) {
			return PreviewResult.of(Outcome.BUSY);
		}
		HwpSource source = found.get();
		String prefix = AREA.prefix() + "/";
		if (!source.storageUri().startsWith(prefix)) {
			return PreviewResult.of(Outcome.PERMANENT);
		}
		String documentId = source.nativeRequestId().toString();
		String serviceRequestId = UUID.nameUUIDFromBytes(("hwp-native-job|" + documentId)
			.getBytes(StandardCharsets.UTF_8)).toString();
		try {
			var url = storage.createSignedReadUrl(AREA, source.storageUri().substring(prefix.length()),
				SIGNED_URL_TTL);
			FileRef file = new FileRef(url.toString(), Instant.now().plus(SIGNED_URL_TTL), FileFormat.HWP,
				"source.hwp", source.byteSize(), source.fileSha256());
			Request request = Request.company(serviceRequestId, 1, documentId, source.contentVersion(),
				source.companyId().toString(), file);
			String aiJobId = client.submit(request).aiJobId();
			return PreviewResult.of(repository.bindNativeJob(preview, aiJobId) ? Outcome.BUSY : Outcome.PERMANENT);
		} catch (StorageException e) {
			return PreviewResult.of(Outcome.RETRYABLE);
		} catch (DocumentParseApiException e) {
			return PreviewResult.of(failure(e));
		}
	}

	// 재시도 가능하다고 했거나 통신 오류·5xx면 다시, 나머지는 영구 실패
	private static Outcome failure(DocumentParseApiException e) {
		return Boolean.TRUE.equals(e.retryable()) || e.httpStatus() == null || e.httpStatus() >= 500
			? Outcome.RETRYABLE : Outcome.PERMANENT;
	}
}
