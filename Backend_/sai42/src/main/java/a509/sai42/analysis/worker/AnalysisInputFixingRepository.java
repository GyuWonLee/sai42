package a509.sai42.analysis.worker;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.analysis.input.NoticeFixedInputSource;
import a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput;
import a509.sai42.analysis.input.NoticeStructuredLimitSource;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.worker.AnalysisExecutionPipeline.Draft;
import a509.sai42.analysis.worker.AnalysisItemClaimRepository.Claim;
import a509.sai42.common.entity.IdGenerator;
import tools.jackson.databind.json.JsonMapper;

/**
 * 운영 {@code Bindings.prepare}의 DB 부분(체크리스트 §2, 입력 고정 TX): 점유 확인 → 분석 대상 버전·프로필 확정 → 품질·영역 준비 확인 →
 * 101 RUNNING 초안 생성. 최종화({@code sp_finalize_analysis})가 다시 확인할 채택 값을 {@code fixed_input_json.adoption}에 남긴다.
 * <p>입력 해시(전체 고정 봉투)와 모델·프롬프트 버전(원장 등록값)은 호출자가 넘긴다.
 * 이 저장소는 그 값을 만들거나 바꾸지 않는다.
 */
@Repository
public class AnalysisInputFixingRepository {

	/** @param inputHash 전체 고정 봉투 해시(소문자 hex 64) */
	/** @param execution 유료 호출 식별자·실행 구성(11-11). 있으면 101 {@code fixed_input_json.execution}에 남긴다. 없으면 이전 형식 */
	/** @param envelope 입력 해시를 낸 봉투 원문(§10). 있으면 {@code fixed_input_json.envelope}에 남기고, 해시가 이 봉투의 해시와 같아야 한다 */
	public record FixedVersions(String policyVersion, String modelVersion, String promptVersion, String inputHash,
		AnalysisExecutionIdentity execution, tools.jackson.databind.JsonNode envelope) {
		public FixedVersions(String policyVersion, String modelVersion, String promptVersion, String inputHash) {
			this(policyVersion, modelVersion, promptVersion, inputHash, null, null);
		}
		public FixedVersions(String policyVersion, String modelVersion, String promptVersion, String inputHash,
			AnalysisExecutionIdentity execution) {
			this(policyVersion, modelVersion, promptVersion, inputHash, execution, null);
		}
		public FixedVersions {
			if (policyVersion == null || policyVersion.isBlank() || modelVersion == null || modelVersion.isBlank()
				|| promptVersion == null || promptVersion.isBlank() || inputHash == null || !inputHash.matches("[0-9a-f]{64}")) {
				throw new IllegalArgumentException("Fixed policy/model/prompt versions and a lower-case SHA-256 input hash are required");
			}
			if (envelope != null && !a509.sai42.analysis.input.FixedInputEnvelope.inputHash(envelope).equals(inputHash)) {
				throw new IllegalArgumentException("Input hash must be the hash of the fixed envelope");
			}
			envelope = envelope == null ? null : envelope.deepCopy();
		}
	}

	private record Revision(UUID id, UUID parentId, long revisionNo, UUID transitionId, boolean analysisAllowed) {
	}

	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper json = new JsonMapper();

	/**
	 * 9.6 대체 근거(과업 근거가 모두 없는 채택에서 1단계 추출 인용 사용)를 열었는지(AI 협의 11-10 5·6번). 양쪽 계약 연결과 로컬 검증 전이라
	 * 운영은 닫혀 있다. 닫혀 있으면 근거가 빈 과업이 하나라도 있는 입력은 유료 호출 전에 보류한다.
	 */
	private final boolean taskEvidenceFallbackOpen;

	@org.springframework.beans.factory.annotation.Autowired
	public AnalysisInputFixingRepository(NamedParameterJdbcTemplate jdbc) {
		this(jdbc, false);
	}

