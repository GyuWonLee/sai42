package a509.sai42.analysis.model;

import java.time.Instant;
import java.util.UUID;

/**
 * Internal projection. Raw JSON must only leave this model through the redacting assembler.
 *
 * @param scoringPromptVersion 101 {@code prompt_version}(채점 프롬프트 버전, 11-17). 8.2가 제출 전 추정 점수인지 판단한다. 모르면 null
 */
public record AnalysisReadModel(UUID noticeId, UUID analysisId, UUID noticeVersionId, UUID profileRevisionId,
    String jobStatus, String validity, String group, String eligibility, String taskFit,
    String summaryJson, Long profileVersion, Long analysisVersion, Instant analyzedAt,
    String invalidationReason, Instant invalidatedAt, Integer comparableCount, Integer totalCount,
    java.math.BigDecimal officialScore, java.math.BigDecimal bonusScore, String recommendationReason, String scoringPromptVersion) {
    /** 채점 프롬프트 버전 없이 만드는 결과(이전 형식). */
    public AnalysisReadModel(UUID noticeId, UUID analysisId, UUID noticeVersionId, UUID profileRevisionId,
        String jobStatus, String validity, String group, String eligibility, String taskFit,
        String summaryJson, Long profileVersion, Long analysisVersion, Instant analyzedAt,
        String invalidationReason, Instant invalidatedAt, Integer comparableCount, Integer totalCount,
        java.math.BigDecimal officialScore, java.math.BigDecimal bonusScore, String recommendationReason) {
        this(noticeId,analysisId,noticeVersionId,profileRevisionId,jobStatus,validity,group,eligibility,taskFit,summaryJson,profileVersion,
            analysisVersion,analyzedAt,invalidationReason,invalidatedAt,comparableCount,totalCount,officialScore,bonusScore,recommendationReason,null);
    }
    /** 점수·추천 이유가 없는 결과(자격 전용 결과, 결과 없음). */
    public AnalysisReadModel(UUID noticeId, UUID analysisId, UUID noticeVersionId, UUID profileRevisionId,
        String jobStatus, String validity, String group, String eligibility, String taskFit,
        String summaryJson, Long profileVersion, Long analysisVersion, Instant analyzedAt,
        String invalidationReason, Instant invalidatedAt, Integer comparableCount, Integer totalCount) {
        this(noticeId,analysisId,noticeVersionId,profileRevisionId,jobStatus,validity,group,eligibility,taskFit,summaryJson,profileVersion,
            analysisVersion,analyzedAt,invalidationReason,invalidatedAt,comparableCount,totalCount,null,null,null,null);
    }
}
