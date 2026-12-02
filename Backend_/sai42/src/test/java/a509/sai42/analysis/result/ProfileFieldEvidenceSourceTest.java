package a509.sai42.analysis.result;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/** 분류 모델이 인용하지 않은 충족 조건의 근거를 프로필 항목 근거로 채우는 출처. */
class ProfileFieldEvidenceSourceTest {

	@Test
	void no_missing_rule_skips_the_database() {
		var jdbc = mock(NamedParameterJdbcTemplate.class);
		var source = new ProfileFieldEvidenceSource(jdbc);
		assertThat(source.supportingEvidence(UUID.randomUUID(), Set.of())).isEmpty();
		assertThat(source.supportingEvidence(null, Set.of(UUID.randomUUID()))).isEmpty();
		verifyNoInteractions(jdbc);
	}
}
