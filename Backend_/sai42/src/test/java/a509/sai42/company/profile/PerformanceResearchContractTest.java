package a509.sai42.company.profile;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import a509.sai42.company.api.PerformanceRecord;
import a509.sai42.company.api.PerformanceRecord.AgencyKind;
import a509.sai42.company.api.PerformanceRecord.AmountBasis;
import a509.sai42.company.api.PerformanceRecord.AmountScope;
import a509.sai42.company.api.PerformanceRecord.PerformanceType;
import a509.sai42.company.api.PerformanceRecord.ResearchDetails;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.json.JsonMapper;

/**
 * NTIS 연구 정보·기관 종류(과업 적합도 실적 설명용) 추가의 호환: 옛 고정본(053)을 읽을 수 있고, 값이 없으면 프로필 해시
 * 조각이 비어 기존 해시가 그대로다.
 */
@IntegrationTest
class PerformanceResearchContractTest {

	private static final ResearchDetails RESEARCH = new ResearchDetails("문서 검색 정확도를 높인다", true,
		"검색 모델을 개발한다", false, List.of("문서 검색", "AI"));

	@Autowired
	JsonMapper jsonMapper;

	@Test
	void 새_필드가_없는_옛_고정본도_읽히고_새_필드는_비어_있다() {
		PerformanceRecord legacy = record(null, null);
		String json = FrozenInputs.of(List.of(legacy), List.of()).write(jsonMapper);
		String old = json.replaceAll(",?\"(research|agencyKind)\":null", "");
		assertThat(old).doesNotContain("research", "agencyKind");

		assertThat(FrozenInputs.read(jsonMapper, old).records().getFirst()).isEqualTo(legacy);
	}

	@Test
	void 새_값은_고정본에_그대로_남는다() {
		PerformanceRecord rnd = record(RESEARCH, AgencyKind.MANAGING_AGENCY);

		String json = FrozenInputs.of(List.of(rnd), List.of()).write(jsonMapper);

		assertThat(json).contains("\"goalTruncated\":true", "\"agencyKind\":\"MANAGING_AGENCY\"");
		assertThat(FrozenInputs.read(jsonMapper, json).records().getFirst()).isEqualTo(rnd);
	}

	@Test
	void 값이_없으면_해시_조각이_비어_기존_해시가_유지되고_값이_바뀌면_달라진다() {
		assertThat(ProfileFinalizer.researchHash(record(null, null))).isEmpty();
		assertThat(ProfileFinalizer.researchHash(record(null, AgencyKind.ORDER_AGENCY)))
			.isEqualTo("\tresearch\tORDER_AGENCY\t");
		assertThat(ProfileFinalizer.researchHash(record(RESEARCH, AgencyKind.ORDER_AGENCY)))
			.isEqualTo(ProfileFinalizer.researchHash(record(RESEARCH, AgencyKind.ORDER_AGENCY)))
			.isNotEqualTo(ProfileFinalizer.researchHash(record(new ResearchDetails("문서 검색 정확도를 높인다", false,
				"검색 모델을 개발한다", false, List.of("문서 검색", "AI")), AgencyKind.ORDER_AGENCY)));
	}

	private static PerformanceRecord record(ResearchDetails research, AgencyKind agencyKind) {
		return new PerformanceRecord(UUID.fromString("00000000-0000-4000-8000-000000000231"),
			PerformanceType.RND_PROJECT, "AI 기반 문서 검색", "정보통신기획평가원", null, null, LocalDate.of(2025, 1, 1),
			LocalDate.of(2025, 12, 31), "NTIS_PROJECT", "PUBLIC_SOURCE_CONFIRMED", null, null, AmountScope.UNKNOWN,
			AmountBasis.NONE, null, null, List.of(), null, null, null, null, null, null, null, research, agencyKind);
	}
}