	/** @param taskEvidenceFallbackOpen 대체 경로를 열었는지. 열어도 BE2가 {@code ADOPTION_HAS_NO_013}을 준 입력만 대체한다 */
	public AnalysisInputFixingRepository(NamedParameterJdbcTemplate jdbc, boolean taskEvidenceFallbackOpen) {
		this.taskEvidenceFallbackOpen = taskEvidenceFallbackOpen;
		this.jdbc = jdbc;
	}

	/**
	 * @param input BE2 포트가 분석 버전으로 준 고정 입력(신청 단위면 부모 공고 채택)
	 * @throws AssessmentFailure {@code PLAN_NOT_READY}: 영역 미준비·분석 불가 품질(유료 호출 전 보류). 증명된 빈 과업은 보류하지 않는다
	 * @throws IllegalStateException 점유를 잃었거나 대상·버전이 점유와 맞지 않음
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public Draft fix(Claim claim, FixedInput input, FixedVersions versions) {
		return fix(claim, input, null, versions);
	}

	/**
	 * 정형값(면허·지역) 판정 출처도 함께 고정한다(체크리스트 §3, BE2 포트). 분석 버전으로 포트를 읽어
	 * {@code fixed_input_json.structuredLimits = {noticeVersionId, sourceVersionId, license{status, contentSha256}, region{status, contentSha256}}}를
	 * 남긴다. 신청 단위는 부모 003 출처다. 판정은 이 출처와 같은 값으로만 해야 한다.
	 *
	 * @param limits null이면 출처를 고정하지 않는다(키 없음 = 이 기능 이전 형식이며 "제한 없음"이 아니다)
	 * @throws AssessmentFailure {@code PLAN_NOT_READY}: 포트가 확정 전(409)이라 출처를 고정할 수 없음
	 * @throws IllegalStateException 포트가 버전을 모름(404)·다른 버전 응답·같은 항목의 기존 초안과 출처가 다름
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public Draft fix(Claim claim, FixedInput input, NoticeStructuredLimitSource limits, FixedVersions versions) {
		Objects.requireNonNull(claim);
		Objects.requireNonNull(input);
		Objects.requireNonNull(versions);
		requireOwnership(claim);
		Revision revision = revision(claim);
		requireActiveNotice(claim, revision);
		Map<String, Object> structuredLimits = limits == null ? null : structuredLimits(limits, revision);
		Draft existing = existingDraft(claim, versions, structuredLimits);
		if (existing != null) {
			return existing;
		}
		if (!input.noticeVersionId().equals(revision.id()) && !input.noticeVersionId().equals(revision.parentId())) {
			throw new IllegalStateException("Fixed input belongs to another notice version");
		}
		if (!revision.analysisAllowed()) {
			throw hold("QUALITY_NOT_ALLOWED: current notice quality does not allow analysis");
		}
		if (!input.ready()) {
			throw hold("INPUT_NOT_READY: " + String.join(",", input.notReadyAreas()));
		}
		// 9.6 허용 근거: 근거가 빈 과업이 있으면 유료 호출 전에 보류한다. 예외는 하나뿐이다:
		// BE2가 정상 응답으로 "채택 R에 과업 013이 없음"(ADOPTION_HAS_NO_013)을 확인했고, 대체 경로를 연 경우(그때는 과업별 승인 009로 대체).
		// 전부 비었다는 사실만으로는 대체하지 않는다(조회 누락·버전 불일치와 구별할 수 없음).
		if (input.tasks().stream().anyMatch(t -> t.evidenceSpanIds().isEmpty())) {
			boolean noAdopted013 = input.tasksArea().taskEvidenceState() == NoticeFixedInputSource.TaskEvidenceState.ADOPTION_HAS_NO_013;
			if (!noAdopted013) {
				throw hold("TASK_EVIDENCE_EMPTY: an adopted core task has no allowed notice evidence");
			}
			if (!taskEvidenceFallbackOpen) {
				throw hold("TASK_EVIDENCE_FALLBACK_CLOSED: the adoption has no task 013 and the extraction-citation fallback is not open yet");
			}
		}
		// 봉투가 있으면 봉투에 고정한 프로필 버전을 그대로 쓴다(프로필을 한 번만 고름). 점유에 버전이 없을 때
		// 봉투 생성과 이 저장이 "최신 확정본"을 따로 고르면, 그 사이 새 버전이 확정될 때 해시는 옛 버전·101 FK는 새 버전이 될 수 있었다
		UUID profile = profile(claim, profileVersion(claim, versions));

		List<String> targets = new ArrayList<>();
		input.tasks().forEach(t -> targets.add(t.taskId().toString()));
		input.eligibilityRules().forEach(r -> targets.add(r.ruleId().toString()));
		input.criteria().forEach(c -> targets.add(c.criterionId().toString()));
		Map<String, Object> tasksArea = new LinkedHashMap<>();
		tasksArea.put("status", input.tasksArea().status().name());
		tasksArea.put("proofRef", input.tasksArea().proofRef() == null ? null : input.tasksArea().proofRef().toString());
		// 증명된 빈 과업(EMPTY_CONFIRMED)의 사유·S3. 최종화가 BE2 포트와 같은 조건(ⓐ~ⓓ)을 다시 확인한다(V202611082100_03)
		tasksArea.put("reason", input.tasksArea().reason() == null ? null : input.tasksArea().reason().name());
		tasksArea.put("taskSelectionId", input.tasksArea().taskSelectionId() == null ? null : input.tasksArea().taskSelectionId().toString());
		// 과업 근거 상태(11-10). 값이 있을 때만 남겨 이전 형식의 고정 입력과 같은 모양을 유지한다
		if (input.tasksArea().taskEvidenceState() != null) {
			tasksArea.put("taskEvidenceState", input.tasksArea().taskEvidenceState().name());
		}
		Map<String, Object> adoption = new LinkedHashMap<>();
		adoption.put("bundleId", input.bundleId().toString());
		adoption.put("pointerSeq", input.pointerSeq());
		adoption.put("contentHash", input.contentHash());
		adoption.put("tasksArea", tasksArea);
		// 채택 규칙 버전(BE2 11-11). 값이 있을 때만 남겨 이전 형식의 고정 입력과 같은 모양을 유지한다
		if (input.ruleVersions() != null) {
			Map<String, Object> ruleVersions = new LinkedHashMap<>();
			ruleVersions.put("inputSelection", input.ruleVersions().inputSelection());
			ruleVersions.put("reviewAggregation", input.ruleVersions().reviewAggregation());
			ruleVersions.put("coreTaskSelection", input.ruleVersions().coreTaskSelection());
			ruleVersions.put("weights", input.ruleVersions().weights());
			adoption.put("ruleVersions", ruleVersions);
		}
		Map<String, Object> fixed = new LinkedHashMap<>();
		fixed.put("schema_version", 1);
		fixed.put("noticeVersionId", input.noticeVersionId().toString());
		fixed.put("adoption", adoption);
		if (structuredLimits != null) {
			fixed.put("structuredLimits", structuredLimits);
		}
		if (versions.execution() != null) {
			fixed.put("execution", versions.execution().toJson());
		}
		// 입력 해시 봉투 원문(§10). 101 input_hash가 이 봉투의 해시이며, 9.6 과업 근거를 송신 전에 이 값과 대조한다
		if (versions.envelope() != null) {
			fixed.put("envelope", versions.envelope());
		}

		UUID analysis = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_opportunity_analyses(id,opportunity_revision_id,company_profile_revision_id,data_basis,analysis_status,
			    request_sequence,publication_outcome,policy_version,model_version,prompt_version,input_hash,fixed_input_json,
			    target_item_ids_json,application_context_json,analysis_job_id,analysis_job_item_id,start_quality_transition_id,started_at)
			SELECT :id,:revision,:profile,:basis,'RUNNING',:sequence,'PENDING',:policy,:model,:prompt,:hash,CAST(:fixed AS jsonb),
			    CAST(:targets AS jsonb),j.application_context_json,j.id,:item,:transition,CURRENT_TIMESTAMP
			FROM analysis_jobs j WHERE j.id=:job
			""", new MapSqlParameterSource("id", analysis).addValue("revision", revision.id()).addValue("profile", profile)
			.addValue("basis", claim.basis().name()).addValue("sequence", claim.requestSequence())
			.addValue("policy", versions.policyVersion()).addValue("model", versions.modelVersion())
			.addValue("prompt", versions.promptVersion()).addValue("hash", versions.inputHash())
			.addValue("fixed", json.writeValueAsString(fixed)).addValue("targets", json.writeValueAsString(targets))
			.addValue("job", claim.jobId()).addValue("item", claim.itemId()).addValue("transition", revision.transitionId()));
		return new Draft(analysis, versions.inputHash(), versions.modelVersion(), versions.promptVersion());
	}

	/**
	 * 공고 취소 확인(§12, BE2 11-10 요청). 취소는 BE2가 무효화({@code NOTICE_CANCELLED})로 알리지만, 무효화 처리 전에 재분석이
	 * 접수돼 워커가 돌 수 있다. 최종화도 취소를 거절하지만 그때는 유료 호출을 이미 마친 뒤이므로, 입력 고정(유료 호출 전)에서 먼저 막는다.
	 * 신청 단위와 부모 공고를 모두 본다. 잠그지 않는다(BE2 표 UPDATE 권한이 필요해서다). 고정 뒤 취소와의 경합은 최종화가 공통 상위
	 * 잠금 아래에서 다시 막는다.
	 */
	private void requireActiveNotice(Claim claim, Revision revision) {
		List<String> statuses = jdbc.queryForList("""
			SELECT o.record_status FROM opportunity o
			WHERE o.id=:notice
			   OR o.id=(SELECT p.opportunity_id FROM opportunity_revision p WHERE p.id=:parentRevision)
			""", new MapSqlParameterSource("notice", claim.noticeId()).addValue("parentRevision", revision.parentId()), String.class);
		if (statuses.isEmpty() || statuses.stream().anyMatch(status -> !"ACTIVE".equals(status))) {
			throw hold("NOTICE_CANCELLED: notice or its parent announcement is not ACTIVE");
		}
	}

