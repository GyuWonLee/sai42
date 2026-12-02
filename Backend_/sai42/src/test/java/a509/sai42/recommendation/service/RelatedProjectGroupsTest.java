package a509.sai42.recommendation.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import a509.sai42.company.api.PerformanceRecord;
import a509.sai42.company.api.PerformanceRecord.LinkStatus;
import a509.sai42.recommendation.repository.RecommendationListQueryRepository;

/** 8.1 유사 실적 건수: NTIS 같은 과제를 두 번 세지 않는다(BE1 권장). */
class RelatedProjectGroupsTest {

	static final LocalDate START = LocalDate.of(2023, 4, 1), END = LocalDate.of(2025, 12, 31);

	static PerformanceRecord ntis(String title, LocalDate start, LocalDate end, LinkStatus status, List<String> linked) {
		var composition = linked == null ? null : new PerformanceRecord.AmountComposition(linked, List.of(), List.of(),
			PerformanceRecord.Completeness.UNKNOWN, Instant.parse("2026-11-01T00:00:00Z"), List.of());
		return new PerformanceRecord(UUID.randomUUID(), PerformanceRecord.PerformanceType.RND_PROJECT, title, "정보통신기획평가원", null, null,
			start, end, "NTIS_PROJECT", "PUBLIC_SOURCE_CONFIRMED", null, null, PerformanceRecord.AmountScope.UNKNOWN,
			PerformanceRecord.AmountBasis.NONE, null, null, List.of(), status, null, null, composition, null, null, null);
	}

	static Integer count(Map<UUID, UUID> groups, Set<UUID> projects) {
		var facts = new RecommendationListQueryRepository.CardFacts(new RecommendationListQueryRepository.EligibilityCount(0, 0),
			List.of(new RecommendationListQueryRepository.RelatedTask(UUID.randomUUID(), projects)));
		return RecommendationListQueryService.relatedProjectCount(facts, Set.of(facts.relatedTasks().getFirst().resultId()), groups);
	}

	@Test
	void 과제명과_총_기간이_같은_POSSIBLE_DUPLICATE는_한_건으로_센다() {
		var a = ntis("AI 문서 검색 엔진 개발", START, END, LinkStatus.POSSIBLE_DUPLICATE, null);
		var b = ntis(" AI  문서 검색 엔진 개발 ", START, END, LinkStatus.POSSIBLE_DUPLICATE, null);
		var other = ntis("AI 문서 검색 엔진 개발", START, END.plusYears(1), LinkStatus.POSSIBLE_DUPLICATE, null);
		var groups = RelatedProjectGroups.representatives(List.of(a, b, other));
		assertThat(count(groups, Set.of(a.recordId(), b.recordId()))).isEqualTo(1);
		assertThat(count(groups, Set.of(a.recordId(), b.recordId(), other.recordId()))).as("총 기간이 다르면 다른 과제").isEqualTo(2);
	}

	@Test
	void 연결_과제번호가_겹치는_CONFLICT는_한_건으로_센다() {
		var a = ntis("과제 1차년도", START, END, LinkStatus.CONFLICT, List.of("1711000001", "1711000002"));
		var b = ntis("과제 2차년도", START.plusYears(1), END, LinkStatus.CONFLICT, List.of("1711000002", "1711000003"));
		var c = ntis("과제 3차년도", START.plusYears(2), END, LinkStatus.CONFLICT, List.of("1711000003"));
		var apart = ntis("다른 과제", START, END, LinkStatus.CONFLICT, List.of("1711999999"));
		var groups = RelatedProjectGroups.representatives(List.of(a, b, c, apart));
		assertThat(count(groups, Set.of(a.recordId(), b.recordId(), c.recordId()))).as("이어서 겹치면 한 묶음").isEqualTo(1);
		assertThat(count(groups, Set.of(a.recordId(), apart.recordId()))).isEqualTo(2);
	}

