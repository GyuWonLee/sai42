package a509.sai42.analysis.worker;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.llm.api.ThreeStageAssessmentManifest;
import a509.sai42.analysis.llm.application.ThreeStageAssessmentService;
import a509.sai42.analysis.worker.AnalysisExecutionPipeline.Draft;
import a509.sai42.analysis.worker.AnalysisItemClaimRepository.Claim;
import a509.sai42.common.domain.DataBasis;

/**
 * 운영 {@code Bindings.loadFixed}(11-11): 입력 고정 때 남긴 값만으로 3단계 요청을 다시 만든다. 그때그때의 최신 설정이나 최신 채택을
 * 읽지 않는다. 실행 구성은 고정 때의 버전으로 다시 만들고 체크섬이 같아야 한다(배포로 바뀌었으면 유료 호출 전에 보류).
 * 점유 항목·회사·기준이 초안과 맞아야 한다.
 */
public final class AnalysisFixedRequestLoader {

	/** 고정 때의 버전으로 실행 구성을 다시 만든다({@code ThreeStageManifestFactory.create}). */
	@FunctionalInterface
	public interface ManifestSource {
		ThreeStageAssessmentManifest create(String criteriaCatalogVersion, String classificationPolicyVersion, String rubricVersion);
	}

	private final NamedParameterJdbcTemplate jdbc;
	private final ManifestSource manifests;
	private final JsonMapper json = new JsonMapper();

	public AnalysisFixedRequestLoader(NamedParameterJdbcTemplate jdbc, ManifestSource manifests) {
		this.jdbc = Objects.requireNonNull(jdbc);
		this.manifests = Objects.requireNonNull(manifests);
	}

	public ThreeStageAssessmentService.Request load(Claim claim, Draft draft) {
		List<Map<String, Object>> rows = jdbc.queryForList("""
			SELECT a.id, a.data_basis, a.analysis_status, a.analysis_job_item_id, a.input_hash, a.company_profile_revision_id,
			       p.company_id, p.revision_no, a.fixed_input_json::text AS fixed
			FROM company_opportunity_analyses a JOIN company_profile_revisions p ON p.id=a.company_profile_revision_id
			WHERE a.id=:analysis
			""", new MapSqlParameterSource("analysis", draft.analysisId()));
		if (rows.isEmpty()) throw new IllegalStateException("Draft analysis not found");
		var row = rows.getFirst();
		if (!"RUNNING".equals(row.get("analysis_status")) || !claim.itemId().equals(row.get("analysis_job_item_id"))
			|| !claim.companyId().equals(row.get("company_id")) || !claim.basis().name().equals(row.get("data_basis"))
			|| !draft.inputHash().equals(row.get("input_hash"))) {
			throw new IllegalStateException("Draft does not belong to this claim");
		}
		JsonNode fixed = json.readTree((String) row.get("fixed"));
		JsonNode execution = fixed.path("execution");
		if (!execution.isObject()) throw hold("EXECUTION_NOT_FIXED: the draft has no fixed execution identity");
		var identity = new AnalysisExecutionIdentity(uuid(execution, "extractionRequestId"), uuid(execution, "classificationRequestId"),
			uuid(execution, "scoringRequestId"), execution.path("criteriaCatalogVersion").asString(), execution.path("classificationPolicyVersion").asString(),
			execution.path("rubricVersion").asString(), execution.path("manifestChecksum").asString());
		var manifest = manifests.create(identity.criteriaCatalogVersion(), identity.classificationPolicyVersion(), identity.rubricVersion());
		if (!identity.manifestChecksum().equals(manifest.checksum())) {
			throw hold("EXECUTION_CONFIGURATION_CHANGED: the execution configuration differs from the one fixed for this analysis");
		}
		JsonNode adoption = fixed.path("adoption");
		if (!adoption.path("bundleId").isString() || !adoption.path("pointerSeq").canConvertToLong()) {
			throw hold("ADOPTION_NOT_FIXED: the draft has no fixed adoption");
		}
		return new ThreeStageAssessmentService.Request(draft.analysisId(), claim.companyId(), DataBasis.valueOf((String) row.get("data_basis")),
			(UUID) row.get("company_profile_revision_id"), ((Number) row.get("revision_no")).longValue(),
			UUID.fromString(fixed.path("noticeVersionId").asString()), identity.extractionRequestId(), identity.scoringRequestId(), manifest,
			UUID.fromString(adoption.path("bundleId").asString()), adoption.path("pointerSeq").asLong());
	}

	/** 같은 초안의 실행 식별자(분류 요청 ID 등)를 읽는다. 없으면 보류. */
	public AnalysisExecutionIdentity identity(Draft draft) {
		String fixed = jdbc.queryForObject("SELECT fixed_input_json::text FROM company_opportunity_analyses WHERE id=:analysis",
			new MapSqlParameterSource("analysis", draft.analysisId()), String.class);
		JsonNode execution = json.readTree(fixed).path("execution");
		if (!execution.isObject()) throw hold("EXECUTION_NOT_FIXED: the draft has no fixed execution identity");
		return new AnalysisExecutionIdentity(uuid(execution, "extractionRequestId"), uuid(execution, "classificationRequestId"),
			uuid(execution, "scoringRequestId"), execution.path("criteriaCatalogVersion").asString(), execution.path("classificationPolicyVersion").asString(),
			execution.path("rubricVersion").asString(), execution.path("manifestChecksum").asString());
	}

	private static UUID uuid(JsonNode node, String field) {
		if (!node.path(field).isString()) throw hold("EXECUTION_NOT_FIXED: missing " + field);
		return UUID.fromString(node.path(field).asString());
	}

	private static AssessmentFailure hold(String message) {
		return new AssessmentFailure(AssessmentFailure.Stage.PLAN, AssessmentFailure.Kind.PLAN_NOT_READY, message);
	}
}
