package a509.sai42.company.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import a509.sai42.company.document.DocumentPreviewRepository.ClaimedPreview;
import a509.sai42.company.document.DocumentPreviewRepository.HwpJob;
import a509.sai42.company.document.DocumentPreviewRepository.HwpSource;
import a509.sai42.integration.ai.parse.DocumentParseApiClient;
import a509.sai42.integration.ai.parse.DocumentParseApiClient.PreviewCapability;
import a509.sai42.integration.ai.parse.DocumentParseApiException;
import a509.sai42.integration.ai.parse.DocumentProcessContract.Accepted;
import a509.sai42.integration.ai.parse.DocumentProcessContract.Request;
import a509.sai42.integration.preview.PdfPreviewConverter;
import a509.sai42.integration.preview.PreviewResult;
import a509.sai42.integration.preview.PreviewResult.Outcome;
import a509.sai42.integration.preview.PreviewSourceFormat;
import a509.sai42.integration.storage.FileStorage;

/**
 * HWP 원본 보기 PDF: AI가 보관한 HWPX를 PDF 변환기로 바꾸거나(스위치 켜짐) AI SDK PDF를 받는다.
 * AI 클라이언트·157 저장소·파일 저장소·변환기는 가짜다.
 */
class HwpNativePreviewTest {

	private static final String SHA = "a".repeat(64);

	private DocumentParseApiClient client;
	private DocumentPreviewRepository repository;
	private FileStorage storage;
	private HwpNativePreview hwpPreview;
	private HwpNativePreview hwpxPreview;
	private PdfPreviewConverter converter;
	private UUID documentId;
	private ClaimedPreview preview;

	@BeforeEach
	@SuppressWarnings("unchecked")
	void setUp() {
		ObjectProvider<DocumentParseApiClient> clients = mock(ObjectProvider.class);
		client = mock(DocumentParseApiClient.class);
		when(clients.getIfAvailable()).thenReturn(client);
		when(client.previewCapability()).thenReturn(new PreviewCapability(true, true));
		repository = mock(DocumentPreviewRepository.class);
		storage = mock(FileStorage.class);
		converter = mock(PdfPreviewConverter.class);
		hwpPreview = new HwpNativePreview(clients, repository, storage, properties(false));
		hwpxPreview = new HwpNativePreview(clients, repository, storage, properties(true));
		documentId = UUID.randomUUID();
		preview = new ClaimedPreview(documentId, UUID.randomUUID(), 1, "unused", DocumentFormat.HWP);
	}

	// HWPX 경로(스위치 켜짐)

	@Test
	void AI가_보관한_HWPX를_PDF_변환기에_HWPX로_넘겨_PDF를_만든다() throws Exception {
		byte[] hwpx = {0x50, 0x4B, 0x03, 0x04, 1};
		givenExtractionJob();
		when(client.derivedHwpxBytes("apj-1", SHA)).thenReturn(hwpx);
		PreviewResult converted = mock(PreviewResult.class);
		when(converted.outcome()).thenReturn(Outcome.OK);
		ArgumentCaptor<InputStream> source = ArgumentCaptor.forClass(InputStream.class);
		when(converter.convert(source.capture(), eq(PreviewSourceFormat.HWPX))).thenReturn(converted);

		assertThat(hwpxPreview.fetch(preview, converter)).isSameAs(converted);

		assertThat(source.getValue().readAllBytes()).isEqualTo(hwpx);
		verify(client, never()).previewBytes(any(), any());
	}

	@ParameterizedTest
	@ValueSource(strings = {"HWPX_NOT_AVAILABLE", "HWP_OSS_CONVERT_FAILED", "HWPX_INTEGRITY_FAILED", "HWPX_SOURCE_MISMATCH",
		"HWPX_RESPONSE_INVALID"})
	void HWPX를_쓸_수_없으면_SDK_PDF로_대체하고_준비_상태는_한_번만_읽는다(String code) throws Exception {
		givenExtractionJob();
		when(client.derivedHwpxBytes("apj-1", SHA)).thenThrow(new DocumentParseApiException(409, code, false, null, code));
		givenSdkPdf();

		try (PreviewResult result = hwpxPreview.fetch(preview, converter)) {
			assertThat(Files.readString(result.pdf())).isEqualTo("%PDF-sdk");
		}
		verify(converter, never()).convert(any(), any());
		verify(client, times(1)).previewCapability();
	}