	@Test
	void 그_밖의_상태와_스냅숏_밖_ID는_묶지_않는다() {
		var linked1 = ntis("같은 이름", START, END, LinkStatus.LINKED, List.of("1"));
		var linked2 = ntis("같은 이름", START, END, LinkStatus.LINKED, List.of("1"));
		var single1 = ntis("단독", null, null, LinkStatus.SINGLE, null);
		var single2 = ntis("단독", null, null, LinkStatus.SINGLE, null);
		var groups = RelatedProjectGroups.representatives(List.of(linked1, linked2, single1, single2));
		UUID outside = UUID.randomUUID();
		assertThat(count(groups, Set.of(linked1.recordId(), linked2.recordId(), single1.recordId(), single2.recordId(), outside)))
			.isEqualTo(5);
		assertThat(count(Map.of(), Set.of(linked1.recordId(), linked2.recordId()))).as("스냅숏을 못 읽으면 ID 그대로").isEqualTo(2);
	}

	/** 원본 총 기간이 없는 단독 행: BE1은 기간을 그 행의 연도 기간으로 채운다(금액 구성 줄 하나와 같은 기간). */
	static PerformanceRecord yearOnly(String title, int year) {
		LocalDate start = LocalDate.of(year, 1, 1), end = LocalDate.of(year, 12, 31);
		var line = new PerformanceRecord.AmountLine("17110000" + year, year, start, end, null, null, null, Instant.parse("2026-11-01T00:00:00Z"), null);
		var composition = new PerformanceRecord.AmountComposition(List.of(), List.of(line), List.of(), PerformanceRecord.Completeness.UNKNOWN,
			Instant.parse("2026-11-01T00:00:00Z"), List.of(PerformanceRecord.HoldReason.LINK_SCOPE_UNKNOWN));
		return new PerformanceRecord(UUID.randomUUID(), PerformanceRecord.PerformanceType.RND_PROJECT, title, "정보통신기획평가원", null, null,
			start, end, "NTIS_PROJECT", "PUBLIC_SOURCE_CONFIRMED", null, null, PerformanceRecord.AmountScope.UNKNOWN,
			PerformanceRecord.AmountBasis.NONE, null, null, List.of(), LinkStatus.POSSIBLE_DUPLICATE, null, null, composition, null, null, null);
	}

	@Test
	void 원본_총_기간이_없는_POSSIBLE_DUPLICATE는_연도_기간이_달라도_과제명이_같으면_한_건이다() {
		var y2024 = yearOnly("AI 문서 검색 엔진 개발", 2024);
		var y2025 = yearOnly(" AI 문서  검색 엔진 개발", 2025);
		var otherTitle = yearOnly("다른 과제", 2025);
		var noPeriod1 = ntis("기간 모름", null, null, LinkStatus.POSSIBLE_DUPLICATE, null);
		var noPeriod2 = ntis("기간 모름", null, null, LinkStatus.POSSIBLE_DUPLICATE, null);
		// 원본 총 기간이 있는 행(여러 해 총 기간 ≠ 그 해 기간)은 총 기간 없는 행과 묶지 않는다(BE1 키가 다름)
		var declared = ntis("AI 문서 검색 엔진 개발", START, END, LinkStatus.POSSIBLE_DUPLICATE, List.of());
		var groups = RelatedProjectGroups.representatives(List.of(y2024, y2025, otherTitle, noPeriod1, noPeriod2, declared));
		assertThat(count(groups, Set.of(y2024.recordId(), y2025.recordId()))).isEqualTo(1);
		assertThat(count(groups, Set.of(noPeriod1.recordId(), noPeriod2.recordId()))).as("기간을 아예 모르는 행도 BE1처럼 과제명으로").isEqualTo(1);
		assertThat(count(groups, Set.of(y2024.recordId(), otherTitle.recordId(), declared.recordId()))).isEqualTo(3);
		assertThat(RelatedProjectGroups.withoutDeclaredTotalPeriod(declared)).isFalse();
	}
}
