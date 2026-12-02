package a509.sai42.company.document.processing;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import static a509.sai42.company.document.processing.DocumentProcessingReasons.DOCUMENT_TYPE_UNSUPPORTED;
import static a509.sai42.company.document.processing.DocumentProcessingReasons.FILE_FORMAT_UNSUPPORTED;
import static a509.sai42.company.document.processing.DocumentProcessingReasons.MODEL_CALL_LIMIT_REACHED;
import static a509.sai42.company.document.processing.DocumentProcessingReasons.NO_READABLE_TEXT;
import static a509.sai42.company.document.processing.DocumentProcessingReasons.OCR_UNAVAILABLE;
import static a509.sai42.company.document.processing.DocumentProcessingReasons.PARSE_FAILED;

import a509.sai42.company.document.processing.DocumentProcessingRepository.CandidateValue;
import a509.sai42.company.document.processing.DocumentProcessingRepository.ClaimedRun;
import a509.sai42.company.document.processing.DocumentProcessingRepository.Extracted;
import a509.sai42.company.document.processing.GmsBudget.Decision;
import a509.sai42.company.document.processing.GmsBudgetRepository.Reservation;
import a509.sai42.integration.ai.extraction.CompanyExtractionApiClient;
import a509.sai42.integration.ai.extraction.CompanyExtractionApiClient.ExtractionRequest;
import a509.sai42.integration.ai.extraction.CompanyExtractionApiClient.Options;
import a509.sai42.integration.ai.extraction.CompanyExtractionApiClient.Prepared;
import a509.sai42.integration.ai.extraction.CompanyExtractionApiClient.Stage;
import a509.sai42.integration.ai.extraction.CompanyExtractionApiClient.Target;
import a509.sai42.integration.ai.extraction.CompanyExtractionApiException;
import a509.sai42.integration.ai.gms.GmsResponsesClient;
import a509.sai42.integration.ai.gms.GmsResponsesClient.Outcome;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
	* 파싱이 끝난 기업 문서에서 실적·인증 값 후보를 뽑는 단계(docs/ai/company-extraction.md). prepare → BE가 GMS 호출 → postprocess →
	* 078 필드 단위 후보 저장. 후보는 사용자 확인 전까지 프로필에 반영하지 않는다(121).
	* <ul>
	*   <li>자동 추출 미지원 종류(PORTFOLIO·FINANCIAL·OTHER): AI를 부르지 않고 DOCUMENT_TYPE_UNSUPPORTED. 문서는 PROCESSED(보관 정상)</li>
	*   <li>파싱으로 읽을 수 없는 문서: OCR_UNAVAILABLE(이미지, OCR 꺼짐)·FILE_FORMAT_UNSUPPORTED·NO_READABLE_TEXT·PARSE_FAILED.
	*       다시 해도 같으므로 재시도하지 않는다. 문서는 PROCESSED</li>
	*   <li>GMS 호출은 같은 문서·내용 버전에서 자동 재시도와 다시 처리(6.12C)를 합해 maxModelCalls번까지. 자동 재시도는 요청이 가지
	*       않은 연결 실패와 429(Retry-After를 따름)만 한다. 응답을 받아 보관한 뒤에는 GMS를 다시 부르지 않고 postprocess만 다시 한다</li>
	*   <li>횟수를 다 쓰면 MODEL_CALL_LIMIT_REACHED(직접 입력 안내), 문서는 PROCESSED. 횟수가 남은 채 실패하면 EXTRACTION_FAILED,
	*       문서는 PROCESSING_FAILED(사용자 재처리 대상)</li>
	* </ul>
	*/
@Component
class DocumentExtractionStep {

	private static final String EXTRACTION_FAILED = "EXTRACTION_FAILED";

	private static final Logger log = LoggerFactory.getLogger(DocumentExtractionStep.class);
	// 자동 추출 문서 종류 → AI 후보 종류
	private static final Map<String, String> CANDIDATE_TYPES = Map.of("PROJECT_EVIDENCE", "PROJECT",
		"CERTIFICATE", "CERTIFICATION");
	private static final Set<String> IMAGE_FORMATS = Set.of("PNG", "JPEG");
	// 3만 자를 넘으면 블록 단위로 잘라 보낸다(PARTIAL). 거절보다 일부라도 후보를 받는 쪽을 택했다
	private static final Options OPTIONS = new Options(null, "TRUNCATE_AT_BLOCK");

	private final ObjectProvider<CompanyExtractionApiClient> extractionClients;
	private final ObjectProvider<GmsResponsesClient> gmsClients;
	private final DocumentProcessingRepository runs;
	private final JsonMapper jsonMapper;
	private final ProcessingWrites writes;
	private final DocumentProcessingProperties properties;
	private final GmsBudget budget;

	DocumentExtractionStep(ObjectProvider<CompanyExtractionApiClient> extractionClients,
		ObjectProvider<GmsResponsesClient> gmsClients, DocumentProcessingRepository runs, JsonMapper jsonMapper,
		ProcessingWrites writes, DocumentProcessingProperties properties, GmsBudget budget) {
		this.extractionClients = extractionClients;
		this.gmsClients = gmsClients;
		this.runs = runs;
		this.jsonMapper = jsonMapper;
		this.writes = writes;
		this.properties = properties;
		this.budget = budget;
	}

