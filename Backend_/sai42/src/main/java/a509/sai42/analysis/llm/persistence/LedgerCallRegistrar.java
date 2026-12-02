package a509.sai42.analysis.llm.persistence;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcOperations;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.llm.api.CanonicalHashing;
import a509.sai42.analysis.llm.api.EvidenceDomain;
import a509.sai42.analysis.llm.api.EvidenceRef;

/**
 * 원장 CALL 등록값과 시도 번호를 만든다(11-11, 운영 {@code Bindings}). 등록값은 원장 REGISTER가 받는 닫힌 키만 담는다:
 * {@code analysisId, stage, inputHash, inputChecksum, manifestChecksum, manifestJson, manifestCanonicalText, sourceRefs}
 * (+ 채점이면 {@code planRowId}). 실행 구성 본문은 {@link CanonicalHashing} 정규 문자열이라 체크섬이 그 문자열의 SHA-256과 같다.
 * <p>
 * 시도 번호: 이 요청 ID의 CALL이 없으면 1, 마지막 시도가 송신 전 실패(FAILED_NOT_SENT)이거나 비용 승인된 재송신이면 다음 번호,
 * 그 밖에는 마지막 번호 그대로다(같은 시도를 다시 등록하면 원장이 기존 행을 돌려주고, 송신 전이 아니면 워커가 보내지 않는다).
 * 원장 worker 연결로 읽는다.
 */
public final class LedgerCallRegistrar {

	/** 분석이 고정한 값(101): 입력 해시와 프로필 판. */
	public record Fixed(UUID analysisId, String inputHash, UUID profileRevisionId) {
		public Fixed {
			Objects.requireNonNull(analysisId);
			Objects.requireNonNull(profileRevisionId);
			if (inputHash == null || !inputHash.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("inputHash");
		}
	}

	private final JdbcOperations jdbc;
	private final JsonMapper json;

	public LedgerCallRegistrar(JdbcOperations jdbc, JsonMapper json) {
		this.jdbc = Objects.requireNonNull(jdbc);
		this.json = Objects.requireNonNull(json);
	}

	/**
	 * @param manifest 이 호출의 실행 구성(레코드). 정규 문자열과 체크섬을 여기서 만든다
	 * @param planId   채점이면 고정 계획 ID(원장 PLAN 행을 찾아 {@code planRowId}로 넣음), 아니면 null
	 */
	public JsonNode registration(Fixed fixed, AssessmentFailure.Stage stage, String inputChecksum, Object manifest,
		Collection<EvidenceRef> evidence, UUID planId) {
		Objects.requireNonNull(fixed);
		Objects.requireNonNull(stage);
		Objects.requireNonNull(manifest);
		if (inputChecksum == null || !inputChecksum.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("inputChecksum");
		String text = CanonicalHashing.canonicalJson(manifest);
		ObjectNode node = json.createObjectNode();
		node.put("analysisId", fixed.analysisId().toString());
		node.put("stage", stage.name());
		node.put("inputHash", fixed.inputHash());
		node.put("inputChecksum", inputChecksum);
		node.put("manifestChecksum", CanonicalHashing.sha256(manifest));
		node.set("manifestJson", json.readTree(text));
		node.put("manifestCanonicalText", text);
		node.set("sourceRefs", sourceRefs(fixed, evidence));
		if (planId != null) node.put("planRowId", planRow(fixed.analysisId(), planId).toString());
		return node;
	}

	/**
	 * 입력 체크섬을 호출하는 쪽이 채우는 등록값(9.6: AI가 준비한 모델 요청 지문을 입력 체크섬으로 쓴다). 계획은 참조하지 않는다.
	 */
	public JsonNode baseRegistration(Fixed fixed, AssessmentFailure.Stage stage, Object manifest, Collection<EvidenceRef> evidence) {
		var node = (ObjectNode) registration(fixed, stage, "0".repeat(64), manifest, evidence, null);
		node.remove("inputChecksum");
		return node;
	}

	/** 원장이 확인하는 출처 참조: 프로필 판, 실은 기업 근거(056 ID), 근거 조각 참조. */
	JsonNode sourceRefs(Fixed fixed, Collection<EvidenceRef> evidence) {
		var refs = new TreeSet<EvidenceRef>(evidence == null ? List.of() : evidence);
		var companyIds = new TreeSet<String>();
		var items = json.createArrayNode();
		for (var ref : refs) {
			if (ref.domain() == EvidenceDomain.COMPANY) companyIds.add(ref.evidenceId().toString());
			items.addObject().put("domain", ref.domain().name()).put("evidenceId", ref.evidenceId().toString())
				.put("fragmentId", ref.fragmentId()).put("textSha256", ref.textSha256());
		}
		ObjectNode root = json.createObjectNode();
		root.put("schema_version", 1);
		ObjectNode profile = root.putObject("companyProfile");
		profile.put("revisionId", fixed.profileRevisionId().toString());
		var ids = profile.putArray("revisionEvidenceIds");
		companyIds.forEach(ids::add);
		root.set("evidence", items);
		root.putArray("resources");
		return root;
	}

	private UUID planRow(UUID analysisId, UUID planId) {
		List<UUID> rows = jdbc.queryForList("SELECT id FROM analysis_llm_ledger WHERE kind='PLAN' AND analysis_id=? AND plan_id=?",
			UUID.class, analysisId, planId);
		if (rows.size() != 1) {
			throw new AssessmentFailure(AssessmentFailure.Stage.SCORING, AssessmentFailure.Kind.PLAN_NOT_READY,
				"PLAN_NOT_REGISTERED: the scoring plan is not registered in the ledger");
		}
		return rows.getFirst();
	}

	/** 이 요청 ID로 쓸 시도(위 규칙). */
	public LlmLedgerCommands.Attempt attempt(UUID requestId) {
		Objects.requireNonNull(requestId);
		// worker 역할에 열린 칸(id·attempt_no·transport_status)만 직접 읽는다(recovery_approval_json은 열려 있지 않다)
		List<Map<String, Object>> rows = jdbc.queryForList("""
			SELECT id, attempt_no, transport_status
			FROM analysis_llm_ledger WHERE request_id=? AND kind='CALL' ORDER BY attempt_no DESC LIMIT 1
			""", requestId);
		if (rows.isEmpty()) return new LlmLedgerCommands.Attempt(requestId, 1);
		var last = rows.getFirst();
		int number = ((Number) last.get("attempt_no")).intValue();
		boolean next = "FAILED_NOT_SENT".equals(last.get("transport_status")) || "UNKNOWN".equals(last.get("transport_status")) && approvedReplay((UUID) last.get("id"));
		return new LlmLedgerCommands.Attempt(requestId, next ? number + 1 : number);
	}

	/**
	 * 비용 승인된 재송신인지: 송신 뒤 불명(UNKNOWN)인 시도만 승인 대상이라 그때만 원장 읽기 함수(권한·출처 확인)로 승인 칸을 본다.
	 * 읽을 수 없으면(차단·출처 사용 불가) 승인 없음으로 보고 같은 시도를 돌려준다 — 원장 등록·점유가 그 시도를 다시 보내지 않는다.
	 */
	private boolean approvedReplay(UUID rowId) {
		try {
			String row = jdbc.queryForObject("SELECT sp_be3_llm_read_call(?::uuid)::text", String.class, rowId);
			return row != null && json.readTree(row).path("recovery_approval_json").isObject();
		} catch (RuntimeException unreadable) {
			return false;
		}
	}
}
