package a509.sai42.company.profile.collect;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;

import org.junit.jupiter.api.Test;

/**
 * 수집기 공용 값 읽기(날짜·숫자·사업자번호). 형식이 다르면 예외 없이 null(모름)이다.
 */
class SourceRecordsParsingTest {

	@Test
	void yyyyMMdd_날짜는_앞뒤_공백을_허용하고_형식이_다르면_null이다() {
		assertThat(SourceRecords.basicDate("20240301")).isEqualTo(LocalDate.of(2024, 3, 1));
		assertThat(SourceRecords.basicDate(" 20240301 ")).isEqualTo(LocalDate.of(2024, 3, 1));
		assertThat(SourceRecords.basicDate("2024-03-01")).isNull();
		assertThat(SourceRecords.basicDate("20241399")).isNull();
		assertThat(SourceRecords.basicDate(null)).isNull();
	}

	@Test
	void ISO_날짜는_뒤에_시각이_붙어도_앞_10자리로_읽는다() {
		assertThat(SourceRecords.parseIsoDate("2024-03-01")).isEqualTo(LocalDate.of(2024, 3, 1));
		assertThat(SourceRecords.parseIsoDate("2024-03-01 00:00:00.0")).isEqualTo(LocalDate.of(2024, 3, 1));
		assertThat(SourceRecords.parseIsoDate("2024-03-01T09:00:00")).isEqualTo(LocalDate.of(2024, 3, 1));
		assertThat(SourceRecords.parseIsoDate("20240301")).isNull();
		assertThat(SourceRecords.parseIsoDate("")).isNull();
		assertThat(SourceRecords.parseIsoDate(null)).isNull();
	}

	@Test
	void 숫자는_천_단위_쉼표와_공백을_허용하고_숫자가_아니면_null이다() {
		assertThat(SourceRecords.decimal("1,234,000")).isEqualByComparingTo("1234000");
		assertThat(SourceRecords.decimal(" 12.5 ")).isEqualByComparingTo("12.5");
		assertThat(SourceRecords.decimal("0")).isEqualByComparingTo("0");
		assertThat(SourceRecords.decimal("abc")).isNull();
		assertThat(SourceRecords.decimal(" ")).isNull();
		assertThat(SourceRecords.decimal(null)).isNull();
	}

	@Test
	void 사업자번호는_숫자만_남긴다() {
		assertThat(SourceRecords.digits("562-88-00151")).isEqualTo("5628800151");
		assertThat(SourceRecords.digits("SECRET")).isNull();
	}
}