	/** 추출 스위치가 켜져 있고 AI 추출 클라이언트와 GMS 키가 모두 있어야 동작한다. 아니면 파싱까지만 하고 추출은 그 뒤 이어서 한다. */
	boolean available() {
		return properties.extractionEnabled() && extractionClients.getIfAvailable() != null
			&& gmsClients.getIfAvailable() != null;
	}

	void process(ClaimedRun run) {
		String unreadable = unreadableReason(run);
		if (unreadable != null) {
			skip(run, unreadable);
			return;
		}
		if (!CANDIDATE_TYPES.containsKey(run.documentType())) {
			skip(run, DOCUMENT_TYPE_UNSUPPORTED);
			return;
		}
		try {
			extract(run);
		} catch (CompanyExtractionApiException e) {
			String securityReason = DocumentProcessingReasons.securityReason(e.code());
			if (securityReason != null) {
				writes.write(() -> close(run, securityReason,
					DocumentProcessingReasons.MASKING_UNSUPPORTED.equals(securityReason) ? "NOT_EXECUTED" : "FAILED", "PROCESSED"));
			} else if (e.retryable()) {
				retryLater(run);
			} else {
				log.info("기업 문서 값 추출 거절 runId={} code={}", run.runId(), e.code());
				writes.write(() -> fail(run, e.code()));
			}
		}
	}

	private void extract(ClaimedRun run) {
		ExtractionRequest request = ExtractionRequest.of(run.runId().toString(),
			new Target(run.companyId().toString(), run.documentId().toString(), run.contentVersion(),
				run.parseResultId(), run.fileHash(), run.documentType()),
			List.of(CANDIDATE_TYPES.get(run.documentType())),
			jsonMapper.readTree(runs.parsedDocument(run.runId())), OPTIONS).withCompletionFields();
		Stage stage;
		if (run.hasModelResponse()) {
			// GMS 응답은 이미 받았다: postprocess만 다시 한다(비용 다시 들지 않음). 정산이 멈췄으면 이어서 한다
			JsonNode saved = jsonMapper.readTree(runs.modelResponse(run.runId()));
			this.budget.settleSaved(runs.modelCallId(run.runId()), saved);
			stage = new Stage("RESPONDED", null, run.modelRequestSha256(), saved);
		} else {
			if (run.modelCallsUsed() >= properties.maxModelCalls()) {
				skip(run, MODEL_CALL_LIMIT_REACHED);
				return;
			}
			Prepared prepared = extractionClients.getObject().prepare(request);
			if (!prepared.ready()) {
				skip(run, "MASKING_UNSUPPORTED".equals(prepared.reason())
					? DocumentProcessingReasons.MASKING_UNSUPPORTED : NO_READABLE_TEXT);
				return;
			}
			// 예상 비용 예약과 호출 수 세기를 한 트랜잭션으로 한다(하루·누적·호출 1번·같은 파일 한도). 못 하면 보내지 않는다.
			// 호출 전에 센다: 결과를 모르는 호출(응답 전 종료·기록 실패)도 1번으로 남는다
			Decision budget = this.budget.reserve(run, prepared.modelRequest(), writes.now(),
				() -> runs.reserveModelCall(run, properties.maxModelCalls()));
			if (budget.refuseCode() != null) {
				skip(run, budget.refuseCode());
				return;
			}
			if (budget.waitReason() != null) {
				writes.write(() -> runs.waitForBudget(run, budget.waitReason(), budget.retryAt()));
				return;
			}
			if (budget.reservation() == null) {
				log.info("GMS 호출 수를 세지 못해 보내지 않음(점유를 잃었거나 호출 수 한도) runId={}", run.runId());
				return;
			}
			int total = run.modelCallsUsed() + 1;
			Outcome outcome = gmsClients.getObject().callProtected(prepared);
			Reservation reservation = budget.reservation();
			if (!outcome.responded()) {
				this.budget.settle(reservation, outcome);
				onModelFailure(run, total, outcome);
				return;
			}
			// 원응답·호출 ID를 먼저 보관하고 정산한다. 정산이 실패해도 다시 잡을 때 GMS를 다시 부르지 않고 정산만 이어서 한다.
			// 보관이 실패해도 정산은 한다(비용은 남는다)
			boolean recorded;
			try {
				recorded = writes.write(() -> runs.recordModelResponse(run, prepared.requestSha256(),
					jsonMapper.writeValueAsString(outcome.response()), reservation.callId()));
			} catch (RuntimeException e) {
				try {
					this.budget.settle(reservation, outcome);
				} catch (RuntimeException settleFailure) {
					// 원래 원인(보관 실패)을 가리지 않는다
					e.addSuppressed(settleFailure);
				}
				throw e;
			}
			this.budget.settle(reservation, outcome);
			if (!recorded) {
				return;
			}
			stage = new Stage("RESPONDED", null, prepared.requestSha256(), outcome.response());
		}
		JsonNode result = extractionClients.getObject().postprocess(request, stage);
		List<CandidateValue> values = candidateValues(result);
		Extracted extracted = new Extracted(result.path("overallStatus").asString(),
			result.path("resultContentSha256").asString(null), countCandidates(result),
			result.path("versions").path("model").asString(null), result.path("versions").path("promptVersion")
			.asString(null));
		writes.write(() -> runs.completeExtraction(run, extracted, values, writes.now()));
	}

