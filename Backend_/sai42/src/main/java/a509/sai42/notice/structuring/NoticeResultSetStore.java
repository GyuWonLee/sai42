package a509.sai42.notice.structuring;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.entity.IdGenerator;
import tools.jackson.databind.json.JsonMapper;

/**
 * 공고 구조화 결과 세트(R) 저장소 — DB-03 2부 M1(BE3 11-06 확정). DB 함수({@code fn_be2_*_result_set})만 거쳐 쓴다.
 *
 * <ul>
 *   <li>시도: 015 PROCESSING {@code NOTICE_STRUCTURING}(문서 없음). 버전별 attempt_no 1부터, 실행 중(QUEUED·PROCESSING)은 1건.
 *       시도 시작 때 요청 manifest(입력 키·지문)를 {@code input_refs_json}에 고정한다.</li>
 *   <li>R: ANNOUNCEMENT FINALIZED 003에만. 신청 단위는 부모 R을 따른다(A안). 열기 → 항목 기록 → 봉인(또는 버림).
 *       봉인 뒤에는 R과 하위 행 모두 바뀌지 않는다(DB 트리거).</li>
 *   <li>같은 AI resultId 재수신: 같은 지문이면 기존 R을 돌려주고, 다른 지문이면 DB가 거절한다.</li>
 * </ul>
 */
@Service
public class NoticeResultSetStore {

	public static final String RUN_TYPE = "NOTICE_STRUCTURING";

	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper jsonMapper;

	public NoticeResultSetStore(NamedParameterJdbcTemplate jdbc, JsonMapper jsonMapper) {
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
	}

