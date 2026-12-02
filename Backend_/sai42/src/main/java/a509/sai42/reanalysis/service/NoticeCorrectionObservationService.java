package a509.sai42.reanalysis.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.reanalysis.api.NoticeDraftChangeSource;
import a509.sai42.reanalysis.api.ReanalysisAcceptanceResult;
import a509.sai42.reanalysis.api.ReanalysisRequestCommand;
import tools.jackson.databind.json.JsonMapper;

/**
 * 정정 DRAFT 관측({@code NOTICE_CORRECTION_DRAFTED}, 체크리스트 §9). 작업을 만들지 않고 유료 호출도 없다.
 * <ol>
 *   <li>요청 basis의 게시 추천 중 그 공고 또는 직속 신청 단위의 것을 찾는다.</li>
 *   <li>신청 단위(또는 공고)마다 BE2 {@code compare()}를 한 번 부르고 {@link NoticeDraftImpactPolicy}로 판정한다.</li>
 *   <li>판정을 {@code sp_be3_observe_correction_draft}로 136(OBSERVED)과 관측 표에 남긴다. 게시는 유지한다.</li>
 * </ol>
 */
@Service
public class NoticeCorrectionObservationService {
	public static final String OBSERVED = "OBSERVED";

	private final NamedParameterJdbcTemplate jdbc;
	private final ObjectProvider<NoticeDraftChangeSource> drafts;
	private final JsonMapper json;
	private final NoticeDraftImpactPolicy policy = new NoticeDraftImpactPolicy();

	public NoticeCorrectionObservationService(NamedParameterJdbcTemplate jdbc, ObjectProvider<NoticeDraftChangeSource> drafts,
		JsonMapper json) {
		this.jdbc = jdbc;
		this.drafts = drafts;
		this.json = json;
	}

	record Published(UUID analysisId, UUID opportunityId, UUID revisionId) {
	}

	@Transactional(propagation = Propagation.MANDATORY)
	public ReanalysisAcceptanceResult observe(ReanalysisRequestCommand c) {
		if (c.trigger() != ReanalysisRequestCommand.Trigger.NOTICE_CORRECTION_DRAFTED) {
			throw new IllegalArgumentException("Not a correction-draft observation");
		}
		NoticeDraftChangeSource source = drafts.getIfAvailable();
		if (source == null) throw new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR);
		UUID notice = c.affectedNoticeIds().getFirst();
		List<Published> published = jdbc.query("""
			SELECT a.id AS analysis_id, cr.opportunity_id, a.opportunity_revision_id
			FROM current_recommendations cr
			JOIN company_opportunity_analyses a ON a.id = cr.analysis_id
			JOIN opportunity_revision r ON r.id = a.opportunity_revision_id
			LEFT JOIN opportunity_revision parent ON parent.id = r.parent_opportunity_revision_id
			WHERE cr.data_basis = :basis AND a.publication_outcome = 'PUBLISHED'
			  AND (r.opportunity_id = :notice OR parent.opportunity_id = :notice)
			ORDER BY cr.opportunity_id, a.id
			""", new MapSqlParameterSource("basis", c.dataBasis().name()).addValue("notice", notice),
			(r, n) -> new Published(r.getObject("analysis_id", UUID.class), r.getObject("opportunity_id", UUID.class),
				r.getObject("opportunity_revision_id", UUID.class)));
		Map<UUID, NoticeDraftChangeSource.Comparison> compared = new LinkedHashMap<>();
		List<Map<String, Object>> observations = new ArrayList<>();
		for (Published p : published) {
			var comparison = compared.computeIfAbsent(p.opportunityId(), source::compare);
			var assessment = policy.assess(comparison, p.revisionId());
			Map<String, Object> entry = new LinkedHashMap<>();
			entry.put("id", IdGenerator.newId().toString());
			entry.put("analysisId", p.analysisId().toString());
			entry.put("publishedVersionId", comparison.publishedVersionId().toString());
			entry.put("draftVersionId", comparison.draftVersionId() == null ? null : comparison.draftVersionId().toString());
			entry.put("impact", assessment.impact().name());
			entry.put("reason", assessment.reason());
			entry.put("inputChanges", assessment.inputChanges());
			observations.add(entry);
		}
		String disposition = jdbc.queryForObject("""
			SELECT sp_be3_observe_correction_draft(:dispatch, :producer, :basis, :notice, :change, :versionNo,
			    CAST(:payload AS jsonb), CAST(:observations AS jsonb))
			""", new MapSqlParameterSource("dispatch", c.dispatchRequestId()).addValue("producer", c.producer().name())
			.addValue("basis", c.dataBasis().name()).addValue("notice", notice).addValue("change", c.changeType().name())
			.addValue("versionNo", c.sourceVersions().noticeVersionNo()).addValue("payload", c.requestPayloadJson())
			.addValue("observations", json.writeValueAsString(observations)), String.class);
		if (!OBSERVED.equals(disposition)) throw new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR);
		return new ReanalysisAcceptanceResult(c.dispatchRequestId(), null, null, OBSERVED);
	}
}
