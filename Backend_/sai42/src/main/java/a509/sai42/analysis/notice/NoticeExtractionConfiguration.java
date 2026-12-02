package a509.sai42.analysis.notice;

import java.time.Clock;
import java.time.Duration;
import java.util.UUID;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import a509.sai42.analysis.input.NoticeAdoptedEvidenceSource;
import a509.sai42.analysis.input.NoticeFixedInputSource;
import a509.sai42.analysis.input.StoredNoticeAssessmentDocumentSource;
import a509.sai42.analysis.llm.config.GmsExtractionProperties;
import a509.sai42.analysis.llm.config.LlmAssessmentProperties;
import a509.sai42.integration.storage.FileStorage;

/**
 * 원문 추출 모드(11-17) 배선. 스위치 {@code sai42.analysis.llm.use-parsed-data}(환경변수 LLM_RECOMMEND_USE_PARSED_DATA, 기본 true)가
 * true면 지금처럼 BE2 채택 구조화 데이터로, false면 공고 추출로 새 분석 입력을 만든다. 이미 만든 분석은 고정한 묶음으로 계속 읽는다.
 */
@Configuration
public class NoticeExtractionConfiguration {

	@Bean
	ExtractedNoticeInputs extractedNoticeInputs(ObjectProvider<NoticeFixedInputSource> be2, ObjectProvider<NoticeAdoptedEvidenceSource> be2Evidence,
		NoticeExtractionRepository repository, NamedParameterJdbcTemplate jdbc,
		ObjectProvider<a509.sai42.notice.fixedinput.NoticeBidDeadlines> deadlines, ObjectProvider<GmsNoticeExtractionClient> client,
		@Value("${sai42.analysis.llm.use-parsed-data:true}") boolean useParsedData) {
		var bid = deadlines.getIfAvailable();
		ExtractedNoticeInputs.Dates dates = bid == null ? null : version -> bid.read(version).map(d -> {
			// BE2 고정 입력 포트와 같은 규칙: 최초 게시일이 이 차수 게시일보다 늦으면(어긋난 원천) 최초 게시일을 비운다
			java.time.Instant original = d.originalPublished();
			if (original != null && d.published() != null && original.isAfter(d.published())) original = null;
			return new NoticeFixedInputSource.NoticeDates(d.published(), original, d.registration(), d.bidClose());
		}).orElse(NoticeFixedInputSource.NoticeDates.UNKNOWN);
		// 공고 추출 클라이언트(1단계 PDF 호출)가 없는 환경은 스위치와 무관하게 BE2 채택 모드다(실행 구성도 같은 규칙, ThreeStageAssessmentConfiguration)
		boolean parsed = useParsedData || client.getIfAvailable() == null;
		return new ExtractedNoticeInputs(be2.getIfAvailable(), be2Evidence.getIfAvailable(), repository, jdbc, dates, parsed, version -> {
			var extraction = client.getIfAvailable();
			if (extraction == null) return java.util.Optional.empty();
			var config = extraction.configuration();
			UUID revision = jdbc.queryForObject("SELECT COALESCE(parent_opportunity_revision_id,id) FROM opportunity_revision WHERE id=:id",
				new org.springframework.jdbc.core.namedparam.MapSqlParameterSource("id", version), UUID.class);
			return repository.latestSucceeded(revision, config.modelVersion(), config.promptVersion());
		});
	}

	/** 공고 단위 1단계(원문 추출 모드). 1단계 PDF 호출을 켠 실행 환경에서만 만든다. */
	@Bean
	@ConditionalOnProperty(name = "sai42.analysis.llm.adopted-input.enabled", havingValue = "true")
	NoticeExtractionStage noticeExtractionStage(NamedParameterJdbcTemplate jdbc, FileStorage storage, LlmAssessmentProperties llm,
		GmsExtractionProperties extraction, GmsNoticeExtractionClient client, NoticeExtractionRepository repository,
		@Value("${sai42.analysis.worker.owner:be3-analysis-worker}") String owner,
		@Value("${sai42.analysis.ledger.lease-seconds:300}") int leaseSeconds) {
		var references = new RevisionNoticeDocuments(jdbc, Clock.systemUTC(), extraction.maxFiles(), extraction.maxTotalBytes());
		Duration ttl = llm.timeout().plus(extraction.minimumUrlValidity()).plusSeconds(60);
		var documents = new StoredNoticeAssessmentDocumentSource(references, storage, Clock.systemUTC(), ttl, extraction.maxFiles(),
			extraction.maxTotalBytes());
		return new NoticeExtractionStage(references, documents, client, repository, owner, leaseSeconds);
	}
}