	/** 같은 점유 세대의 항목만 입력을 고정한다. 잠가서 실패 기록·다른 점유와 직렬화한다. */
	private void requireOwnership(Claim claim) {
		List<UUID> owned = jdbc.queryForList("""
			SELECT i.id FROM analysis_job_items i JOIN analysis_jobs j ON j.id=i.analysis_job_id
			WHERE i.id=:item AND i.analysis_job_id=:job AND i.item_status='PROCESSING' AND i.attempt_count=:attempt
			  AND i.company_id=:company AND i.opportunity_id=:notice AND i.data_basis=:basis AND j.job_status='PROCESSING'
			FOR UPDATE OF i
			""", new MapSqlParameterSource("item", claim.itemId()).addValue("job", claim.jobId())
			.addValue("attempt", claim.attempt()).addValue("company", claim.companyId()).addValue("notice", claim.noticeId())
			.addValue("basis", claim.basis().name()), UUID.class);
		if (owned.isEmpty()) {
			throw new IllegalStateException("Claim is no longer owned by this worker");
		}
	}

	/** 포트 응답을 분석 버전과 대조해 고정할 출처를 만든다. 신청 단위는 부모 003, 공고는 자기 003이어야 한다. */
	private Map<String, Object> structuredLimits(NoticeStructuredLimitSource limits, Revision revision) {
		NoticeStructuredLimitSource.StructuredLimits found;
		try {
			found = limits.findStructuredLimits(revision.id());
		} catch (BusinessException ex) {
			if (ex.getErrorCode() == CommonErrorCode.STATE_CONFLICT) {
				throw hold("STRUCTURED_LIMITS_NOT_FINALIZED: notice structured limits are not finalized");
			}
			throw new IllegalStateException("Structured limits are unavailable for the analysed notice version: " + ex.getErrorCode().code());
		}
		if (found == null || !revision.id().equals(found.noticeVersionId())) {
			throw new IllegalStateException("Structured limits belong to another notice version");
		}
		UUID expectedSource = revision.parentId() == null ? revision.id() : revision.parentId();
		if (!expectedSource.equals(found.sourceVersionId())) {
			throw new IllegalStateException("Structured limits were read from an unexpected source version");
		}
		Map<String, Object> value = new LinkedHashMap<>();
		value.put("noticeVersionId", found.noticeVersionId().toString());
		value.put("sourceVersionId", found.sourceVersionId().toString());
		value.put("license", component(found.license().status(), found.license().contentSha256()));
		value.put("region", component(found.region().status(), found.region().contentSha256()));
		return value;
	}

