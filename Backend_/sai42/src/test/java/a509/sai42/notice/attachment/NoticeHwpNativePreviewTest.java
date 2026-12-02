package a509.sai42.notice.attachment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.net.URI;
import java.nio.file.Files;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import a509.sai42.integration.ai.parse.DocumentParseApiClient;
import a509.sai42.integration.ai.parse.DocumentParseApiException;
import a509.sai42.integration.ai.parse.DocumentProcessContract.*;
import a509.sai42.integration.preview.PreviewResult.Outcome;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StorageArea;
import a509.sai42.notice.attachment.NoticeDocumentPreviewRepository.*;

class NoticeHwpNativePreviewTest {
    DocumentParseApiClient client;
    NoticeDocumentPreviewRepository repository;
    FileStorage storage;
    NoticeHwpNativePreview nativePreview;
    Claimed claimed;
    HwpSource source;

    @BeforeEach @SuppressWarnings("unchecked")
    void setup() {
        ObjectProvider<DocumentParseApiClient> clients=mock(ObjectProvider.class);
        client=mock(DocumentParseApiClient.class);
        when(clients.getIfAvailable()).thenReturn(client);
        repository=mock(NoticeDocumentPreviewRepository.class);
        storage=mock(FileStorage.class);
        nativePreview=new NoticeHwpNativePreview(clients,repository,storage,true,false);
        claimed=new Claimed(UUID.randomUUID(),UUID.randomUUID(),NoticeAttachmentFormat.HWP,"notice-attachments/2026/11/00000000-0000-4000-8000-000000000416.hwp",1);
        source=new HwpSource(UUID.randomUUID(),3,claimed.sourceUri(),100,"a".repeat(64),UUID.randomUUID(),null);
        when(repository.hwpSource(claimed)).thenReturn(Optional.of(source));
        when(repository.reusableHwpJob(claimed,source)).thenReturn(Optional.empty());
        when(client.previewCapability()).thenReturn(new a509.sai42.integration.ai.parse.DocumentParseApiClient.PreviewCapability(true,false));
        when(storage.createSignedReadUrl(any(),any(),any())).thenReturn(URI.create("https://storage.invalid/source.hwp"));
        Accepted accepted=mock(Accepted.class);
        when(accepted.aiJobId()).thenReturn("apj-native");
        when(client.submit(any())).thenReturn(accepted);
        when(repository.bindNativeJob(claimed,"apj-native")).thenReturn(true);
    }

    @Test void notice_scope_and_real_document_identity_are_preserved_on_dedicated_submission() throws Exception {
        try(var result=nativePreview.fetch(claimed,null)) { assertThat(result.outcome()).isEqualTo(Outcome.BUSY); }
        var capture=ArgumentCaptor.forClass(Request.class);
        verify(client).submit(capture.capture());
        var request=capture.getValue();
        assertThat(request.documentDomain()).isEqualTo(DocumentDomain.NOTICE);
        assertThat(request.documentId()).isEqualTo(claimed.documentId().toString());
        assertThat(request.serviceJobId()).isEqualTo(source.requestId().toString());
        assertThat(request.contentVersion()).isEqualTo(3);
        assertThat(request.accessScope().noticeVersionId()).isEqualTo(source.revisionId().toString());
        assertThat(request.accessScope().companyId()).isNull();
        verify(storage).createSignedReadUrl(eq(StorageArea.NOTICE_ATTACHMENTS),eq("2026/11/00000000-0000-4000-8000-000000000416.hwp"),any());
    }

    @Test void completed_pdf_is_reused_even_when_sdk_worker_is_down_and_temp_file_is_cleaned() throws Exception {
        when(repository.reusableHwpJob(claimed,source)).thenReturn(Optional.of(new HwpJob("apj-existing",false)));
        when(client.previewCapability()).thenReturn(new a509.sai42.integration.ai.parse.DocumentParseApiClient.PreviewCapability(false,false));
        when(client.previewBytes("apj-existing",source.sha256())).thenReturn("%PDF-content".getBytes());
        var result=nativePreview.fetch(claimed,null);
        var pdf=result.pdf();
        assertThat(Files.readString(pdf)).isEqualTo("%PDF-content");
        result.close();
        assertThat(pdf).doesNotExist();
        verify(client,never()).submit(any());
    }

    @Test void expired_native_job_rotates_id_under_lease_before_resubmission() throws Exception {
        when(repository.reusableHwpJob(claimed,source)).thenReturn(Optional.of(new HwpJob("apj-old",true)));
        when(client.previewBytes(any(),any())).thenThrow(new DocumentParseApiException(410,"RESULT_EXPIRED",false,null,"expired"));
        when(repository.rotateNativeJob(claimed)).thenReturn(true);
        try(var result=nativePreview.fetch(claimed,null)) { assertThat(result.outcome()).isEqualTo(Outcome.BUSY); }
        verify(repository).rotateNativeJob(claimed);
        verify(client,never()).submit(any());
    }

