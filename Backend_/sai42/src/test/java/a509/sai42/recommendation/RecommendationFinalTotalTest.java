package a509.sai42.recommendation;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import a509.sai42.recommendation.dto.response.RecommendationCardResponse.Score;

/** 최종 총점 규칙(11-16): official + bonus를 소수 첫째 자리에서 반올림한 정수. official·bonus는 소수 그대로. */
class RecommendationFinalTotalTest {

	@Test
	@DisplayName("총점은 소수 첫째 자리에서 반올림한 정수이고, 공식·가산 점수는 그대로 둔다")
	void 총점은_반올림_정수() {
		var score = new Score(new BigDecimal("79.95"), BigDecimal.ZERO);
		assertThat(score.total()).isEqualTo(new BigDecimal("80"));
		assertThat(score.official()).isEqualTo(new BigDecimal("79.95"));

		assertThat(Score.finalTotal(new BigDecimal("76.45"), BigDecimal.ZERO)).isEqualTo(new BigDecimal("76"));
		assertThat(Score.finalTotal(new BigDecimal("76.5"), BigDecimal.ZERO)).isEqualTo(new BigDecimal("77"));
		assertThat(Score.finalTotal(new BigDecimal("61.82"), new BigDecimal("2.70"))).isEqualTo(new BigDecimal("65"));
		assertThat(Score.finalTotal(BigDecimal.ZERO, BigDecimal.ZERO)).isEqualTo(new BigDecimal("0"));
	}
}
