package a509.sai42.analysis.taskfit.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * AI 전달 묶음 357(11-11)의 9.6 스펙({@code contract/spec.json}, AI {@code /internal/v1/task-matches/spec} 응답)과 BE3 구현이 맞는지.
 * 같은 묶음의 요청·응답·송신 바이트 표본 12개는 이 저장소 표본과 바이트 단위로 같다(SHA-256 대조, 11-11).
 */
class TaskMatchSpecAlignmentTest {

	JsonNode spec() throws Exception {
		try (InputStream in = getClass().getResourceAsStream("/contracts/ai-task-match-1.2/contract/spec.json")) {
			return new JsonMapper().readTree(in);
		}
	}

	@Test
	void AI_스펙의_버전과_근거_출처_대응이_BE3와_같다() throws Exception {
		var spec = spec();
		assertThat(spec.path("schemaVersion").asString()).isEqualTo(TaskMatchWire.SCHEMA_VERSION);
		assertThat(spec.path("defaultBeConsumerSchema").asString()).isEqualTo(TaskMatchWire.SCHEMA_VERSION);
		assertThat(spec.path("promptVersion").asString()).isEqualTo("task-match-prompt-1.2-secure1");
		// 송신은 BE 원장만(AI는 GMS를 부르지 않고 재시도하지 않음) — LedgerTaskMatchClient 구조와 같다
		assertThat(spec.path("callPolicy").asString()).isEqualTo("BE_LEDGER_ONLY_NO_AI_SEND_OR_RETRY");
		assertThat(spec.path("modelCalls").asInt()).isZero();
		// 과업 근거 상태 → 근거 출처·대체 사유(TaskMatchClient.EvidenceSource·FALLBACK_ADOPTION_HAS_NO_013)
		var areas = spec.path("areaTaskEvidenceState");
		assertThat(areas.path("ADOPTED_013").path("evidenceSource").asString()).isEqualTo(TaskMatchClient.EvidenceSource.ADOPTED_013.name());
		assertThat(areas.path("ADOPTED_013").path("evidenceFallbackReason").isNull()).isTrue();
		assertThat(areas.path("ADOPTION_HAS_NO_013").path("evidenceSource").asString())
			.isEqualTo(TaskMatchClient.EvidenceSource.EXTRACTION_CITATION.name());
		assertThat(areas.path("ADOPTION_HAS_NO_013").path("evidenceFallbackReason").asString())
			.isEqualTo(TaskMatchClient.FALLBACK_ADOPTION_HAS_NO_013);
		// 근거 없는 과업은 준비 전에 보류(LedgerTaskMatchClient TASK_EVIDENCE_EMPTY), 가중치는 AI가 쓰지 않음(BE3가 집계)
		assertThat(spec.path("emptyTaskEvidence").asString()).isEqualTo("HOLD_BEFORE_PREPARE");
		assertThat(spec.path("weightsUsed").asBoolean()).isFalse();
		assertThat(spec.path("legacyHttpGeneration").asString()).isEqualTo("BLOCKED");
	}
}
