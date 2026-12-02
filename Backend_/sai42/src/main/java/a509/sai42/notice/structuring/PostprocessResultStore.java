package a509.sai42.notice.structuring;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.notice.structuring.NoticeResultSetStore.Input;
import a509.sai42.notice.structuring.NoticeResultSetStore.ItemTable;
import a509.sai42.notice.structuring.NoticeResultSetStore.Outcome;
import a509.sai42.notice.structuring.NoticeResultSetStore.SetSpec;
import a509.sai42.notice.structuring.PostprocessRequest.RequestedInput;
import a509.sai42.notice.structuring.PostprocessResponseValidator.Existing;
import a509.sai42.notice.structuring.PostprocessResponseValidator.Phase;
import a509.sai42.notice.structuring.PostprocessResponseValidator.Validated;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 구조화 실행기 ③-2: 검증을 통과한 FINAL 응답을 R로 저장하고 봉인한다(계약 9.2 소비 순서의 resultId 잠금·유일성 이후 단계).
 *
 * <ul>
 *   <li><b>resultId</b>: 같은 resultId의 R이 이미 있으면 같은 내용 지문이면 그 R을 그대로 쓰고(재수신 무시, 쓰기 없음),
 *       다르면 충돌({@code RESULT_ID_CONFLICT}). 유일성은 DB 부분 UNIQUE({@code uqx_notice_result_set_ai_result})가 최종 보장.</li>
 *   <li><b>RI</b>: 요청 RI 원본(키·종류·지문·필수 영역·범위) + 검증된 결과. DOCUMENT의 P는 {@code prs-…} 문자열로 찾은 P.id로 연결.
 *       BE가 채운 미처리 결과는 processedScope에 소비 진단을 남긴다.</li>
 *   <li><b>행</b>: {@link PostprocessResultMapper}. <b>근거</b>: {@link PostprocessEvidenceLinker}로 봉인 전에 009를 찾아 013에 저장한다.
 *       <b>봉인</b>: {@link ResultSetSealHash}(매핑표 4장).</li>
 *   <li>FINAL이어도 봉인 = 채택 허가가 아니다. 입력 완료·영역·검수는 채택(S2)에서 본다.</li>
 * </ul>
 */
@Service
public class PostprocessResultStore {

	public static final String PROCESSOR_KIND = "AI_STRUCTURING";
	/** 저장할 항목의 근거를 009로 대조하지 못함(detail = 항목/근거 → 사유). R을 만들지 않는다. */
	public static final String EVIDENCE_UNRESOLVED = "EVIDENCE_UNRESOLVED";
	/** 같은 resultId의 기존 R이 봉인 형식 v2 이전(013 근거 대조 전) 봉인본. 그 R을 돌려주지 않는다(v2·v3는 재사용). */
	public static final String RESULT_SET_LEGACY_SEAL = "RESULT_SET_LEGACY_SEAL";
	private static final TypeReference<LinkedHashMap<String, Object>> MAP = new TypeReference<>() {
	};

	private final NoticeResultSetStore store;
	private final PostprocessEvidenceLinker evidenceLinker;
	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper json;

	public PostprocessResultStore(NoticeResultSetStore store, PostprocessEvidenceLinker evidenceLinker,
		NamedParameterJdbcTemplate jdbc, JsonMapper json) {
		this.store = store;
		this.evidenceLinker = evidenceLinker;
		this.jdbc = jdbc;
		this.json = json;
	}

	/**
	 * @param reused   true면 같은 resultId·같은 지문의 기존 R(새로 쓰지 않음)
	 * @param evidence 봉인 전에 저장한 013 연결(못 찾은 근거가 있으면 저장 전에 거절하므로 failures는 비어 있음). 재수신(reused)이면 null
	 */
	public record Stored(UUID resultSetId, boolean reused, String sealHash, PostprocessEvidenceLinker.Linked evidence) {
	}