	@Test
	void HWPX_경로는_SDK_워커가_꺼져_있어도_쓴다() throws Exception {
		when(client.previewCapability()).thenReturn(new PreviewCapability(false, true));
		givenExtractionJob();
		when(client.derivedHwpxBytes("apj-1", SHA)).thenReturn(new byte[] {0x50, 0x4B, 0x03, 0x04});
		when(converter.convert(any(), eq(PreviewSourceFormat.HWPX))).thenReturn(PreviewResult.of(Outcome.BUSY));

		try (PreviewResult result = hwpxPreview.fetch(preview, converter)) {
			assertThat(result.outcome()).isEqualTo(Outcome.BUSY);
		}
		verify(converter).convert(any(), eq(PreviewSourceFormat.HWPX));
	}

	@Test
	void 변환기가_영구_실패로_판정하면_SDK_PDF로_대체한다() throws Exception {
		givenExtractionJob();
		when(client.derivedHwpxBytes("apj-1", SHA)).thenReturn(new byte[] {0x50, 0x4B, 0x03, 0x04});
		when(converter.convert(any(), eq(PreviewSourceFormat.HWPX))).thenReturn(PreviewResult.of(Outcome.PERMANENT));
		givenSdkPdf();

		try (PreviewResult result = hwpxPreview.fetch(preview, converter)) {
			assertThat(result.outcome()).isEqualTo(Outcome.OK);
		}
	}

	@Test
	void 변환기가_자리가_없으면_SDK로_가지_않고_미룬다() throws Exception {
		givenExtractionJob();
		when(client.derivedHwpxBytes("apj-1", SHA)).thenReturn(new byte[] {0x50, 0x4B, 0x03, 0x04});
		when(converter.convert(any(), eq(PreviewSourceFormat.HWPX))).thenReturn(PreviewResult.of(Outcome.BUSY));

		try (PreviewResult result = hwpxPreview.fetch(preview, converter)) {
			assertThat(result.outcome()).isEqualTo(Outcome.BUSY);
		}
		verify(client, never()).previewBytes(any(), any());
	}

	@Test
	void HWPX가_아직_처리_중이면_미룬다() throws Exception {
		givenExtractionJob();
		when(client.derivedHwpxBytes("apj-1", SHA))
			.thenThrow(new DocumentParseApiException(409, "AI_JOB_NOT_COMPLETED", true, null, "running"));

		try (PreviewResult result = hwpxPreview.fetch(preview, converter)) {
			assertThat(result.outcome()).isEqualTo(Outcome.BUSY);
		}
		verify(client, never()).previewBytes(any(), any());
	}

	@Test
	void 스위치가_꺼져_있으면_HWPX를_부르지_않고_SDK_PDF를_쓴다() throws Exception {
		givenExtractionJob();
		givenSdkPdf();

		try (PreviewResult result = hwpPreview.fetch(preview, converter)) {
			assertThat(result.outcome()).isEqualTo(Outcome.OK);
		}
		verify(client, never()).derivedHwpxBytes(any(), any());
	}

	@Test
	void 변환기가_없으면_SDK_PDF를_쓴다() throws Exception {
		givenExtractionJob();
		givenSdkPdf();

		try (PreviewResult result = hwpxPreview.fetch(preview, null)) {
			assertThat(result.outcome()).isEqualTo(Outcome.OK);
		}
		verify(client, never()).derivedHwpxBytes(any(), any());
	}

	@Test
	void AI_준비_상태를_못_읽으면_어느_경로도_부르지_않고_다시_하면_될_수_있는_실패다() throws Exception {
		givenExtractionJob();
		when(client.previewCapability()).thenThrow(new DocumentParseApiException(null, "TRANSPORT_ERROR", null, null, "down"));

		try (PreviewResult result = hwpxPreview.fetch(preview, converter)) {
			assertThat(result.outcome()).isEqualTo(Outcome.RETRYABLE);
		}
		verify(client, never()).derivedHwpxBytes(any(), any());
		verify(client, never()).previewBytes(any(), any());
	}

