package a509.sai42.company.document.processing;

import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import a509.sai42.company.document.processing.DocumentProcessingRepository.ClaimedRun;
import a509.sai42.integration.ai.extraction.CompanyExtractionApiClient;
import a509.sai42.integration.ai.extraction.CompanyExtractionApiException;
import a509.sai42.integration.ai.gms.GmsResponsesClient;
import tools.jackson.databind.json.JsonMapper;

/** No database: security rejection must precede both paid reservation and provider dispatch. */
class DocumentSecurityStepUnitTest {
	@Test
	void masking_refusal_never_reserves_or_sends_and_is_not_retried() throws Exception {
		check("MASKING_UNSUPPORTED", false);
		check("SECURITY_UNCLASSIFIED_INPUT", true);
		check("TRANSMISSION_SECURITY_REJECTED", true);
	}

	private void check(String code, boolean exception) {

		var client=mock(CompanyExtractionApiClient.class);var gms=mock(GmsResponsesClient.class);
		var runs=mock(DocumentProcessingRepository.class);var writes=mock(ProcessingWrites.class);
		var properties=mock(DocumentProcessingProperties.class);var run=mock(ClaimedRun.class);
		when(run.runId()).thenReturn(UUID.randomUUID());when(run.companyId()).thenReturn(UUID.randomUUID());
		when(run.documentId()).thenReturn(UUID.randomUUID());when(run.documentType()).thenReturn("PROJECT_EVIDENCE");
		when(run.parseDocumentStatus()).thenReturn("PARSED");when(run.fileFormat()).thenReturn("PDF");
		when(run.parseResultId()).thenReturn("synthetic-parse");when(run.fileHash()).thenReturn("a".repeat(64));
		when(run.contentVersion()).thenReturn(1L);when(properties.maxModelCalls()).thenReturn(3);
		when(runs.parsedDocument(run.runId())).thenReturn("{}");
		when(writes.write(any())).thenAnswer(call -> ((java.util.function.BooleanSupplier) call.getArgument(0)).getAsBoolean());
		when(runs.close(any(), anyString(), anyString(), anyString(), any())).thenReturn(true);
		if (exception) when(client.prepare(any())).thenThrow(new CompanyExtractionApiException(422,code,false,"송신 차단"));
		else when(client.prepare(any())).thenReturn(new CompanyExtractionApiClient.Prepared("NOT_EXECUTED", code, null, null, null, null,
			"company-structured-ko-1.0", "company-model-request-v1"));
		var beans=new StaticListableBeanFactory();beans.addBean("extraction",client);beans.addBean("gms",gms);
		var step=new DocumentExtractionStep(beans.getBeanProvider(CompanyExtractionApiClient.class),
			beans.getBeanProvider(GmsResponsesClient.class),runs,JsonMapper.builder().build(),writes,properties,null);
		step.process(run);
		verify(client).prepare(argThat(request ->
			"company-fields-local-0.2".equals(request.versions().fieldSetVersion())
			&& "company-extract-ko-0.4-completion-validity1".equals(request.versions().promptVersion())));
		verifyNoInteractions(gms);
		verify(runs,never()).reserveModelCall(any(),anyInt());verify(runs,never()).reschedule(any(),any());
		String reason = DocumentProcessingReasons.securityReason(code);
		verify(runs).close(eq(run), eq("FAILED"), eq(reason),
			eq("MASKING_UNSUPPORTED".equals(reason) ? "NOT_EXECUTED" : "FAILED"), any());
		verify(runs).markDocument(run.documentId(), "PROCESSED");
	}
}
