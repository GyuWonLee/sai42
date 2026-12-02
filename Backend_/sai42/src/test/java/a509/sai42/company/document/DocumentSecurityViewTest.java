package a509.sai42.company.document;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class DocumentSecurityViewTest {

	@Test
	void security_refusals_and_legacy_codes_offer_direct_input_without_reprocess() {
		for (String code : new String[]{"MASKING_UNSUPPORTED", "SECURITY_UNCLASSIFIED_INPUT",
			"TRANSMISSION_SECURITY_REJECTED", "SECURITY_INPUT_RESTRICTED"}) {
			var run = new DocumentRepository.LatestRun(UUID.randomUUID(), "FAILED", code, null, "PENDING");
			var view = DocumentProcessingView.of(DocumentType.PROJECT_EVIDENCE, run);
			assertThat(view.status()).isEqualTo(DocumentProcessingView.Status.UNSUPPORTED);
			assertThat(view.nextAction()).isEqualTo(DocumentProcessingView.NextAction.DIRECT_INPUT);
			assertThat(view.directInputSection()).isEqualTo("PERFORMANCE");
			assertThat(view.reason()).isNotEqualTo("NO_READABLE_TEXT");
		}
	}

	@Test
	void GMS_예산_대기는_기다림으로_보이고_직접_입력을_안내하며_예산으로_못_보낸_문서는_미지원이다() {
		var waiting = new DocumentRepository.LatestRun(UUID.randomUUID(), "PROCESSING", null, null, "PENDING",
			"GMS_DAILY_LIMIT");
		var view = DocumentProcessingView.of(DocumentType.PROJECT_EVIDENCE, waiting);
		assertThat(view.status()).isEqualTo(DocumentProcessingView.Status.WAITING);
		assertThat(view.reason()).isEqualTo("GMS_DAILY_LIMIT");
		assertThat(view.nextAction()).isEqualTo(DocumentProcessingView.NextAction.DIRECT_INPUT);
		assertThat(view.directInputSection()).isEqualTo("PERFORMANCE");

		var refused = new DocumentRepository.LatestRun(UUID.randomUUID(), "FAILED", "GMS_CALL_ESTIMATE_OVER_LIMIT", null,
			"PENDING");
		assertThat(DocumentProcessingView.of(DocumentType.CERTIFICATE, refused).status())
			.isEqualTo(DocumentProcessingView.Status.UNSUPPORTED);
	}

	@Test
	void transient_failure_keeps_existing_reprocess_action() {
		var run = new DocumentRepository.LatestRun(UUID.randomUUID(), "FAILED", "EXTRACTION_FAILED", null, "PENDING");
		assertThat(DocumentProcessingView.of(DocumentType.CERTIFICATE, run).nextAction())
			.isEqualTo(DocumentProcessingView.NextAction.REPROCESS);
	}
}