	/**
	 * @param revisionId 구조화한 공고 버전(요청 noticeVersionId)
	 * @param runId      이 시도의 처리 기록(015, {@link NoticeResultSetStore#startAttempt})
	 */
	@Transactional
	public Stored store(UUID revisionId, UUID runId, PostprocessRequest request, Validated validated) {
		if (validated.phase() != Phase.FINAL) {
			throw new IllegalArgumentException("FINAL 응답만 저장합니다.");
		}
		Optional<Map<String, Object>> existing = jdbc.queryForList("""
			SELECT id, result_content_sha256, content_hash, seal_schema_version FROM notice_result_set
			WHERE ai_result_id = :rid FOR UPDATE
			""", new MapSqlParameterSource("rid", validated.resultId().toString())).stream().findFirst();
		Existing state = PostprocessResponseValidator.compareExisting(
			existing.map(e -> (String) e.get("result_content_sha256")).orElse(null), validated.resultContentSha256());
		if (state == Existing.SAME_IGNORE && !ResultSetSealHash.adoptable(existing.get().get("seal_schema_version"))) {
			// v2 이전에 봉인된 같은 resultId의 R(013 근거 대조 전). 해시는 그대로 두고 돌려주지 않는다 — S2 채택도 DB가 막는다(BE3 11-09)
			throw new PostprocessResponseValidator.Rejected(RESULT_SET_LEGACY_SEAL);
		}
		if (state == Existing.SAME_IGNORE) {
			return new Stored((UUID) existing.get().get("id"), true, (String) existing.get().get("content_hash"), null);
		}
		if (state == Existing.CONFLICT) {
			throw new PostprocessResponseValidator.Rejected("RESULT_ID_CONFLICT");
		}
		var mapped = PostprocessResultMapper.map(validated.response(), json);
		// 근거 연결·대조는 R을 열기 전에(BE3 11-09 리뷰 1번): 저장할 항목의 근거가 하나라도 대조되지 않으면 아무것도 쓰지 않고 거절한다.
		// 009는 불변이라 같은 응답을 다시 받아도 같은 판단(재전달에서도 거절)이고, 근거가 빠진 항목이 채택 가능한 R로 넘어가지 않는다
		var evidence = evidenceLinker.link(request, validated.response(), mapped);
		if (!evidence.failures().isEmpty()) {
			throw new PostprocessResponseValidator.Rejected(EVIDENCE_UNRESOLVED, evidence.failures());
		}
		SetSpec spec = new SetSpec(PROCESSOR_KIND, processorVersion(request, validated.response()), validated.response()
			.path("postprocessSchemaVersion").asString(), identity(request, validated.response()), validated.resultId().toString(),
			validated.resultContentSha256());
		Map<String, RequestedInput> requested = new LinkedHashMap<>();
		request.requestedInputs().forEach(i -> requested.put(i.inputKey(), i));
		List<Input> inputs = new ArrayList<>();
		for (RequestedInput i : request.requestedInputs()) {
			UUID document = i.documentId() == null ? null : UUID.fromString(i.documentId());
			UUID parse = i.parseResultId() == null ? null : parseId(i.parseResultId(), document);
			Map<String, Object> scope = new LinkedHashMap<>();
			scope.put("scopeVersion", i.scopeVersion());
			scope.put("requiredAreas", i.requiredAreas());
			scope.put("contentVersion", i.contentVersion());
			scope.put("parseResultKey", i.parseResultId());
			inputs.add(new Input(i.inputKey(), i.inputKind(), document, parse, null, i.contentFingerprint(), scope));
		}
		List<Outcome> outcomes = new ArrayList<>();
		List<ResultSetSealHash.InputLine> lines = new ArrayList<>();
		for (var o : validated.outcomes()) {
			Map<String, Object> processed = o.processedScope() == null
				? new LinkedHashMap<>(Map.of("consumerDiagnostic", "MISSING_IN_RESPONSE"))
				: json.convertValue(o.processedScope(), MAP);
			outcomes.add(new Outcome(o.inputKey(), o.outcomeStatus(), o.outcomeComplete(), processed));
			RequestedInput r = requested.get(o.inputKey());
			lines.add(new ResultSetSealHash.InputLine(o.inputKey(), r.inputKind(), r.contentFingerprint(), o.outcomeStatus(),
				o.outcomeComplete(), processed));
		}
		UUID set = store.open(revisionId, runId, spec, inputs);
		store.storeItems(set, outcomes, mapped.areas(), mapped.requirements());
		store.storeRows(set, ItemTable.ELIGIBILITY_RULE, mapped.eligibilityRules());
		store.storeRows(set, ItemTable.EVALUATION_CRITERION, mapped.evaluationCriteria());
		store.storeRows(set, ItemTable.SUBMISSION_REQUIREMENT, mapped.submissionRequirements());
		// 013 저장 뒤 봉인(AI 11-09): 봉인 해시가 근거 연결까지 고정한다
		store.storeEvidence(set, evidence.links());
		// 공고 한 줄 요약(162, BE3 11-11): R 항목과 같은 트랜잭션에서 봉인 전에 넣고 봉인 해시(v3)에 넣는다
		ResultSummary summary = ResultSummary.from(validated.response());
		if (summary != null) {
			store.storeSummary(set, summary);
		}
		String hash = ResultSetSealHash.compute(spec, lines, mapped.areas(), mapped.requirements(), mapped.eligibilityRules(),
			mapped.evaluationCriteria(), mapped.submissionRequirements(), evidence.links(), summary);
		store.seal(set, hash, ResultSetSealHash.SCHEMA);
		return new Stored(set, false, hash, evidence);
	}

