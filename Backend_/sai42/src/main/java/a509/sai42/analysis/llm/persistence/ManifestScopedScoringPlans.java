package a509.sai42.analysis.llm.persistence;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcOperations;

import tools.jackson.databind.json.JsonMapper;

import a509.sai42.analysis.llm.api.AssessmentExecutionManifest;
import a509.sai42.analysis.llm.api.ScoringPlan;

/**
 * 운영 채점 계획 저장소(11-11): 원장 worker 연결로 계획을 등록·조회하되, 분석마다 그 분석의 실행 구성을 받는다.
 * {@link JdbcScoringPlanRepository}가 실행 구성 하나에 묶여 있어 싱글턴으로 쓸 수 없던 것을, 호출마다 그 실행 구성으로 만든다.
 * 실행 구성 없이 부르는 이전 메서드는 쓰지 않는다(체크섬만으로는 원장에 실행 구성 본문을 남길 수 없다).
 */
public final class ManifestScopedScoringPlans implements ScoringPlanRepository {

	private final JdbcOperations jdbc;
	private final JsonMapper json;

	public ManifestScopedScoringPlans(JdbcOperations jdbc, JsonMapper json) {
		this.jdbc = Objects.requireNonNull(jdbc);
		this.json = Objects.requireNonNull(json);
	}

	@Override
	public void save(ScoringPlan plan, AssessmentExecutionManifest manifest) {
		new JdbcScoringPlanRepository(jdbc, json, manifest).save(plan);
	}

	@Override
	public Optional<ScoringPlan> findReusable(UUID analysisId, String inputHash, AssessmentExecutionManifest manifest) {
		return new JdbcScoringPlanRepository(jdbc, json, manifest).findReusable(analysisId, inputHash, manifest.checksum());
	}

	@Override
	public void save(ScoringPlan plan) {
		throw new UnsupportedOperationException("Scoring plans are registered with the analysis execution manifest");
	}

	@Override
	public Optional<ScoringPlan> findReusable(UUID analysisId, String inputHash, String manifestChecksum) {
		throw new UnsupportedOperationException("Scoring plans are read with the analysis execution manifest");
	}
}