	private static Map<String, Object> component(NoticeStructuredLimitSource.Status status, String sha256) {
		Map<String, Object> value = new LinkedHashMap<>();
		value.put("status", status.name());
		value.put("contentSha256", sha256);
		return value;
	}

	/** 결과 저장 전에 멈췄던 같은 항목의 초안은 같은 고정 값(정형값 출처 포함)일 때만 이어 쓴다. */
	private Draft existingDraft(Claim claim, FixedVersions versions, Map<String, Object> structuredLimits) {
		List<Map<String, Object>> rows = jdbc.queryForList("""
			SELECT id,input_hash,model_version,prompt_version,policy_version,analysis_status,
			    fixed_input_json->'structuredLimits' AS structured_limits FROM company_opportunity_analyses
			WHERE analysis_job_item_id=:item AND analysis_status IN ('PENDING','RUNNING')
			""", new MapSqlParameterSource("item", claim.itemId()));
		if (rows.isEmpty()) {
			return null;
		}
		Map<String, Object> row = rows.getFirst();
		if (!versions.inputHash().equals(row.get("input_hash")) || !versions.modelVersion().equals(row.get("model_version"))
			|| !versions.promptVersion().equals(row.get("prompt_version")) || !versions.policyVersion().equals(row.get("policy_version"))) {
			throw new IllegalStateException("A draft with other fixed versions already exists for this item");
		}
		Object stored = row.get("structured_limits");
		var storedNode = stored == null ? null : json.readTree(stored.toString());
		var expectedNode = structuredLimits == null ? null : json.valueToTree(structuredLimits);
		if (!Objects.equals(storedNode, expectedNode)) {
			throw new IllegalStateException("A draft with other structured limit sources already exists for this item");
		}
		return new Draft((UUID) row.get("id"), versions.inputHash(), versions.modelVersion(), versions.promptVersion());
	}

