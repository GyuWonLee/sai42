package a509.sai42.analysis.llm.api;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;
import java.util.Optional;

/**
 * 정성 항목 제출 전 추정 범위(scoring-v6, 11-16 BE3 결정). 정성 공식 항목은 제안서·발표가 없으므로 회사 근거로 예상 점수를 낸다.
 * <ul>
 *   <li>최저점 = 배점 × 65%(소수 둘째 자리 올림), 최고점 = 배점 × 90%(소수 둘째 자리 내림). 최고점이 최저점보다 작으면 최저점과 같게 둔다.</li>
 *   <li>모델이 채점한 정성 항목은 이 범위 안이어야 하며, 근거 없는 점수는 최저점만 허용한다.</li>
 *   <li>모델에 보내지 않은 정성 항목(관련 회사 근거 없음)은 서버가 최저점을 준다.</li>
 *   <li>배점이 0 이하이면 범위가 없다.</li>
 * </ul>
 * 이 범위는 채점 프롬프트가 {@value #PROMPT_VERSION}일 때만 쓴다. 이때 정성 비율 경로(scoring-qualitative-ratio-v1)는 고르지 않는다.
 */
public record QualitativeEstimateBand(BigDecimal minimum, BigDecimal maximum) {
    public static final String PROMPT_VERSION = "scoring-v6";
    static final BigDecimal MINIMUM_RATE = new BigDecimal("0.65");
    static final BigDecimal MAXIMUM_RATE = new BigDecimal("0.90");

    public QualitativeEstimateBand {
        Objects.requireNonNull(minimum);
        Objects.requireNonNull(maximum);
        if (minimum.signum() <= 0 || maximum.compareTo(minimum) < 0) throw new IllegalArgumentException("estimate band");
    }

    /** 실행 구성의 채점 프롬프트가 정성 추정 범위를 쓰는지. */
    public static boolean applies(String scoringPromptVersion) {
        return PROMPT_VERSION.equals(scoringPromptVersion);
    }

    /** 배점에서 범위를 계산한다. 배점이 없거나 0 이하이면 빈 값. */
    public static Optional<QualitativeEstimateBand> of(BigDecimal maxScore) {
        if (maxScore == null || maxScore.signum() <= 0) return Optional.empty();
        BigDecimal min = maxScore.multiply(MINIMUM_RATE).setScale(2, RoundingMode.CEILING);
        BigDecimal max = maxScore.multiply(MAXIMUM_RATE).setScale(2, RoundingMode.FLOOR);
        if (max.compareTo(min) < 0) max = min;
        return Optional.of(new QualitativeEstimateBand(min, max));
    }

    public boolean contains(BigDecimal score) {
        return score != null && score.compareTo(minimum) >= 0 && score.compareTo(maximum) <= 0;
    }

    public boolean isMinimum(BigDecimal score) {
        return score != null && score.compareTo(minimum) == 0;
    }
}
