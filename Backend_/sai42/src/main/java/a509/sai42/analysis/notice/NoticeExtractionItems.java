package a509.sai42.analysis.notice;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import a509.sai42.analysis.llm.api.CanonicalHashing;
import tools.jackson.databind.JsonNode;

/**
 * 원문 추출 모드(11-17)의 공고 추출 결과(notice_llm_extractions.items_json). 서버가 모델 응답을 검증한 뒤 만든 값이며, 이 값만 분석 입력이 된다.
 * 항목 ID는 BE3가 추출 행 ID·종류·모델 지역 ID로 정한 UUID라(같은 추출이면 같은 ID) BE2 010·011·012 행과 겹치지 않는다.
 * 칸 이름은 DB 통합 뷰(V202611171000_03)가 읽는 이름과 같다: 규칙 {@code id·parentId·kind·logicalOperator·mandatory·order·comparison·
 * requiredValue·ruleType}, 평가 항목 {@code id·points}, 과업 {@code id}.
 */
public record NoticeExtractionItems(List<Criterion> criteria, List<Rule> eligibilityRules, List<Task> tasks, List<Citation> citations,
	List<String> unresolved) {

	public static final String SCHEMA_VERSION = "be3-notice-extraction/v1";

	public NoticeExtractionItems {
		criteria = List.copyOf(criteria);
		eligibilityRules = List.copyOf(eligibilityRules);
		tasks = List.copyOf(tasks);
		citations = List.copyOf(citations);
		unresolved = unresolved == null ? List.of() : List.copyOf(unresolved);
	}

	/** 공식 평가 항목. {@code stage}는 TECHNICAL·PRICE, {@code method}는 배점 있는 기술 잎만 QUALITATIVE·QUANTITATIVE(그 밖 null). */
	public record Criterion(UUID id, UUID parentId, String stage, String title, String detail, BigDecimal points, String unit, String method,
		String scoringMethodText, int order, List<UUID> citationIds) {
		public Criterion {
			Objects.requireNonNull(id);
			citationIds = List.copyOf(citationIds);
		}
	}

	/** 자격 규칙 노드. {@code ruleType}은 분류(category)와 같은 값이다(BE2 010 predicate_json.ruleType과 같은 자리). */
	public record Rule(UUID id, UUID parentId, String kind, String logicalOperator, String category, String requirement, boolean mandatory,
		String applicationScope, JsonNode comparison, JsonNode requiredValue, String ruleType, int order, List<UUID> citationIds) {
		public Rule {
			Objects.requireNonNull(id);
			citationIds = List.copyOf(citationIds);
		}
	}

	public record Task(UUID id, String purpose, String technology, String deliverables, String scope, int order, List<UUID> citationIds) {
		public Task {
			Objects.requireNonNull(id);
			citationIds = List.copyOf(citationIds);
		}
	}

	/** 원문 인용. {@code fileName}은 문서 목록의 원래 파일 이름(8.2 표시용). */
	public record Citation(UUID id, UUID documentId, String fileName, int page, String location, String quote) {
		public Citation {
			Objects.requireNonNull(id);
			Objects.requireNonNull(documentId);
		}
	}

	public String checksum() {
		return CanonicalHashing.sha256(this);
	}

	/** 추출 행 안에서 항목 ID를 정한다(같은 추출·같은 지역 ID면 같은 UUID). */
	public static UUID itemId(UUID extractionId, String kind, String localId) {
		return UUID.nameUUIDFromBytes(("be3:notice-extraction:" + extractionId + ":" + kind + ":" + localId)
			.getBytes(java.nio.charset.StandardCharsets.UTF_8));
	}
}