	/**
	 * 고정 입력을 읽을 공고 버전(운영 {@code Bindings}): 점유한 판 그대로(신청 단위면 신청 단위 판). BE2 고정 입력·문서·정형 제한 포트는
	 * 신청 단위 판을 받아 부모 공고 채택을 읽고, 돌려주는 {@code noticeVersionId}는 요청한 판이다.
	 * 101 행·채점 계획 등록({@code sp_be3_llm_register_plan}: 계획 {@code fixedVersions.noticeVersionId} = 101 {@code opportunity_revision_id})·
	 * 추출 승인 조립기가 모두 이 판으로 대조하므로, 부모 판을 넘기면 신청 단위 분석이 늘 보류된다(종단 시험 11-12에서 발견).
	 * {@link #fix}는 이 판 또는 부모 판을 받는다.
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public UUID analysisNoticeVersion(Claim claim) {
		return revision(Objects.requireNonNull(claim)).id();
	}

	private Revision revision(Claim claim) {
		List<Revision> found = jdbc.query("""
			SELECT r.id,r.parent_opportunity_revision_id,r.revision_no,t.id AS transition_id,p.allowed_for_analysis
			FROM opportunity_revision r
			LEFT JOIN processing_run t ON t.opportunity_revision_id=r.id AND t.event_type='QUALITY_TRANSITION'
			    AND t.transition_seq=r.current_transition_seq
			CROSS JOIN LATERAL fn_quality_policy(r.overall_status::text,r.quality_state_json) p
			WHERE r.opportunity_id=:notice AND r.revision_status='FINALIZED'
			  AND (CAST(:no AS bigint) IS NULL OR r.revision_no=:no)
			ORDER BY r.revision_no DESC LIMIT 1
			""", new MapSqlParameterSource("notice", claim.noticeId()).addValue("no", claim.noticeVersionNo()),
			(rs, n) -> new Revision(rs.getObject("id", UUID.class), rs.getObject("parent_opportunity_revision_id", UUID.class),
				rs.getLong("revision_no"), rs.getObject("transition_id", UUID.class), rs.getBoolean("allowed_for_analysis")));
		if (found.isEmpty() || found.getFirst().transitionId() == null) {
			throw new IllegalStateException("No finalized notice version with a current quality transition for the claim");
		}
		return found.getFirst();
	}

	/**
	 * 접수한 판(없으면 최신 확정 판)을 고른다. 고른 판이 기업 이탈 정리로 비워졌으면(053 {@code content_purged_at}, BE1 217 #1)
	 * 더 오래된 판으로 내려가지 않고 보류한다(오래된 판은 이탈 전 정보다).
	 */
	/** 이 고정이 쓸 프로필 버전: 봉투가 있으면 봉투의 {@code profile.profileVersion}, 없으면 점유의 버전(없으면 최신). 둘 다 있는데 다르면 거절 */
	public static Long profileVersion(Claim claim, FixedVersions versions) {
		if (versions.envelope() == null) return claim.profileVersion();
		var node = versions.envelope().path("profile").path("profileVersion");
		if (!node.isIntegralNumber()) throw new IllegalArgumentException("Fixed envelope has no profile version");
		long pinned = node.longValue();
		if (claim.profileVersion() != null && claim.profileVersion() != pinned) {
			throw new IllegalStateException("Fixed envelope profile version differs from the claim");
		}
		return pinned;
	}