	/** 공고 구조화 시도 시작(QUEUED). 이미 실행 중인 시도가 있으면 DB UNIQUE가 거절한다. */
	@Transactional
	public Attempt startAttempt(UUID revisionId, String policyVersion, List<InputRef> manifest, Instant requestedAt) {
		Objects.requireNonNull(revisionId, "revisionId");
		Integer attemptNo = jdbc.queryForObject("""
			SELECT COALESCE(max(attempt_no), 0) + 1 FROM processing_run
			WHERE opportunity_revision_id = :rev AND event_type = 'PROCESSING' AND document_id IS NULL AND run_type = :type
			""", new MapSqlParameterSource("rev", revisionId).addValue("type", RUN_TYPE), Integer.class);
		List<Map<String, Object>> refs = new ArrayList<>();
		for (InputRef ref : manifest) {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("type", "NOTICE_INPUT");
			m.put("input_key", ref.inputKey());
			m.put("content_fingerprint", ref.contentFingerprint());
			refs.add(m);
		}
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO processing_run (id, opportunity_revision_id, event_type, run_type, run_status, policy_version,
			                            attempt_no, input_refs_json, created_at)
			VALUES (:id, :rev, 'PROCESSING', :type, 'QUEUED', :policy, :attempt, CAST(:refs AS jsonb), :at)
			""", new MapSqlParameterSource().addValue("id", id).addValue("rev", revisionId).addValue("type", RUN_TYPE)
			.addValue("policy", policyVersion).addValue("attempt", attemptNo)
			.addValue("refs", jsonMapper.writeValueAsString(refs)).addValue("at", Timestamp.from(requestedAt)));
		return new Attempt(id, attemptNo == null ? 1 : attemptNo);
	}

	/** QUEUED → PROCESSING(AI 작업 접수). 다른 상태면 false. */
	@Transactional
	public boolean markProcessing(UUID runId, String aiJobId, Instant startedAt) {
		return jdbc.update("""
			UPDATE processing_run SET run_status = 'PROCESSING', ai_job_id = :job, started_at = :at
			WHERE id = :id AND event_type = 'PROCESSING' AND run_type = :type AND run_status = 'QUEUED'
			""", new MapSqlParameterSource("id", runId).addValue("job", aiJobId).addValue("type", RUN_TYPE)
			.addValue("at", Timestamp.from(startedAt))) == 1;
	}

	/** 시도 종료(SUCCEEDED·FAILED·CANCELLED). 이미 끝났으면 false. */
	@Transactional
	public boolean finishAttempt(UUID runId, String status, Instant completedAt, String errorCode, String errorMessage) {
		if (!List.of("SUCCEEDED", "FAILED", "CANCELLED").contains(status)) {
			throw new IllegalArgumentException("시도 종료 상태가 아닙니다: " + status);
		}
		return jdbc.update("""
			UPDATE processing_run SET run_status = :status, completed_at = :at, error_code = :code, error_message = :message
			WHERE id = :id AND event_type = 'PROCESSING' AND run_type = :type AND run_status IN ('QUEUED', 'PROCESSING')
			""", new MapSqlParameterSource("id", runId).addValue("status", status).addValue("type", RUN_TYPE)
			.addValue("at", Timestamp.from(completedAt)).addValue("code", errorCode).addValue("message", errorMessage)) == 1;
	}

	/** R 열기 + 요청 입력(RI). 같은 AI resultId·같은 지문이면 기존 R id. */
	@Transactional
	public UUID open(UUID revisionId, UUID runId, SetSpec spec, List<Input> inputs) {
		Map<String, Object> set = new LinkedHashMap<>();
		set.put("id", IdGenerator.newId().toString());
		set.put("processor_kind", spec.processorKind());
		set.put("processor_version", spec.processorVersion());
		set.put("result_schema_version", spec.resultSchemaVersion());
		set.put("processing_identity_json", spec.processingIdentity());
		set.put("ai_result_id", spec.aiResultId());
		set.put("result_content_sha256", spec.resultContentSha256());
		List<Map<String, Object>> rows = new ArrayList<>();
		for (Input input : inputs) {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("input_key", input.inputKey());
			m.put("input_kind", input.inputKind());
			m.put("document_id", input.documentId() == null ? null : input.documentId().toString());
			m.put("parse_result_id", input.parseResultId() == null ? null : input.parseResultId().toString());
			m.put("api_call_id", input.apiCallId() == null ? null : input.apiCallId().toString());
			m.put("content_fingerprint", input.contentFingerprint());
			m.put("requested_scope_json", input.requestedScope());
			rows.add(m);
		}
		return jdbc.queryForObject("SELECT fn_be2_open_result_set(:rev, :run, CAST(:set AS jsonb), CAST(:inputs AS jsonb))",
			new MapSqlParameterSource("rev", revisionId).addValue("run", runId)
				.addValue("set", jsonMapper.writeValueAsString(set)).addValue("inputs", jsonMapper.writeValueAsString(rows)),
			UUID.class);
	}

	/** 입력별 결과·영역 상태·011 항목 기록(R이 OPEN일 때만). 기록한 011 행 수. */
	@Transactional
	public int storeItems(UUID resultSetId, List<Outcome> outcomes, List<Area> areas, List<Requirement> requirements) {
		List<Map<String, Object>> o = new ArrayList<>();
		for (Outcome outcome : outcomes) {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("input_key", outcome.inputKey());
			m.put("outcome_status", outcome.status());
			m.put("outcome_complete", outcome.complete());
			m.put("processed_scope_json", outcome.processedScope());
			o.add(m);
		}
		List<Map<String, Object>> a = new ArrayList<>();
		for (Area area : areas) {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("area", area.area());
			m.put("area_status", area.status());
			m.put("item_count", area.itemCount());
			a.add(m);
		}
		List<Map<String, Object>> r = new ArrayList<>();
		for (Requirement req : requirements) {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("id", req.id().toString());
			m.put("parent_id", req.parentId() == null ? null : req.parentId().toString());
			m.put("item_id", req.itemId());
			m.put("order", req.order());
			m.put("type", req.type());
			m.put("title", req.title());
			m.put("description", req.description());
			m.put("is_mandatory", req.mandatory());
			m.put("canonical_path", req.canonicalPath());
			m.put("requiredness", req.requiredness());
			m.put("required_condition", req.requiredCondition());
			r.add(m);
		}
		Integer count = jdbc.queryForObject("""
			SELECT fn_be2_store_result_set_items(:set, CAST(:o AS jsonb), CAST(:a AS jsonb), CAST(:r AS jsonb))
			""", new MapSqlParameterSource("set", resultSetId).addValue("o", jsonMapper.writeValueAsString(o))
			.addValue("a", jsonMapper.writeValueAsString(a)).addValue("r", jsonMapper.writeValueAsString(r)), Integer.class);
		return count == null ? 0 : count;
	}

	/**
	 * 010 자격 규칙·012 평가 항목·106 제출 서류를 R에 기록(M2, R이 OPEN일 때만). 행은 그 테이블 컬럼 이름의 맵(id 필수, 부모가 먼저)이고
	 * result_set_id·opportunity_revision_id·created_at은 DB 함수가 채운다. 기록한 행 수.
	 */
	@Transactional
	public int storeRows(UUID resultSetId, ItemTable table, List<Map<String, Object>> rows) {
		Integer count = jdbc.queryForObject("SELECT fn_be2_store_result_set_rows(:set, :table, CAST(:rows AS jsonb))",
			new MapSqlParameterSource("set", resultSetId).addValue("table", table.tableName())
				.addValue("rows", jsonMapper.writeValueAsString(rows)), Integer.class);
		return count == null ? 0 : count;
	}

	/**
	 * 013 근거 연결 쓰기(R OPEN일 때만, 봉인 전). 대상 행·009 소속은 DB 트리거가 검사한다.
	 */
	public int storeEvidence(UUID resultSetId, List<PostprocessEvidenceLinker.Link> links) {
		List<Map<String, Object>> rows = new ArrayList<>();
		for (var l : links) {
			Map<String, Object> row = new LinkedHashMap<>();
			row.put("id", l.id());
			row.put("evidence_span_id", l.evidenceSpanId());
			row.put("entity_type", l.entityType());
			row.put("entity_id", l.entityId());
			row.put("json_item_id", l.itemId());
			row.put("canonical_path", l.canonicalPath());
			row.put("link_role", l.linkRole());
			rows.add(row);
		}
		Integer count = jdbc.queryForObject("SELECT fn_be2_store_entity_evidence(:set, CAST(:rows AS jsonb))",
			new MapSqlParameterSource("set", resultSetId).addValue("rows", jsonMapper.writeValueAsString(rows)), Integer.class);
		return count == null ? 0 : count;
	}

	/** 공고 한 줄 요약(162) 저장. R이 OPEN일 때 한 번, 봉인 전에. 저장한 요약 id. */
	@Transactional
	public UUID storeSummary(UUID resultSetId, ResultSummary summary) {
		Map<String, Object> row = new LinkedHashMap<>();
		row.put("id", IdGenerator.newId());
		row.put("summary_status", summary.status());
		row.put("summary_text", summary.text());
		row.put("source_unit_keys", summary.sourceUnitKeys());
		row.put("human_review", summary.humanReview());
		return jdbc.queryForObject("SELECT fn_be2_store_result_summary(:set, CAST(:summary AS jsonb))",
			new MapSqlParameterSource("set", resultSetId).addValue("summary", jsonMapper.writeValueAsString(row)), UUID.class);
	}

	/** R에 붙는 기존 항목 테이블(M2). */
	public enum ItemTable {
		ELIGIBILITY_RULE("eligibility_rule"),
		EVALUATION_CRITERION("evaluation_criterion"),
		SUBMISSION_REQUIREMENT("submission_requirements");

		private final String tableName;

		ItemTable(String tableName) {
			this.tableName = tableName;
		}

		public String tableName() {
			return tableName;
		}
	}

	/** BE2 정규화기 R의 봉인 형식(BE3 입력 해시 봉투 sealSchemaVersion, BE3 공유 11-12). S2 채택은 형식 없는 R을 받지 않는다. */
	public static final String NORMALIZER_SEAL_SCHEMA = "notice-result-set-seal/be2-normalizer-v1";

	/** 정규화기 봉인({@link #NORMALIZER_SEAL_SCHEMA}). SEALED(이번에) / ALREADY_SEALED(같은 해시로 이미). */
	@Transactional
	public String seal(UUID resultSetId, String contentHash) {
		return seal(resultSetId, contentHash, NORMALIZER_SEAL_SCHEMA);
	}

	/** 형식 칸 없이 봉인(이전 방식). 옛 R을 흉내 내는 시험에만 쓴다 — 이렇게 봉인한 R은 S2가 채택하지 않는다. */
	@Transactional
	String sealWithoutSchema(UUID resultSetId, String contentHash) {
		return jdbc.queryForObject("SELECT fn_be2_seal_result_set(:set, :hash)",
			new MapSqlParameterSource("set", resultSetId).addValue("hash", contentHash), String.class);
	}

	/** 봉인하면서 봉인 형식을 남긴다(AI 구조화 R). 같은 해시라도 형식이 다르면 거절. */
	@Transactional
	public String seal(UUID resultSetId, String contentHash, String sealSchemaVersion) {
		return jdbc.queryForObject("SELECT fn_be2_seal_result_set(:set, :hash, :schema)",
			new MapSqlParameterSource("set", resultSetId).addValue("hash", contentHash).addValue("schema", sealSchemaVersion),
			String.class);
	}

	/** 버림(OPEN에서만). 이미 버려졌으면 false. */
	@Transactional
	public boolean discard(UUID resultSetId, String reason) {
		return Boolean.TRUE.equals(jdbc.queryForObject("SELECT fn_be2_discard_result_set(:set, :reason)",
			new MapSqlParameterSource("set", resultSetId).addValue("reason", reason), Boolean.class));
	}

	public record Attempt(UUID runId, int attemptNo) {
	}

	/** 시도 시작 때 고정하는 요청 manifest 한 줄. */
	public record InputRef(String inputKey, String contentFingerprint) {
	}

	/**
	 * @param processorKind BE2_NORMALIZER / AI_STRUCTURING(잠정)
	 * @param aiResultId    AI 결과면 resultId·결과 지문·시도가 모두 있어야 한다(DB CHECK)
	 */
	public record SetSpec(String processorKind, String processorVersion, String resultSchemaVersion,
						  Map<String, Object> processingIdentity, String aiResultId, String resultContentSha256) {
	}

	/** @param inputKind DOCUMENT / API_COMPONENT / BODY(잠정). 문서 P 입력이면 inputKey = "PARSE:" + parseResultId */
	public record Input(String inputKey, String inputKind, UUID documentId, UUID parseResultId, UUID apiCallId,
						String contentFingerprint, Map<String, Object> requestedScope) {
	}

	public record Outcome(String inputKey, String status, boolean complete, Map<String, Object> processedScope) {
	}

	public record Area(String area, String status, Integer itemCount) {
	}

	/**
	 * @param type              TASK / DELIVERABLE
	 * @param requiredness      MANDATORY / OPTIONAL / CONDITIONAL / UNKNOWN(AI가 값을 주기 전 기본). mandatory는 MANDATORY일 때만 true
	 * @param requiredCondition CONDITIONAL일 때 조건 원문(필수), 그 밖은 null
	 */
	public record Requirement(UUID id, UUID parentId, String itemId, int order, String type, String title,
							  String description, boolean mandatory, String canonicalPath, String requiredness,
							  String requiredCondition) {

		public Requirement {
			requiredness = requiredness == null ? "UNKNOWN" : requiredness;
		}

		/** 필수 여부를 모를 때(구조화 응답에 requiredness가 생기기 전). */
		public Requirement(UUID id, UUID parentId, String itemId, int order, String type, String title,
						   String description, boolean mandatory, String canonicalPath) {
			this(id, parentId, itemId, order, type, title, description, mandatory, canonicalPath, null, null);
		}
	}
}
