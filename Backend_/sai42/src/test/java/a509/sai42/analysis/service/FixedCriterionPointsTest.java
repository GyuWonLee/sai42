package a509.sai42.analysis.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import a509.sai42.analysis.input.NoticeFixedInputSource;
import a509.sai42.analysis.repository.AnalysisQueryRepository;

/** 점수 옆 평가 불가 항목 수·배점. */
class FixedCriterionPointsTest {
    final UUID analysis = UUID.randomUUID(), clean = UUID.randomUUID(), q1 = UUID.randomUUID(), q2 = UUID.randomUUID();
    final UUID version = UUID.randomUUID(), bundle = UUID.randomUUID();
    final AnalysisQueryRepository repository = mock(AnalysisQueryRepository.class);
    final NoticeFixedInputSource port = mock(NoticeFixedInputSource.class);

    @SuppressWarnings("unchecked")
    FixedCriterionPoints points() {
        ObjectProvider<NoticeFixedInputSource> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(port);
        return new FixedCriterionPoints(repository, provider);
    }

    NoticeFixedInputSource.FixedInput fixed(String hash, BigDecimal q2Points) {
        var fixed = mock(NoticeFixedInputSource.FixedInput.class);
        when(fixed.bundleId()).thenReturn(bundle);
        when(fixed.contentHash()).thenReturn(hash);
        var c1 = mock(NoticeFixedInputSource.EvaluationCriterion.class);
        when(c1.criterionId()).thenReturn(q1); when(c1.officialPoints()).thenReturn(new BigDecimal("40"));
        var c2 = mock(NoticeFixedInputSource.EvaluationCriterion.class);
        when(c2.criterionId()).thenReturn(q2); when(c2.officialPoints()).thenReturn(q2Points);
        when(fixed.criteria()).thenReturn(List.of(c1, c2));
        return fixed;
    }

    @Test
    void 평가_불가_항목의_수와_고정_배점_합을_주고_없는_분석은_포트를_부르지_않는다() {
        when(repository.notEvaluableCriteria(any())).thenReturn(Map.of(analysis, List.of(q1, q2)));
        when(repository.fixedAdoption(analysis)).thenReturn(Optional.of(new AnalysisQueryRepository.FixedAdoption(version, bundle, 3, "h")));
        var input = fixed("h", new BigDecimal("20"));
        when(port.fixedInput(version, bundle, 3)).thenReturn(Optional.of(input));

        var result = points().summarize(List.of(analysis, clean));
        assertThat(result.get(analysis)).isEqualTo(new FixedCriterionPoints.NotEvaluable(2, new BigDecimal("60")));
        assertThat(result.get(clean)).isEqualTo(FixedCriterionPoints.NotEvaluable.NONE);
        verify(repository, never()).fixedAdoption(clean);
    }

    @Test
    void 배점을_하나라도_모르거나_묶음_해시가_다르면_배점은_null이다() {
        when(repository.notEvaluableCriteria(any())).thenReturn(Map.of(analysis, List.of(q1, q2)));
        when(repository.fixedAdoption(analysis)).thenReturn(Optional.of(new AnalysisQueryRepository.FixedAdoption(version, bundle, 3, "h")));
        var missing = fixed("h", null);
        when(port.fixedInput(version, bundle, 3)).thenReturn(Optional.of(missing));
        assertThat(points().summarize(List.of(analysis)).get(analysis)).isEqualTo(new FixedCriterionPoints.NotEvaluable(2, null));

        var other = fixed("other", new BigDecimal("20"));
        when(port.fixedInput(version, bundle, 3)).thenReturn(Optional.of(other));
        assertThat(points().summarize(List.of(analysis)).get(analysis)).isEqualTo(new FixedCriterionPoints.NotEvaluable(2, null));
    }
}
