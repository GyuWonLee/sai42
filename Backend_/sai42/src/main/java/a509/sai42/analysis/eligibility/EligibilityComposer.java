package a509.sai42.analysis.eligibility;
import java.math.*;
import java.util.*;
import static a509.sai42.analysis.eligibility.JudgmentStatus.*;

/**
 * Functional specification 6.2.1. Null means not applicable, never SATISFIED.
 * Must agree with fn_be3_rule_judgment / sp_finalize_analysis, which recompose 102 and reject any difference.
 * Zero applicable mandatory groups stay SOURCE_REVIEW_REQUIRED: the three proofs (contract 6.2) need immutable
 * snapshot identities validated by BE2 and SQL finalization, not caller-supplied booleans.
 */
public final class EligibilityComposer {
    public enum Operator { AND, OR, NOT, UNKNOWN }
    public record Node(UUID id, boolean mandatory, boolean notApplicable, Operator operator,
                       JudgmentStatus judgment, List<Node> children) {
        public Node {
            Objects.requireNonNull(id); children=List.copyOf(children);
            if(operator==null && !children.isEmpty() || operator!=null && judgment!=null
                || operator==null && !notApplicable && judgment==null
                || notApplicable && judgment!=null) throw new IllegalArgumentException("Invalid rule node");
        }
        /** 판정할 하위가 하나도 없는 묶음은 해당 없음이다(SQL fn_be3_rule_judgment와 같은 규칙: 해당 묶음은 판정 하위가 있어야 함). */
        public static boolean noApplicableChild(List<Node> children) {
            return children.stream().allMatch(Node::notApplicable);
        }
    }
    /** Flags here are before the 112 override; AnalysisDecisionService derives the published flags. */
    public record Outcome(JudgmentStatus summary, Map<UUID,JudgmentStatus> judgments, int applicableGroupCount,
                          boolean needsCompanyInput, boolean needsSourceReview, BigDecimal confirmationRatio) {
        public Outcome {
            Objects.requireNonNull(summary); judgments=Collections.unmodifiableMap(new LinkedHashMap<>(judgments));
            if(applicableGroupCount<0 || (applicableGroupCount==0)!=(confirmationRatio==null))
                throw new IllegalArgumentException("Confirmation ratio exists only for applicable mandatory groups");
        }
    }
    private static final List<JudgmentStatus> AND_ORDER=List.of(PARTICIPATION_RESTRICTED,
        SOURCE_REVIEW_REQUIRED,COMPANY_INFO_REQUIRED,ACTION_REQUIRED,SATISFIED);
    private static final List<JudgmentStatus> OR_ORDER=List.of(SATISFIED,ACTION_REQUIRED,
        SOURCE_REVIEW_REQUIRED,COMPANY_INFO_REQUIRED,PARTICIPATION_RESTRICTED);

    public Outcome compose(List<Node> groups) {
        Map<UUID,JudgmentStatus> all=new LinkedHashMap<>(); Set<UUID> seen=new HashSet<>();
        List<JudgmentStatus> mandatory=new ArrayList<>();
        for(Node n:groups) {
            JudgmentStatus value=visit(n,all,seen);
            if(n.mandatory() && value!=null) mandatory.add(value);
        }
        JudgmentStatus summary=mandatory.isEmpty()?SOURCE_REVIEW_REQUIRED:combine(Operator.AND,mandatory);
        BigDecimal ratio=mandatory.isEmpty()?null:BigDecimal.valueOf(mandatory.stream().filter(SATISFIED::equals).count())
            .divide(BigDecimal.valueOf(mandatory.size()),4,RoundingMode.HALF_UP);
        return new Outcome(summary,all,mandatory.size(),mandatory.contains(COMPANY_INFO_REQUIRED),
            summary==SOURCE_REVIEW_REQUIRED || mandatory.contains(SOURCE_REVIEW_REQUIRED),ratio);
    }
    private JudgmentStatus visit(Node n,Map<UUID,JudgmentStatus> all,Set<UUID> seen) {
        if(!seen.add(n.id())) throw new IllegalArgumentException("Duplicate rule identity");
        List<JudgmentStatus> children=new ArrayList<>();
        for(Node c:n.children()) { var value=visit(c,all,seen); if(value!=null) children.add(value); }
        JudgmentStatus result=n.notApplicable()?null:n.operator()==null?n.judgment():combine(n.operator(),children);
        all.put(n.id(),result); return result;
    }
    /** An applicable group needs at least one applicable child; mark the group itself not applicable instead (same as SQL). */
    public JudgmentStatus combine(Operator op,List<JudgmentStatus> applicable) {
        Objects.requireNonNull(op);
        if(applicable.isEmpty()) throw new IllegalArgumentException("Applicable logical group has no applicable child");
        if(op==Operator.NOT || op==Operator.UNKNOWN) return SOURCE_REVIEW_REQUIRED;
        var order=op==Operator.OR?OR_ORDER:AND_ORDER;
        return applicable.stream().map(Objects::requireNonNull).min(Comparator.comparingInt(order::indexOf)).orElseThrow();
    }
}