    @Test void expired_shared_parse_job_gets_a_separate_preview_job_without_changing_parse_records() throws Exception {
        when(repository.reusableHwpJob(claimed,source)).thenReturn(Optional.of(new HwpJob("apj-old",false)));
        when(client.previewBytes(any(),any())).thenThrow(new DocumentParseApiException(410,"RESULT_EXPIRED",false,null,"expired"));
        try(var result=nativePreview.fetch(claimed,null)) { assertThat(result.outcome()).isEqualTo(Outcome.BUSY); }
        verify(client).submit(any());
        verify(repository,never()).rotateNativeJob(any());
    }

    @Test void unavailable_worker_is_setup_and_in_progress_job_is_busy() throws Exception {
        when(client.previewCapability()).thenReturn(new a509.sai42.integration.ai.parse.DocumentParseApiClient.PreviewCapability(false,false));
        try(var result=nativePreview.fetch(claimed,null)) { assertThat(result.outcome()).isEqualTo(Outcome.SETUP); }
        verify(client,never()).submit(any());
        when(repository.reusableHwpJob(claimed,source)).thenReturn(Optional.of(new HwpJob("apj-busy",true)));
        when(client.previewBytes(any(),any())).thenThrow(new DocumentParseApiException(409,"AI_JOB_NOT_COMPLETED",false,null,"busy"));
        try(var result=nativePreview.fetch(claimed,null)) { assertThat(result.outcome()).isEqualTo(Outcome.BUSY); }
    }

    private NoticeHwpNativePreview hwpxPreview(boolean hwpxEnabled) {
        @SuppressWarnings("unchecked")
        ObjectProvider<DocumentParseApiClient> clients=mock(ObjectProvider.class);
        when(clients.getIfAvailable()).thenReturn(client);
        return new NoticeHwpNativePreview(clients,repository,storage,true,hwpxEnabled);
    }

    private a509.sai42.integration.preview.PdfPreviewConverter readyConverter() throws Exception {
        var converter=mock(a509.sai42.integration.preview.PdfPreviewConverter.class);
        when(converter.ready()).thenReturn(true);
        var folder=Files.createTempDirectory("notice-hwpx-test-");
        var pdf=Files.writeString(folder.resolve("out.pdf"),"%PDF-hwpx");
        when(converter.convert(any(),eq(a509.sai42.integration.preview.PreviewSourceFormat.HWPX)))
            .thenReturn(a509.sai42.integration.preview.PreviewResult.ok(pdf,folder));
        return converter;
    }

    @Test void hwpx_path_converts_ai_hwpx_without_sdk_worker_when_switch_and_ai_are_ready() throws Exception {
        when(repository.reusableHwpJob(claimed,source)).thenReturn(Optional.of(new HwpJob("apj-parse",false)));
        when(client.previewCapability()).thenReturn(new a509.sai42.integration.ai.parse.DocumentParseApiClient.PreviewCapability(false,true));
        when(client.derivedHwpxBytes("apj-parse",source.sha256())).thenReturn(new byte[] {0x50,0x4B,0x03,0x04});
        try(var result=hwpxPreview(true).fetch(claimed,readyConverter())) {
            assertThat(result.outcome()).isEqualTo(Outcome.OK);
            assertThat(Files.readString(result.pdf())).isEqualTo("%PDF-hwpx");
        }
        verify(client,never()).previewBytes(any(),any());
        verify(client,times(1)).previewCapability();
    }

    @Test void hwpx_path_without_job_submits_even_if_sdk_worker_is_down() throws Exception {
        when(client.previewCapability()).thenReturn(new a509.sai42.integration.ai.parse.DocumentParseApiClient.PreviewCapability(false,true));
        try(var result=hwpxPreview(true).fetch(claimed,readyConverter())) { assertThat(result.outcome()).isEqualTo(Outcome.BUSY); }
        verify(client).submit(any());
    }

