package a509.sai42.analysis.service;

import java.math.BigDecimal;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import a509.sai42.analysis.input.NoticeFixedInputSource;
import a509.sai42.analysis.repository.AnalysisQueryRepository;

/**
 * 평가 불가 항목 요약(FE 11-12 요청: "평가 불가 3개 항목(60점) 제외", 8.1·8.2 {@code score}).
 * <ul>
 *   <li>항목 수: 110 결과 중 채점이 평가 불가로 낸 항목({@code reason_text = NOT_EVALUABLE}).
 *       정성 최저점이 없어 정책이 평가 불가로 둔 항목도 같은 값으로 저장된다.</li>
 *   <li>배점 합: 분석이 고정한 채택 묶음의 공고 항목 배점(BE2 고정 입력 포트, 8.2 항목 이름과 같은 출처).
 *       하나라도 배점을 확인할 수 없으면 null(일부만 더한 값을 주지 않는다).</li>
 * </ul>
 * 표시용 부가 정보라 포트 조회 장애는 배점 null로 처리한다. 평가 불가 항목이 없으면 포트를 부르지 않는다.
 */
@Component
public class FixedCriterionPoints {
    public static final String NOT_EVALUABLE = "NOT_EVALUABLE";
    /** @param points 배점 합. 항목이 없으면 0, 확인할 수 없으면 null */
    public record NotEvaluable(int count, BigDecimal points) {
        public static final NotEvaluable NONE = new NotEvaluable(0, BigDecimal.ZERO);
    }

    private final AnalysisQueryRepository repository;
    private final ObjectProvider<NoticeFixedInputSource> fixedInputs;
    private final ObjectProvider<a509.sai42.analysis.notice.ExtractedNoticeInputs> extracted;
    public FixedCriterionPoints(AnalysisQueryRepository repository, ObjectProvider<NoticeFixedInputSource> fixedInputs) {
        this(repository, fixedInputs, null);
    }
    /** @param extracted 원문 추출 모드(11-17) 입력. 있으면 분석이 고정한 묶음이 공고 추출이어도 배점을 찾는다 */
    @org.springframework.beans.factory.annotation.Autowired
    public FixedCriterionPoints(AnalysisQueryRepository repository, ObjectProvider<NoticeFixedInputSource> fixedInputs,
        ObjectProvider<a509.sai42.analysis.notice.ExtractedNoticeInputs> extracted) {
        this.repository = repository; this.fixedInputs = fixedInputs; this.extracted = extracted;
    }

    /** 분석이 고정한 묶음을 읽을 포트: 원문 추출 입력이 있으면 묶음 ID로 BE2·공고 추출을 고르는 포트, 없으면 BE2 포트. */
    static NoticeFixedInputSource port(ObjectProvider<NoticeFixedInputSource> be2,
        ObjectProvider<a509.sai42.analysis.notice.ExtractedNoticeInputs> extracted) {
        var inputs = extracted == null ? null : extracted.getIfAvailable();
        if (inputs != null) return inputs.fixedInputs();
        return be2 == null ? null : be2.getIfAvailable();
    }

    /** 분석이 고정한 채택 묶음(내용 해시까지 같은 것만). 없거나 조회 장애면 empty. */
    public static Optional<NoticeFixedInputSource.FixedInput> fixedInput(AnalysisQueryRepository repository,
        NoticeFixedInputSource port, UUID analysis) {
        if (port == null) return Optional.empty();
        try {
            var adoption = repository.fixedAdoption(analysis).orElse(null);
            if (adoption == null) return Optional.empty();
            var fixed = port.fixedInput(adoption.noticeVersionId(), adoption.bundleId(), adoption.pointerSeq()).orElse(null);
            if (fixed == null || !adoption.bundleId().equals(fixed.bundleId()) || !adoption.contentHash().equals(fixed.contentHash()))
                return Optional.empty();
            return Optional.of(fixed);
        } catch (RuntimeException ex) { return Optional.empty(); }
    }

    /** 배점 합. 항목이 없으면 0, 한 항목이라도 배점이 없으면 null. */
    public static BigDecimal sum(Collection<UUID> criteria, Map<UUID, BigDecimal> points) {
        BigDecimal total = BigDecimal.ZERO;
        for (UUID criterion : criteria) {
            BigDecimal p = points.get(criterion);
            if (p == null) return null;
            total = total.add(p);
        }
        return total;
    }

    /** 8.1 카드용: 분석마다 평가 불가 요약. 평가 불가 항목이 있는 분석만 포트로 배점을 찾는다. */
    public Map<UUID, NotEvaluable> summarize(Collection<UUID> analyses) {
        Map<UUID, NotEvaluable> result = new HashMap<>();
        var criteria = repository.notEvaluableCriteria(analyses);
        var port = port(fixedInputs, extracted);
        for (UUID analysis : analyses) {
            var ids = criteria.getOrDefault(analysis, List.of());
            if (ids.isEmpty()) { result.put(analysis, NotEvaluable.NONE); continue; }
            Map<UUID, BigDecimal> points = new HashMap<>();
            fixedInput(repository, port, analysis).ifPresent(fixed -> fixed.criteria().forEach(c -> {
                if (c.officialPoints() != null) points.put(c.criterionId(), c.officialPoints());
            }));
            result.put(analysis, new NotEvaluable(ids.size(), sum(ids, points)));
        }
        return result;
    }
}
