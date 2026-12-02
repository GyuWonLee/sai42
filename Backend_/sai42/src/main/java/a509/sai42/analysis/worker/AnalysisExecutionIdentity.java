package a509.sai42.analysis.worker;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 분석 하나의 유료 호출 식별자와 실행 구성(11-11). 입력 고정 때 101 {@code fixed_input_json.execution}에 남기고, 유료 단계는
 * 이 값으로만 원장 CALL을 등록한다. 재시작·재점유가 같은 요청 ID를 쓰므로 원장이 같은 호출로 알아보고(시도 번호만 바뀜),
 * 배포로 실행 구성이 바뀌면 체크섬이 달라 유료 호출 전에 보류된다.
 * <p>
 * 요청 ID는 점유 항목 ID와 요청 순번으로 정해진다(같은 항목의 입력 고정 재시도가 같은 초안을 돌려받게).
 */
public record AnalysisExecutionIdentity(UUID extractionRequestId, UUID classificationRequestId, UUID scoringRequestId,
	String criteriaCatalogVersion, String classificationPolicyVersion, String rubricVersion, String manifestChecksum) {

	public AnalysisExecutionIdentity {
		Objects.requireNonNull(extractionRequestId);
		Objects.requireNonNull(classificationRequestId);
		Objects.requireNonNull(scoringRequestId);
		for (String value : new String[] {criteriaCatalogVersion, classificationPolicyVersion, rubricVersion}) {
			if (value == null || value.isBlank()) throw new IllegalArgumentException("Execution versions are required");
		}
		if (manifestChecksum == null || !manifestChecksum.matches("[0-9a-f]{64}")) {
			throw new IllegalArgumentException("A lower-case SHA-256 manifest checksum is required");
		}
	}

	/** 점유 항목·요청 순번으로 정한 요청 ID와 실행 구성. */
	public static AnalysisExecutionIdentity forItem(UUID itemId, long requestSequence, String criteriaCatalogVersion,
		String classificationPolicyVersion, String rubricVersion, String manifestChecksum) {
		Objects.requireNonNull(itemId);
		return new AnalysisExecutionIdentity(id("extraction", itemId, requestSequence), id("classification", itemId, requestSequence),
			id("scoring", itemId, requestSequence), criteriaCatalogVersion, classificationPolicyVersion, rubricVersion, manifestChecksum);
	}

	private static UUID id(String stage, UUID itemId, long requestSequence) {
		return UUID.nameUUIDFromBytes(("be3:analysis-call:" + stage + ":" + itemId + ":" + requestSequence).getBytes(StandardCharsets.UTF_8));
	}

	/** 101 고정 입력에 남기는 모양. */
	Map<String, Object> toJson() {
		Map<String, Object> json = new LinkedHashMap<>();
		json.put("extractionRequestId", extractionRequestId.toString());
		json.put("classificationRequestId", classificationRequestId.toString());
		json.put("scoringRequestId", scoringRequestId.toString());
		json.put("criteriaCatalogVersion", criteriaCatalogVersion);
		json.put("classificationPolicyVersion", classificationPolicyVersion);
		json.put("rubricVersion", rubricVersion);
		json.put("manifestChecksum", manifestChecksum);
		return json;
	}
}