    @Test void unusable_hwpx_falls_back_to_sdk_pdf_and_switch_off_never_asks_for_hwpx() throws Exception {
        when(repository.reusableHwpJob(claimed,source)).thenReturn(Optional.of(new HwpJob("apj-parse",false)));
        when(client.previewCapability()).thenReturn(new a509.sai42.integration.ai.parse.DocumentParseApiClient.PreviewCapability(true,true));
        when(client.derivedHwpxBytes(any(),any())).thenThrow(new DocumentParseApiException(409,"HWPX_NOT_AVAILABLE",false,null,"none"));
        when(client.previewBytes("apj-parse",source.sha256())).thenReturn("%PDF-sdk".getBytes());
        try(var result=hwpxPreview(true).fetch(claimed,readyConverter())) {
            assertThat(Files.readString(result.pdf())).isEqualTo("%PDF-sdk");
        }
        clearInvocations(client);
        try(var result=hwpxPreview(false).fetch(claimed,readyConverter())) {
            assertThat(Files.readString(result.pdf())).isEqualTo("%PDF-sdk");
        }
        verify(client,never()).derivedHwpxBytes(any(),any());
    }

    @Test void converter_permanent_failure_on_hwpx_falls_back_to_sdk_pdf() throws Exception {
        when(repository.reusableHwpJob(claimed,source)).thenReturn(Optional.of(new HwpJob("apj-parse",false)));
        when(client.previewCapability()).thenReturn(new a509.sai42.integration.ai.parse.DocumentParseApiClient.PreviewCapability(true,true));
        when(client.derivedHwpxBytes("apj-parse",source.sha256())).thenReturn(new byte[] {0x50,0x4B,0x03,0x04});
        when(client.previewBytes("apj-parse",source.sha256())).thenReturn("%PDF-sdk".getBytes());
        var converter=mock(a509.sai42.integration.preview.PdfPreviewConverter.class);
        when(converter.ready()).thenReturn(true);
        when(converter.convert(any(),any())).thenReturn(a509.sai42.integration.preview.PreviewResult.of(Outcome.PERMANENT));
        try(var result=hwpxPreview(true).fetch(claimed,converter)) {
            assertThat(Files.readString(result.pdf())).isEqualTo("%PDF-sdk");
        }
    }

    @Test void expired_shared_parse_job_on_hwpx_path_gets_dedicated_submission() throws Exception {
        when(repository.reusableHwpJob(claimed,source)).thenReturn(Optional.of(new HwpJob("apj-parse",false)));
        when(client.previewCapability()).thenReturn(new a509.sai42.integration.ai.parse.DocumentParseApiClient.PreviewCapability(false,true));
        when(client.derivedHwpxBytes(any(),any())).thenThrow(new DocumentParseApiException(410,"RESULT_EXPIRED",false,null,"expired"));
        try(var result=hwpxPreview(true).fetch(claimed,readyConverter())) { assertThat(result.outcome()).isEqualTo(Outcome.BUSY); }
        verify(client).submit(any());
        verify(repository,never()).rotateNativeJob(any());
        clearInvocations(client);
        doThrow(new DocumentParseApiException(404,"AI_JOB_NOT_FOUND",false,null,"gone")).when(client).derivedHwpxBytes(any(),any());
        try(var result=hwpxPreview(true).fetch(claimed,readyConverter())) { assertThat(result.outcome()).isEqualTo(Outcome.BUSY); }
        verify(client).submit(any());
    }

    @Test void unfinished_ai_job_on_hwpx_path_is_busy() throws Exception {
        when(repository.reusableHwpJob(claimed,source)).thenReturn(Optional.of(new HwpJob("apj-busy",true)));
        when(client.previewCapability()).thenReturn(new a509.sai42.integration.ai.parse.DocumentParseApiClient.PreviewCapability(false,true));
        when(client.derivedHwpxBytes(any(),any())).thenThrow(new DocumentParseApiException(409,"AI_JOB_NOT_COMPLETED",false,null,"busy"));
        try(var result=hwpxPreview(true).fetch(claimed,readyConverter())) { assertThat(result.outcome()).isEqualTo(Outcome.BUSY); }
        verify(client,never()).submit(any());
        verify(client,never()).previewBytes(any(),any());
    }

    @Test void source_hash_mismatch_and_deleted_source_are_not_success() throws Exception {
        when(repository.reusableHwpJob(claimed,source)).thenReturn(Optional.of(new HwpJob("apj-wrong",true)));
        when(client.previewBytes(any(),any())).thenThrow(new DocumentParseApiException(409,"HWP_PREVIEW_SOURCE_MISMATCH",false,null,"mismatch"));
        try(var result=nativePreview.fetch(claimed,null)) { assertThat(result.outcome()).isEqualTo(Outcome.PERMANENT); }
        when(repository.hwpSource(claimed)).thenReturn(Optional.empty());
        try(var result=nativePreview.fetch(claimed,null)) { assertThat(result.outcome()).isEqualTo(Outcome.PERMANENT); }
        verify(client,never()).submit(any());
    }
}
