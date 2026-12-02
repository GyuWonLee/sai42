package a509.sai42.company.document;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import a509.sai42.company.api.DocumentValidity.CertificationValidity;
import a509.sai42.company.api.DocumentValidity.Source;
import a509.sai42.company.document.DocumentValidityView.Status;

/**
 * 자료함 유효기간 표시 기준: 오늘이 시작일부터 마지막 날(포함)까지면 유효, 여러 인증이면 만료 → 시작 전 → 유효 순으로 보인다.
 */
class DocumentValidityViewTest {

	private static final LocalDate TODAY = LocalDate.of(2026, 11, 7);

	@Test
	void 마지막_날까지는_유효하고_다음_날부터_만료다() {
		assertThat(DocumentValidityView.Summary.of(List.of(cert(null, TODAY)), TODAY))
			.isEqualTo(new DocumentValidityView.Summary(Status.VALID, TODAY));
		assertThat(DocumentValidityView.Summary.of(List.of(cert(null, TODAY.minusDays(1))), TODAY).validity())
			.isEqualTo(Status.EXPIRED);
	}

	@Test
	void 시작일_전이면_시작_전이고_시작일_당일부터_유효다() {
		LocalDate end = TODAY.plusYears(1);
		assertThat(status(cert(TODAY.plusDays(1), end))).isEqualTo(Status.NOT_YET_VALID);
		assertThat(status(cert(TODAY, end))).isEqualTo(Status.VALID);
		// 마지막 날이 없으면 시작 전만 알 수 있다
		assertThat(status(cert(TODAY.plusDays(1), null))).isEqualTo(Status.NOT_YET_VALID);
		assertThat(status(cert(TODAY.minusDays(1), null))).isEqualTo(Status.UNKNOWN);
		// 시작일이 마지막 날보다 늦게 잘못 적혀 있어도 지났으면 만료
		assertThat(status(cert(TODAY.plusDays(5), TODAY.minusDays(1)))).isEqualTo(Status.EXPIRED);
	}

	@Test
	void 여러_인증이면_만료_시작_전_유효_순이고_날짜는_가장_빨리_끝나는_것이다() {
		LocalDate soon = TODAY.plusDays(10);
		CertificationValidity valid = cert(null, soon);
		CertificationValidity notYet = cert(TODAY.plusDays(3), TODAY.plusYears(1));
		CertificationValidity expired = cert(null, TODAY.minusDays(1));
		assertThat(DocumentValidityView.Summary.of(List.of(cert(null, TODAY.plusYears(1)), cert(null, null), valid),
			TODAY)).isEqualTo(new DocumentValidityView.Summary(Status.VALID, soon));
		assertThat(DocumentValidityView.Summary.of(List.of(valid, notYet), TODAY))
			.isEqualTo(new DocumentValidityView.Summary(Status.NOT_YET_VALID, soon));
		assertThat(DocumentValidityView.Summary.of(List.of(notYet, expired, valid), TODAY).validity())
			.isEqualTo(Status.EXPIRED);
		assertThat(DocumentValidityView.Summary.of(List.of(cert(null, null)), TODAY))
			.isEqualTo(new DocumentValidityView.Summary(Status.UNKNOWN, null));
		assertThat(DocumentValidityView.Summary.of(List.of(), TODAY))
			.isEqualTo(new DocumentValidityView.Summary(Status.UNKNOWN, null));
		assertThat(DocumentValidityView.Certification.of(List.of(cert(null, null), expired, notYet), TODAY))
			.extracting(DocumentValidityView.Certification::validity)
			.containsExactly(Status.UNKNOWN, Status.EXPIRED, Status.NOT_YET_VALID);
	}

	@Test
	void 무기한은_마지막_날이_없어도_시작했으면_유효이고_시작_전이면_시작_전이다() {
		assertThat(status(noExpiry(null))).isEqualTo(Status.VALID);
		assertThat(status(noExpiry(TODAY))).isEqualTo(Status.VALID);
		assertThat(status(noExpiry(TODAY.plusDays(1)))).isEqualTo(Status.NOT_YET_VALID);
		assertThat(DocumentValidityView.Certification.of(List.of(noExpiry(null)), TODAY).getFirst().noExpiry()).isTrue();
		// 무기한이 아니면서 마지막 날이 없으면 여전히 모름
		assertThat(status(cert(null, null))).isEqualTo(Status.UNKNOWN);
	}

	private static CertificationValidity noExpiry(LocalDate validFrom) {
		return new CertificationValidity(UUID.randomUUID(), "벤처기업 확인", "VENTURE", validFrom, null, true, "테스트기업",
			Source.DOCUMENT_REVIEW);
	}

	private static Status status(CertificationValidity certification) {
		return DocumentValidityView.Certification.of(List.of(certification), TODAY).getFirst().validity();
	}

	private static CertificationValidity cert(LocalDate validFrom, LocalDate validUntil) {
		return new CertificationValidity(UUID.randomUUID(), "ISO 9001", "ISO_9001", validFrom, validUntil, "테스트기업",
			Source.DOCUMENT_REVIEW);
	}
}