	/**
	 * 처리기 버전 = 프롬프트 프로필·구조 스키마·분할 방식·두 단계 프롬프트 버전(모두 같아야 같은 처리 방식).
	 * 스키마·분할 버전도 넣는 것은 AI 11-09 회신(호환 판단에 identity의 schemaVersion·segmentationVersion 포함).
	 */
	static String processorVersion(PostprocessRequest request) {
		var e = request.extraction();
		return e.profile() + "|" + e.schemaVersion() + "|" + e.segmentationVersion() + "|" + e.stage1PromptVersion()
			+ "|" + e.stage2PromptVersion();
	}

	/**
	 * v2부터는 응답 {@code versions}의 정책 버전(전송 보호 {@code transmissionPolicyVersion}, 근거 저장 기준
	 * {@code evidenceEligibilityVersion})도 처리 방식에 넣는다(AI 11-10: 같은 모델 응답이라도 정책이 다르면 결과 ID·지문이 다르고, 옛 결과와
	 * 같은 처리기 결과로 보면 안 됨). 응답에 없으면(v1) 예전 값 그대로다.
	 */
	static String processorVersion(PostprocessRequest request, tools.jackson.databind.JsonNode response) {
		StringBuilder v = new StringBuilder(processorVersion(request));
		for (String policy : POLICY_VERSIONS) {
			String value = policyVersion(response, policy);
			if (value != null) {
				v.append('|').append(policy).append('=').append(value);
			}
		}
		return v.toString();
	}

	/** 처리 방식에 넣는 응답 정책 버전 칸(순서 고정). */
	static final List<String> POLICY_VERSIONS = List.of("transmissionPolicyVersion", "evidenceEligibilityVersion");

	private static String policyVersion(tools.jackson.databind.JsonNode response, String field) {
		tools.jackson.databind.JsonNode value = response == null ? null : response.path("versions").path(field);
		return value != null && value.isString() && !value.asString().isBlank() ? value.asString() : null;
	}

	private static Map<String, Object> identity(PostprocessRequest request, tools.jackson.databind.JsonNode response) {
		Map<String, Object> m = identity(request);
		for (String policy : POLICY_VERSIONS) {
			String value = policyVersion(response, policy);
			if (value != null) {
				m.put(policy, value);
			}
		}
		return m;
	}

	private static Map<String, Object> identity(PostprocessRequest request) {
		var e = request.extraction();
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("profile", e.profile());
		m.put("schemaVersion", e.schemaVersion());
		m.put("segmentationVersion", e.segmentationVersion());
		m.put("stage1PromptVersion", e.stage1PromptVersion());
		m.put("stage2PromptVersion", e.stage2PromptVersion());
		m.put("structuringAttemptId", request.structuringAttemptId());
		m.put("requestId", request.requestId());
		return m;
	}

	private UUID parseId(String parseResultKey, UUID document) {
		return jdbc.queryForList("""
			SELECT id FROM notice_document_parse_result WHERE parse_result_id = :prs AND document_id = :doc
			""", new MapSqlParameterSource("prs", parseResultKey).addValue("doc", document), UUID.class).stream().findFirst()
			.orElseThrow(() -> new PostprocessResponseValidator.Rejected("PARSE_RESULT_NOT_FOUND"));
	}
}
