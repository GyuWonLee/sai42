package a509.sai42.company.document;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import a509.sai42.company.document.DocumentRepository.CandidateRow;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 문서 상세(6.12-1)의 값 후보 목록. 078은 필드 하나가 한 행이라 AI 후보(실적 1건·인증 1건) 단위로 묶는다. 회원은 후보 단위로
 * 확인하고(6.13), 확인 기록(079)은 그 후보의 행 중 하나에 붙는다. 그래서 후보 안 어느 행이든 확인 기록이 있으면 그 후보의 결과다.
 *
 * @param extractionId       처리 시도 ID(= processing.processingJobId)
 * @param confirmationStatus PENDING·PARTIALLY_CONFIRMED·CONFIRMED
 */
public record DocumentExtractionView(UUID extractionId, String confirmationStatus, List<Candidate> candidates) {

	/**
	 * @param candidateId   AI 후보 ID(6.13 decisions[].candidateId)
	 * @param type          PROJECT·CERTIFICATION
	 * @param aiStatus      AI 후보 상태(예: AI_DRAFT)
	 * @param decidable     확인할 수 있는 후보인지. AI가 거절한 후보(INVALID)는 false
	 * @param decision      이미 정한 결과(ACCEPT·CORRECT·REJECT). 정하기 전이면 null
	 * @param profileItemId 확인으로 만든 보완 항목 ID(6.11 항목 ID). 없으면 null
	 * @param fields        AI 필드 이름(projectName 등) → 값과 근거
	 */
	public record Candidate(String candidateId, String type, String aiStatus, boolean decidable, String decision,
							UUID profileItemId, Map<String, Field> fields) {
	}

	/**
	 * @param value         AI가 읽은 값. 못 읽었으면 null
	 * @param fieldStatus   EXTRACTED·UNRESOLVED·REJECTED 등 AI 필드 상태
	 * @param sourceText    근거 문장. 없으면 null
	 * @param evidence      근거 위치(spanKey·blockId 등). 없으면 null
	 * @param reviewReasons 확인할 때 볼 사유(AI)
	 */
	public record Field(JsonNode value, String fieldStatus, String sourceText, JsonNode evidence,
						JsonNode reviewReasons, String rejectedReason) {
	}

	static DocumentExtractionView of(UUID extractionId, String confirmationStatus, List<CandidateRow> rows,
		JsonMapper jsonMapper) {
		// 행 순서(item_order)를 지키며 AI 후보 ID로 묶는다
		Map<String, List<Parsed>> byCandidate = rows.stream().map(row -> new Parsed(row,
				jsonMapper.readTree(row.proposedJson()), jsonMapper.readTree(row.locationJson())))
			.collect(Collectors.groupingBy(Parsed::candidateId, LinkedHashMap::new, Collectors.toList()));
		return new DocumentExtractionView(extractionId, confirmationStatus,
			byCandidate.entrySet().stream().map(group -> candidate(group.getKey(), group.getValue())).toList());
	}

	private static Candidate candidate(String candidateId, List<Parsed> group) {
		Parsed first = group.getFirst();
		CandidateRow reviewed = group.stream().map(Parsed::row).filter(row -> row.reviewResult() != null)
			.findFirst().orElse(null);
		Map<String, Field> fields = new LinkedHashMap<>();
		group.forEach(parsed -> fields.put(parsed.fieldName(), parsed.field()));
		return new Candidate(candidateId, first.type(), first.proposed().path("candidateStatus").asString(null),
			"PROPOSED".equals(first.row().proposalStatus()), reviewed == null ? null : reviewed.reviewResult(),
			reviewed == null ? null : reviewed.profileItemId(), fields);
	}

	private static JsonNode orNull(JsonNode node) {
		return node.isMissingNode() || node.isNull() ? null : node;
	}

	// 078 한 행과 읽어 둔 JSON. field_code는 후보 종류.필드 이름(예: PROJECT.projectName)
	private record Parsed(CandidateRow row, JsonNode proposed, JsonNode location) {

		String candidateId() {
			return proposed.path("candidateId").asString(row.candidateId());
		}

		String type() {
			return row.fieldCode().substring(0, row.fieldCode().indexOf('.'));
		}

		String fieldName() {
			return row.fieldCode().substring(row.fieldCode().indexOf('.') + 1);
		}

		Field field() {
			return new Field(orNull(proposed.path("value")), proposed.path("fieldStatus").asString(null),
				row.rawText(), location.isEmpty() ? null : location, orNull(proposed.path("reviewReasons")),
				proposed.path("rejectedReason").asString(null));
		}
	}
}
