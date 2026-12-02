package a509.sai42.analysis.worker;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import a509.sai42.analysis.eligibility.StructuredEligibilityService;
import a509.sai42.analysis.input.CompanyAnalysisInputAssembler;
import a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource;
import a509.sai42.analysis.input.NoticeFixedInputSource;
import a509.sai42.analysis.llm.application.MappedNoticeExtractionApproval;
import a509.sai42.analysis.llm.application.NoticeExtractionApproval;
import a509.sai42.analysis.llm.config.ThreeStageManifestFactory;

/**
 * 3단계 추출 승인(§3 ③-2): BE2 대응·고정 입력 포트 + BE3 운영 조립기. three-stage를 켤 때만 만든다(기본 꺼짐).
 * 이 빈이 없던 동안 3단계 조립은 시작할 수 없었다(설계안 11-12).
 */
@Configuration
@ConditionalOnProperty(name = "sai42.analysis.llm.three-stage.enabled", havingValue = "true")
public class OperationalApprovalConfiguration {

	@Bean
	@ConditionalOnMissingBean(NoticeExtractionApproval.class)
	NoticeExtractionApproval operationalNoticeExtractionApproval(NoticeExtractionCandidateMappingSource mappings, NoticeFixedInputSource fixedInputs,
		org.springframework.beans.factory.ObjectProvider<a509.sai42.analysis.notice.ExtractedNoticeInputs> extracted,
		NamedParameterJdbcTemplate jdbc, CompanyAnalysisInputAssembler company, StructuredEligibilityService structured, ThreeStageManifestFactory manifests) {
		// 원문 추출 모드(11-17): 추출 없는 경로(평가 0건)도 분석이 고정한 묶음(공고 추출 행)으로 판단한다. AdoptedNoticeAssessmentConfiguration과 같은 선택.
		// 채택 모드에서는 추출 입력 포트가 BE2 포트를 그대로 돌려주므로 동작이 같다
		var inputs = extracted.getIfAvailable();
		return new MappedNoticeExtractionApproval(adoptionVersionMappings(mappings, jdbc), inputs == null ? fixedInputs : inputs.fixedInputs(),
			new OperationalApprovedAssembler(jdbc, company, structured, manifests::create, new ClasspathCriteriaCatalog()));
	}

	/**
	 * 후보 대응은 채택 묶음의 것이라 채택을 가진 공고 버전(신청 단위면 부모 공고 버전)으로 묻는다(종단 시험 11-12에서 발견).
	 * 분석·추출 입력은 신청 단위 버전이지만, BE2 대응 저장(extraction_candidate_mapping)은 묶음과 같은 공고 버전만 받는다
	 * (FK fk_extraction_candidate_mapping_bundle). BE2 포트가 신청 단위 버전을 직접 받게 되면 이 변환은 같은 결과를 준다.
	 */
	static NoticeExtractionCandidateMappingSource adoptionVersionMappings(NoticeExtractionCandidateMappingSource mappings,
		NamedParameterJdbcTemplate jdbc) {
		return (noticeVersionId, candidates) -> {
			var adoption = jdbc.queryForList("SELECT COALESCE(parent_opportunity_revision_id,id) FROM opportunity_revision WHERE id=:version",
				new org.springframework.jdbc.core.namedparam.MapSqlParameterSource("version", noticeVersionId), java.util.UUID.class);
			return mappings.findMapping(adoption.isEmpty() ? noticeVersionId : adoption.getFirst(), candidates);
		};
	}
}
