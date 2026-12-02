package a509.sai42.analysis.llm.api;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

/** Approved scoring leaves. A qualitative floor must be supplied by the adopted rubric. */
public record OfficialScoringPolicy(Map<UUID, Criterion> criteria) {
    public enum Kind { QUANTITATIVE, QUALITATIVE }

    public record Criterion(Kind kind, BigDecimal minimumScore) {
        public Criterion {
            Objects.requireNonNull(kind);
            if (kind == Kind.QUANTITATIVE && minimumScore != null) {
                throw new IllegalArgumentException("Quantitative criteria do not have a fixed floor");
            }
        }
    }

    public OfficialScoringPolicy {
        criteria = Map.copyOf(criteria);
    }

    public void validate(List<ClassificationInput.OfficialCriterion> official) {
        var parents = official.stream().map(ClassificationInput.OfficialCriterion::parentId)
            .filter(Objects::nonNull).collect(Collectors.toSet());
        var leaves = official.stream().filter(item -> !parents.contains(item.criterionId())).toList();
        var leafIds = leaves.stream().map(ClassificationInput.OfficialCriterion::criterionId).collect(Collectors.toSet());
        var maximum = leaves.stream().map(ClassificationInput.OfficialCriterion::maxScore)
            .reduce(BigDecimal.ZERO, BigDecimal::add);
        // 보류 사유 코드(11-11): 항목 오류(111 error_message)에 남아 사유별 건수를 셀 수 있다
        if (leaves.isEmpty()) {
            throw invalid("NO_OFFICIAL_CRITERIA: the notice has no official evaluation criteria to score");
        }
        if (!criteria.keySet().equals(leafIds)) {
            throw invalid("OFFICIAL_CRITERIA_UNCLASSIFIED: Official scoring leaves must be fully classified and total 100 points");
        }
        var withoutPrice = leaves.stream().filter(item -> !"PRICE".equals(item.method())).map(ClassificationInput.OfficialCriterion::maxScore)
            .reduce(BigDecimal.ZERO, BigDecimal::add);
        if (!pointsComplete(maximum, withoutPrice, leaves.stream().anyMatch(item -> "PRICE".equals(item.method())))) {
            throw invalid("OFFICIAL_POINTS_NOT_100: Official scoring leaves must be fully classified and total 100 points");
        }
        for (var item : leaves) {
            // BE2 11-06 전제 1: 배점은 있으나 채점 방식이 없는 잎은 미준비다(서버가 방식을 추정하지 않음).
            if (!item.hasMethod()) {
                throw invalid("METHOD_MISSING: official leaf " + item.criterionId() + " has points but no scoring method");
            }
            var floor = criteria.get(item.criterionId()).minimumScore();
            if (floor != null && (floor.signum() < 0 || floor.compareTo(item.maxScore()) > 0
                || floor.stripTrailingZeros().scale() > 2 || item.noticeEvidence().isEmpty())) {
                throw invalid("Qualitative floor must be within its official range and backed by notice evidence");
            }
        }
    }

    /**
     * 정성 비율 채점 분기 판정(AI 계약 scoring-qualitative-ratio-v1, 11-12). 봉인된 공식 기준의 <b>전체 잎</b>을 보고
     * PRICE 외의 정량 잎이 하나도 없을 때만 참이다. 모델에 보낼 항목(정성만)으로 판단하지 않는다.
     * <ul>
     *   <li>잎마다 원래 방식 코드를 본다. 정책은 PRICE를 정량으로 분류하므로 정책 종류만으로는 PRICE를 가려낼 수 없다.</li>
     *   <li>방식 코드가 {@code QUANTITATIVE}이거나, PRICE가 아닌데 정책이 정량으로 분류한 잎이 있으면 거짓.</li>
     *   <li>정책이 모든 잎을 덮지 않거나 방식이 없는 잎이 있으면 거짓(분기를 고르지 않고 기존 경로의 검증이 보류한다).</li>
     * </ul>
     */
    public boolean noNonPriceQuantitativeLeaves(List<ClassificationInput.OfficialCriterion> official) {
        var parents = official.stream().map(ClassificationInput.OfficialCriterion::parentId)
            .filter(Objects::nonNull).collect(Collectors.toSet());
        var leaves = official.stream().filter(item -> !parents.contains(item.criterionId())).toList();
        if (leaves.isEmpty()) return false;
        for (var leaf : leaves) {
            if (!leaf.hasMethod() || !criteria.containsKey(leaf.criterionId())) return false;
            boolean price = "PRICE".equals(leaf.method());
            if (!price && ("QUANTITATIVE".equals(leaf.method()) || quantitative(leaf.criterionId()))) return false;
        }
        return true;
    }

    /**
     * 공식 배점 잎 합 규칙(11-17). 전체 잎 합이 100이거나, 가격 잎이 있고 가격을 뺀(기술) 잎 합이 100이면 온전하다.
     * 기술평가표를 원배점 100으로 적고 가격을 비율(예: 기술 90%·가격 10%)로 따로 적은 공고는 잎 합이 110이 되지만,
     * 기술 원배점이 100으로 온전하므로 받아들인다. 가격 잎은 계획에서 보류되므로 점수는 기술 100점 기준이다.
     *
     * @param total        배점 잎 전체 합
     * @param withoutPrice 가격 잎을 뺀 합
     * @param hasPrice     가격 잎이 있는지
     */
    public static boolean pointsComplete(BigDecimal total, BigDecimal withoutPrice, boolean hasPrice) {
        BigDecimal hundred = BigDecimal.valueOf(100);
        return total.compareTo(hundred) == 0 || hasPrice && withoutPrice.compareTo(hundred) == 0;
    }

    public boolean quantitative(UUID id) {
        return criteria.containsKey(id) && criteria.get(id).kind() == Kind.QUANTITATIVE;
    }

    private static AssessmentFailure invalid(String message) {
        return new AssessmentFailure(AssessmentFailure.Stage.PLAN, AssessmentFailure.Kind.PLAN_NOT_READY, message);
    }
}
