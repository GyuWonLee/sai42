package a509.sai42.recommendation.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import a509.sai42.recommendation.repository.RecommendationListQueryRepository.TaskReason;

/** 저장된 추천 이유가 없을 때 과업 비교 결과로 만드는 카드 문구. */
class TaskReasonPhraseTest {

	@Test
	void readable_best_task_gives_fixed_phrase_with_counts() {
		UUID result = UUID.randomUUID();
		assertThat(RecommendationListQueryService.taskReason(new TaskReason(result, "PARTIAL", 3, 10), Set.of(result)))
			.isEqualTo("과업 10개 중 3개에서 일부가 겹치는 수행 실적을 확인했습니다.");
	}

	@Test
	void unreadable_or_missing_task_gives_no_reason() {
		UUID result = UUID.randomUUID();
		assertThat(RecommendationListQueryService.taskReason(new TaskReason(result, "DIRECT", 1, 2), Set.of())).isNull();
		assertThat(RecommendationListQueryService.taskReason(null, Set.of(result))).isNull();
		assertThat(RecommendationListQueryService.taskReason(new TaskReason(result, "UNKNOWN", 1, 2), Set.of(result))).isNull();
	}
}