	private UUID profile(Claim claim, Long profileVersion) {
		List<Map<String, Object>> found = jdbc.queryForList("""
			SELECT id, content_purged_at IS NOT NULL AS purged FROM company_profile_revisions
			WHERE company_id=:company AND data_basis=:basis AND profile_status='FINALIZED'
			  AND (CAST(:no AS bigint) IS NULL OR revision_no=:no)
			ORDER BY revision_no DESC LIMIT 1
			""", new MapSqlParameterSource("company", claim.companyId()).addValue("basis", claim.basis().name())
			.addValue("no", profileVersion));
		if (found.isEmpty()) {
			throw new IllegalStateException("No finalized company profile for the claim");
		}
		if (Boolean.TRUE.equals(found.getFirst().get("purged"))) {
			throw hold("PROFILE_PURGED: the company profile revision was purged by company cleanup");
		}
		return (UUID) found.getFirst().get("id");
	}

	/**
	 * 이 분석이 고정한 봉투의 과업 근거({@code taskId → noticeEvidenceIds}, 소문자 UUID 정렬). 봉투 없이 고정한 이전 분석이면 비어 있다.
	 */
	public java.util.Optional<Map<String, List<String>>> envelopeTasks(UUID analysis) {
		String text = jdbc.queryForObject("SELECT (fixed_input_json->'envelope'->'tasks')::text FROM company_opportunity_analyses WHERE id=:analysis",
			new MapSqlParameterSource("analysis", analysis), String.class);
		if (text == null) return java.util.Optional.empty();
		Map<String, List<String>> tasks = new LinkedHashMap<>();
		for (var task : json.readTree(text)) {
			List<String> ids = new ArrayList<>();
			task.get("noticeEvidenceIds").forEach(id -> ids.add(id.asString()));
			tasks.put(task.get("taskId").asString(), List.copyOf(ids));
		}
		return java.util.Optional.of(tasks);
	}

	private static AssessmentFailure hold(String message) {
		return new AssessmentFailure(AssessmentFailure.Stage.PLAN, AssessmentFailure.Kind.PLAN_NOT_READY, message);
	}
}
