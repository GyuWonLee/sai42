package a509.sai42.company.profile;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import a509.sai42.company.api.PerformanceRecord;
import a509.sai42.company.api.PerformanceRecord.AmountBasis;
import a509.sai42.company.api.PerformanceRecord.AmountScope;
import a509.sai42.company.api.PerformanceRecord.CompletionStatus;
import a509.sai42.company.api.PerformanceRecord.PerformanceType;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.json.JsonMapper;

/**
 * 실적 계약일·완료 정보(010 판정용) 추가의 호환: 운영 JsonMapper로 옛 고정본(053)을 읽을 수 있고, 값이 없으면 프로필 해시
 * 조각이 비어 기존 해시가 그대로다.
 */
@IntegrationTest
class PerformanceCompletionContractTest {

	@Autowired
	JsonMapper jsonMapper;

	@Test
	void 새_필드가_없는_옛_고정본도_읽히고_새_필드는_비어_있다() {
		PerformanceRecord legacy = record(null, null, null);
		String json = FrozenInputs.of(List.of(legacy), List.of()).write(jsonMapper);
		// 옛 고정본에는 새 키가 아예 없다
		String old = json.replaceAll(",?\"(contractDate|completionStatus|completedDate)\":null", "");
		assertThat(old).doesNotContain("contractDate", "completionStatus", "completedDate");

		PerformanceRecord read = FrozenInputs.read(jsonMapper, old).records().getFirst();

		assertThat(read).isEqualTo(legacy);
	}

	@Test
	void 새_값은_고정본에_그대로_남는다() {
		PerformanceRecord completed = record(LocalDate.of(2025, 3, 2), CompletionStatus.COMPLETED,
			LocalDate.of(2025, 12, 31));

		String json = FrozenInputs.of(List.of(completed), List.of()).write(jsonMapper);

		assertThat(json).contains("\"contractDate\":\"2025-03-02\"", "\"completionStatus\":\"COMPLETED\"",
			"\"completedDate\":\"2025-12-31\"");
		assertThat(FrozenInputs.read(jsonMapper, json).records().getFirst()).isEqualTo(completed);
	}

	@Test
	void 값이_없으면_해시_조각이_비어_기존_해시가_유지되고_값이_생기면_달라진다() {
		assertThat(ProfileFinalizer.completionHash(record(null, null, null))).isEmpty();
		assertThat(ProfileFinalizer.completionHash(record(LocalDate.of(2025, 3, 2), null, null)))
			.isEqualTo("\tcompletion\t2025-03-02\tnull\tnull");
		assertThat(ProfileFinalizer.completionHash(record(null, CompletionStatus.COMPLETED, null)))
			.isNotEqualTo(ProfileFinalizer.completionHash(record(null, CompletionStatus.IN_PROGRESS, null)));
	}

	private static PerformanceRecord record(LocalDate contractDate, CompletionStatus status, LocalDate completedDate) {
		return new PerformanceRecord(UUID.fromString("00000000-0000-4000-8000-000000000221"),
			PerformanceType.PROCUREMENT_CONTRACT, "데이터 구축 용역", "조달청", null, null, LocalDate.of(2025, 3, 3),
			LocalDate.of(2025, 12, 31), "G2B_AWARD", "PUBLIC_SOURCE_CONFIRMED", null, null, AmountScope.UNKNOWN,
			AmountBasis.NONE, null, null, List.of(), null, null, null, null, contractDate, status, completedDate);
	}
}
