package a509.sai42.recommendation.service;
import java.math.BigDecimal;
import java.util.*;
public final class RecommendationRankingPolicy {
    public static final List<String> GROUPS=List.of("PRIORITY_REVIEW","FIT_REVIEW","CHECK_BEFORE_REVIEW","ENRICHMENT_REQUIRED");
    public record Key(BigDecimal officialScore, BigDecimal bonusScore, UUID noticeId) {
        public Key {
            if (officialScore != null && officialScore.signum() < 0
                || bonusScore == null || bonusScore.signum() < 0 || noticeId == null) {
                throw new IllegalArgumentException("Invalid recommendation sort key");
            }
        }
    }

    public static final Comparator<Key> ORDER = Comparator.comparing(Key::officialScore, Comparator.nullsLast(Comparator.reverseOrder()))
        .thenComparing(Key::bonusScore, Comparator.reverseOrder())
        .thenComparing(key -> key.noticeId().toString()); // PostgreSQL UUID byte order.
}
