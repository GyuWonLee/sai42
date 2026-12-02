package a509.sai42.notice.preparation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import a509.sai42.common.domain.DataBasis;
import a509.sai42.company.api.CompanyDocumentValidityQueryService;
import a509.sai42.company.api.CompanyProfileQueryService;
import a509.sai42.company.api.DocumentValidity;
import a509.sai42.company.api.DocumentValidity.CertificationValidity;
import a509.sai42.company.api.DocumentValidity.Source;
import a509.sai42.notice.preparation.DocumentValidityJudge.Judgement;
import a509.sai42.notice.preparation.DocumentValidityJudge.Status;

/** PRE-003B 2차 유효기간·기업명 판정(BE1 11-07 기준). */
class DocumentValidityJudgeTest {

	private static final LocalDate DEADLINE = LocalDate.of(2026, 12, 1);

	private static CertificationValidity cert(String type, String name, LocalDate from, LocalDate until, String holder) {
		return new CertificationValidity(UUID.randomUUID(), name, type, from, until, holder, Source.DOCUMENT_REVIEW);
	}

	private static Judgement judge(List<CertificationValidity> certs, String item, String company) {
		return DocumentValidityJudge.judge(certs, DEADLINE, item, company);
	}

	@Test
	void 마감일이_시작일과_끝나는_날_사이면_당일_포함_유효다() {
		assertThat(judge(List.of(cert("ISO_9001", "ISO 9001", DEADLINE, DEADLINE, null)), "ISO 9001 인증서", null).validity())
			.isEqualTo(Status.VALID);
		assertThat(judge(List.of(cert("ISO_9001", "ISO 9001", DEADLINE.minusYears(1), DEADLINE.minusDays(1), null)),
			"ISO 9001 인증서", null)).isEqualTo(new Judgement(Status.EXPIRED, DEADLINE.minusDays(1), false));
		assertThat(judge(List.of(cert("ISO_9001", "ISO 9001", DEADLINE.plusDays(1), DEADLINE.plusYears(1), null)),
			"ISO 9001 인증서", null).validity()).isEqualTo(Status.NOT_YET_VALID);
	}

	@Test
	void 인증_값이_없거나_끝나는_날이_없으면_UNKNOWN이고_추천에서_빼지_않는다() {
		assertThat(judge(List.of(), "사업자등록증", null)).isEqualTo(Judgement.UNKNOWN);
		Judgement noEnd = judge(List.of(cert("ISO_9001", "ISO 9001", DEADLINE.minusYears(1), null, null)), "ISO", null);
		assertThat(noEnd.validity()).isEqualTo(Status.UNKNOWN);
		assertThat(noEnd.suggestable()).isTrue();
	}

	@Test
	void 인증이_여럿이면_항목과_맞는_인증을_고르고_없으면_가장_빨리_끝나는_인증으로_본다() {
		CertificationValidity iso9001 = cert("ISO_9001", "ISO 9001", null, DEADLINE.minusDays(1), null);
		CertificationValidity iso27001 = cert("ISO_27001", "ISO 27001", null, DEADLINE.plusYears(1), null);
		// 항목이 27001이면 27001로 판정(9001이 만료여도 유효)
		assertThat(judge(List.of(iso9001, iso27001), "ISO 27001 정보보호 인증서", null).validity()).isEqualTo(Status.VALID);
		// 맞는 인증이 없으면 가장 빨리 끝나는 9001 기준 → 만료
		assertThat(judge(List.of(iso27001, iso9001), "품질 인증서", null).validity()).isEqualTo(Status.EXPIRED);
	}

	@Test
	void 기업명은_주식회사_표기와_공백을_빼고_비교하고_한쪽이_없으면_비교하지_않는다() {
		assertThat(judge(List.of(cert("ISO_9001", "ISO 9001", null, DEADLINE, "(주) 포티투 마루")), "ISO 9001",
			"주식회사포티투마루").holderMismatch()).isFalse();
		assertThat(judge(List.of(cert("ISO_9001", "ISO 9001", null, DEADLINE, "㈜포티투마루")), "ISO 9001",
			"포티투마루 주식회사").holderMismatch()).isFalse();
		Judgement other = judge(List.of(cert("ISO_9001", "ISO 9001", null, DEADLINE, "다른회사(주)")), "ISO 9001",
			"포티투마루");
		assertThat(other.holderMismatch()).isTrue();
		assertThat(other.suggestable()).isFalse();
		assertThat(judge(List.of(cert("ISO_9001", "ISO 9001", null, DEADLINE, null)), "ISO 9001", "포티투마루")
			.holderMismatch()).isFalse();
		assertThat(judge(List.of(cert("ISO_9001", "ISO 9001", null, DEADLINE, "다른회사")), "ISO 9001", null)
			.holderMismatch()).isFalse();
	}

