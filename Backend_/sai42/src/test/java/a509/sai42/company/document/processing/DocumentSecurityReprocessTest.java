package a509.sai42.company.document.processing;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.company.document.DocumentErrorCode;
import a509.sai42.company.document.DocumentPreviewRepository;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.company.document.processing.DocumentProcessingRepository.ReprocessTarget;

class DocumentSecurityReprocessTest {

	@Test
	void unchanged_security_blocked_content_cannot_be_requeued() {
		check("MASKING_UNSUPPORTED", true, false, false);
		check("TRANSMISSION_SECURITY_REJECTED", true, false, false);
		check("SECURITY_INPUT_RESTRICTED", true, false, false);
	}

	@Test
	void preview_retry_remains_available_without_restarting_security_blocked_ai() {
		check("TRANSMISSION_SECURITY_REJECTED", true, true, false);
	}

	@Test
	void changed_content_and_transient_failures_keep_existing_reprocess_behavior() {
		check("TRANSMISSION_SECURITY_REJECTED", false, false, true);
		check("EXTRACTION_FAILED", true, false, true);
	}

	private void check(String reason, boolean sameContent, boolean previewFailed, boolean aiRequeued) {
		var members = mock(MembershipQueryService.class);
		var runs = mock(DocumentProcessingRepository.class);
		var writes = mock(ProcessingWrites.class);
		var previews = mock(DocumentPreviewRepository.class);
		UUID company = UUID.randomUUID(), document = UUID.randomUUID(), user = UUID.randomUUID();
		when(writes.now()).thenReturn(Instant.parse("2026-11-10T12:00:00Z"));
		var target = new ReprocessTarget(document, "PROCESSED", 1, "a".repeat(64), "FAILED", 1, reason, sameContent);
		when(runs.lockForReprocess(company, document)).thenReturn(Optional.of(target));
		when(previews.requeueFailed(eq(document), any())).thenReturn(previewFailed);
		var service = new DocumentReprocessService(members, runs, writes, previews);
		if (!aiRequeued && !previewFailed) {
			assertThatThrownBy(() -> service.reprocess(user, company, document))
				.isInstanceOfSatisfying(BusinessException.class,
					error -> assertThat(error.getErrorCode()).isEqualTo(DocumentErrorCode.DOCUMENT_SECURITY_REPROCESS_BLOCKED));
		} else {
			service.reprocess(user, company, document);
		}
		verify(members).requireConnectedMember(user, company);
		verify(runs, times(aiRequeued ? 1 : 0)).requeue(eq(target), any());
	}
}