	@Test
	void SDK_경로는_워커가_꺼져_있으면_시도를_세지_않고_미룬다() throws Exception {
		when(client.previewCapability()).thenReturn(new PreviewCapability(false, false));
		givenExtractionJob();

		try (PreviewResult result = hwpPreview.fetch(preview, converter)) {
			assertThat(result.outcome()).isEqualTo(Outcome.SETUP);
		}
		verify(client, never()).previewBytes(any(), any());
	}

	private void givenExtractionJob() {
		when(repository.hwpJob(documentId)).thenReturn(Optional.of(new HwpJob("apj-1", SHA, false)));
	}

	private void givenSdkPdf() {
		when(client.previewBytes("apj-1", SHA)).thenReturn("%PDF-sdk".getBytes(StandardCharsets.UTF_8));
	}

	private static DocumentPreviewProperties properties(boolean hwpxEnabled) {
		return new DocumentPreviewProperties(Duration.ofMinutes(5), 3, List.of(Duration.ofMinutes(1)), Duration.ofSeconds(5),
			hwpxEnabled);
	}

	// SDK 경로(스위치 꺼짐, 지금 운영과 같음)

	@Test
	void 값_추출_작업이_없는_문서도_원본_보기_전용_요청_ID로_파싱을_접수한다() throws Exception {
		UUID requestId = UUID.randomUUID();
		UUID companyId = UUID.randomUUID();
		when(repository.hwpJob(documentId)).thenReturn(Optional.empty());
		when(repository.hwpSource(documentId)).thenReturn(Optional.of(
			new HwpSource(companyId, 1, "company-documents/source.hwp", 100, SHA, requestId)));
		when(storage.createSignedReadUrl(any(), any(), any())).thenReturn(URI.create("https://storage.invalid/source.hwp"));
		Accepted accepted = mock(Accepted.class);
		when(accepted.aiJobId()).thenReturn("apj-native");
		when(client.submit(any())).thenReturn(accepted);
		when(repository.bindNativeJob(any(), eq("apj-native"))).thenReturn(true);

		try (PreviewResult result = hwpPreview.fetch(preview, null)) {
			assertThat(result.outcome()).isEqualTo(Outcome.BUSY);
		}

		ArgumentCaptor<Request> captured = ArgumentCaptor.forClass(Request.class);
		verify(client).submit(captured.capture());
		assertThat(captured.getValue().documentId()).isEqualTo(requestId.toString()).isNotEqualTo(documentId.toString());
		assertThat(captured.getValue().accessScope().companyId()).isEqualTo(companyId.toString());
	}

	@Test
	void 전용_작업_결과가_만료되면_새_요청_ID로_바꾸고_다음_차례에_접수한다() throws Exception {
		when(repository.hwpJob(documentId)).thenReturn(Optional.of(new HwpJob("apj-old", SHA, true)));
		when(repository.rotateNativeJob(any())).thenReturn(true);
		when(client.previewBytes(any(), any()))
			.thenThrow(new DocumentParseApiException(410, "RESULT_EXPIRED", false, null, "expired"));

		try (PreviewResult result = hwpPreview.fetch(preview, null)) {
			assertThat(result.outcome()).isEqualTo(Outcome.BUSY);
		}

		verify(repository).rotateNativeJob(any());
		verify(client, never()).submit(any());
	}

	@Test
	void 접수할_원문이_아직_없으면_시도를_세지_않고_미룬다() throws Exception {
		when(repository.hwpJob(documentId)).thenReturn(Optional.empty());

		try (PreviewResult result = hwpPreview.fetch(preview, null)) {
			assertThat(result.outcome()).isEqualTo(Outcome.BUSY);
		}

		verify(client, never()).submit(any());
	}

	@Test
	void 같은_원문의_SDK_PDF를_받고_닫으면_임시_파일을_지운다() throws Exception {
		when(repository.hwpJob(documentId)).thenReturn(Optional.of(new HwpJob("apj-synthetic", SHA, false)));
		when(client.previewBytes("apj-synthetic", SHA)).thenReturn("%PDF-controlled".getBytes(StandardCharsets.UTF_8));

		PreviewResult result = hwpPreview.fetch(preview, null);
		var pdf = result.pdf();
		assertThat(Files.readString(pdf)).isEqualTo("%PDF-controlled");
		result.close();
		assertThat(pdf).doesNotExist();
	}
}