	// 횟수는 호출 전에 이미 셌다. 다 썼으면 직접 입력 안내, 다시 보낼 만하면 대기(누적 호출 수 기준), 아니면 처리 실패
	private void onModelFailure(ClaimedRun run, int total, Outcome outcome) {
		log.info("GMS 호출 실패 runId={} total={} failure={} status={}", run.runId(), total, outcome.failure(),
			outcome.httpStatus());
		writes.write(() -> {
			if (total >= properties.maxModelCalls()) {
				return close(run, MODEL_CALL_LIMIT_REACHED, "NOT_EXECUTED", "PROCESSED");
			}
			if (outcome.retryable()) {
				return runs.reschedule(run, properties.retryAt(writes.now(), total, outcome.retryAfter()));
			}
			return fail(run, EXTRACTION_FAILED);
		});
	}

	// AI 일시 장애: 처리 제한 시간 안이면 잠시 뒤 다시 한다
	private void retryLater(ClaimedRun run) {
		Instant now = writes.now();
		writes.write(() -> properties.timedOut(run.startedAt(), now) ? fail(run, EXTRACTION_FAILED)
			: runs.reschedule(run, now.plus(properties.pollInterval())));
	}

	// 추출 실패: 문서는 처리 실패(사용자 재처리 대상)
	private boolean fail(ClaimedRun run, String errorCode) {
		return close(run, errorCode, "FAILED", "PROCESSING_FAILED");
	}

	// 자동 추출을 하지 않고 끝낸다. 보관은 정상이라 문서는 처리 완료(화면은 "자동 추출 미지원 → 직접 입력")
	private void skip(ClaimedRun run, String reason) {
		writes.write(() -> close(run, reason, "NOT_EXECUTED", "PROCESSED"));
	}

	private boolean close(ClaimedRun run, String errorCode, String extractionStatus, String documentStatus) {
		if (!runs.close(run, "FAILED", errorCode, extractionStatus, writes.now())) {
			return false;
		}
		runs.markDocument(run.documentId(), documentStatus);
		return true;
	}

	// 파싱 결과로 이미 알 수 있는 "읽을 수 없음". PNG·JPEG의 형식 미지원은 OCR이 꺼져 있다는 뜻이다(AI ocr.md)
	private static String unreadableReason(ClaimedRun run) {
		return switch (run.parseDocumentStatus()) {
			case "UNSUPPORTED_FORMAT" -> IMAGE_FORMATS.contains(run.fileFormat()) ? OCR_UNAVAILABLE
				: FILE_FORMAT_UNSUPPORTED;
			case "NO_TEXT" -> NO_READABLE_TEXT;
			case "PARSE_FAILED" -> PARSE_FAILED;
			default -> null;
		};
	}

	// 후보 수 = 종류별 candidateCount 합(정상 0건이면 0)
	private static int countCandidates(JsonNode result) {
		int count = 0;
		for (JsonNode status : result.path("typeStatuses")) {
			count += status.path("candidateCount").asInt(0);
		}
		return count;
	}

	// 후보의 필드마다 078 한 행
	private List<CandidateValue> candidateValues(JsonNode result) {
		List<CandidateValue> values = new ArrayList<>();
		int order = 0;
		for (JsonNode candidate : result.path("candidates")) {
			String candidateId = candidate.path("candidateId").asString();
			String type = candidate.path("type").asString();
			for (Map.Entry<String, JsonNode> field : candidate.path("fields").properties()) {
				JsonNode node = field.getValue();
				Map<String, Object> proposed = new LinkedHashMap<>();
				proposed.put("value", node.get("value"));
				proposed.put("fieldStatus", node.path("status").asString(null));
				proposed.put("reviewReasons", node.get("reviewReasons"));
				proposed.put("rejectedReason", node.path("rejectedReason").asString(null));
				proposed.put("candidateId", candidateId);
				proposed.put("candidateStatus", candidate.path("status").asString(null));
				JsonNode evidence = node.path("evidence");
				String fieldCandidateId = node.path("fieldCandidateId").asString(candidateId + "." + field.getKey());
				values.add(new CandidateValue(type + "." + field.getKey(), order,
					jsonMapper.writeValueAsString(proposed), node.path("sourceText").asString(null),
					evidence.isObject() ? jsonMapper.writeValueAsString(evidence) : "{}",
					candidate.path("proposalStatus").asString("PROPOSED"), fieldCandidateId));
			}
			order++;
		}
		return values;
	}
}