	@Test
	void 무기한_인증은_끝나는_날_조건을_통과하고_시작일은_따로_본다() {
		CertificationValidity noExpiry = new CertificationValidity(UUID.randomUUID(), "ISO 9001", "ISO_9001",
			DEADLINE.minusYears(1), null, true, null, Source.DOCUMENT_REVIEW);
		assertThat(judge(List.of(noExpiry), "ISO 9001", null).validity()).isEqualTo(Status.VALID);
		// 시작 전이면 무기한이어도 NOT_YET_VALID
		CertificationValidity notStarted = new CertificationValidity(UUID.randomUUID(), "ISO 9001", "ISO_9001",
			DEADLINE.plusDays(1), null, true, null, Source.DOCUMENT_REVIEW);
		assertThat(judge(List.of(notStarted), "ISO 9001", null).validity()).isEqualTo(Status.NOT_YET_VALID);
		// 무기한 표시가 있으면 끝나는 날 값이 남아 있어도 끝나는 날로 판정하지 않는다
		CertificationValidity flaggedWithOldEnd = new CertificationValidity(UUID.randomUUID(), "ISO 9001", "ISO_9001",
			DEADLINE.minusYears(2), DEADLINE.minusYears(1), true, null, Source.DOCUMENT_REVIEW);
		assertThat(judge(List.of(flaggedWithOldEnd), "ISO 9001", null).validity()).isEqualTo(Status.VALID);
		// 여럿이면 무기한은 가장 늦게 끝나는 것으로 본다(항목과 맞는 인증이 없을 때 가장 빨리 끝나는 인증 기준은 그대로)
		CertificationValidity expiring = cert("ISO_27001", "ISO 27001", DEADLINE.minusYears(1), DEADLINE.minusDays(1), null);
		assertThat(judge(List.of(noExpiry, expiring), "품질 인증서", null).validity()).isEqualTo(Status.EXPIRED);
		// 끝나는 날을 모르는 인증과 무기한 인증이 함께 있으면 목록 순서와 관계없이 모르는 쪽(UNKNOWN)으로 본다
		CertificationValidity unknownEnd = cert("ISO_9001", "ISO 9001", DEADLINE.minusYears(1), null, null);
		assertThat(judge(List.of(noExpiry, unknownEnd), "ISO 9001", null).validity()).isEqualTo(Status.UNKNOWN);
		assertThat(judge(List.of(unknownEnd, noExpiry), "ISO 9001", null).validity()).isEqualTo(Status.UNKNOWN);
	}

	@Test
	void 만료와_시작_전은_새_추천에서_뺀다() {
		assertThat(new Judgement(Status.EXPIRED, DEADLINE, false).suggestable()).isFalse();
		assertThat(new Judgement(Status.NOT_YET_VALID, DEADLINE, false).suggestable()).isFalse();
		assertThat(new Judgement(Status.VALID, DEADLINE, false).suggestable()).isTrue();
	}

	@Test
	void 관리자_변경_재확인_보류_서류는_유효해도_새_추천에서_빼고_보류로_표시한다() {
		UUID held = UUID.randomUUID();
		UUID normal = UUID.randomUUID();
		CertificationValidity valid = cert("ISO_9001", "ISO 9001", DEADLINE.minusDays(10), DEADLINE.plusDays(10), null);
		var basis = new DocumentValidityJudge.Basis(DEADLINE, null, java.util.Map.of(
			held, new DocumentValidity(held, List.of(valid), true),
			normal, new DocumentValidity(normal, List.of(valid))));

		Judgement h = basis.judge(held, "ISO 9001 인증서");
		assertThat(h.reviewPending()).isTrue();
		assertThat(h.suggestable()).isFalse();
		// 보류 중 값은 BE1이 빼서 주므로 보통 빈 목록 → UNKNOWN이어도 보류면 제외
		var emptyHeld = new DocumentValidityJudge.Basis(DEADLINE, null,
			java.util.Map.of(held, new DocumentValidity(held, List.of(), true)));
		assertThat(emptyHeld.judge(held, "ISO 9001 인증서").validity()).isEqualTo(Status.UNKNOWN);
		assertThat(emptyHeld.judge(held, "ISO 9001 인증서").suggestable()).isFalse();

		Judgement n = basis.judge(normal, "ISO 9001 인증서");
		assertThat(n.reviewPending()).isFalse();
		assertThat(n.suggestable()).isTrue();
	}

	@Test
	void 마감_시각은_한국_날짜로_바꾸고_미확정이면_오늘이며_문서는_100개씩_나눠_조회한다() {
		CompanyDocumentValidityQueryService validities = mock(CompanyDocumentValidityQueryService.class);
		CompanyProfileQueryService profiles = mock(CompanyProfileQueryService.class);
		when(profiles.findLatestProfile(any(), eq(DataBasis.COMPANY_SHARED))).thenReturn(Optional.empty());
		List<Integer> batchSizes = new ArrayList<>();
		when(validities.findConfirmed(any(), any())).thenAnswer(inv -> {
			Collection<UUID> ids = inv.getArgument(1);
			batchSizes.add(ids.size());
			return ids.stream().map(id -> new DocumentValidity(id, List.of())).toList();
		});
		Clock clock = Clock.fixed(Instant.parse("2026-11-07T16:00:00Z"), ZoneOffset.UTC); // 한국 11-08 01:00
		DocumentValidityJudge judge = new DocumentValidityJudge(validities, profiles, clock);
		UUID company = UUID.randomUUID();
		List<UUID> docs = new ArrayList<>();
		for (int i = 0; i < 230; i++) {
			docs.add(UUID.randomUUID());
		}

		// 2026-11-30T15:30Z = 한국 12-01 00:30 → 12-01
		var basis = judge.basis(company, docs, Instant.parse("2026-11-30T15:30:00Z"));
		assertThat(basis.referenceDate()).isEqualTo(LocalDate.of(2026, 12, 1));
		assertThat(batchSizes).containsExactly(100, 100, 30);
		assertThat(basis.documents()).hasSize(230);
		verify(validities, times(3)).findConfirmed(eq(company), any());

		assertThat(judge.basis(company, docs.subList(0, 1), null).referenceDate()).isEqualTo(LocalDate.of(2026, 11, 8));
	}
}
