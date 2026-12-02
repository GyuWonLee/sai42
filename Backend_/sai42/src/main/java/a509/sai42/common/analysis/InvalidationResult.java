package a509.sai42.common.analysis;

import java.util.UUID;

/**
 * 분석 무효화 결과(API 명세 10.2 응답).
 */
public record InvalidationResult(UUID invalidationId, long invalidatedAnalysisCount) {
}
