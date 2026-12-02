package a509.sai42.company.affiliation;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class CompanyNamesTest {

	@Test
	void 법인_표기_공백_기호_차이는_같은_이름으로_본다() {
		assertThat(CompanyNames.differs("삼성전자", "삼성전자(주)")).isFalse();
		assertThat(CompanyNames.differs("삼성전자 주식회사", "㈜삼성전자")).isFalse();
		assertThat(CompanyNames.differs("사이42", "(주) 사이 42")).isFalse();
		assertThat(CompanyNames.differs("SAI42 Co., Ltd.", "sai42")).isFalse();
	}

	@Test
	void 정규화_후에도_다르면_다른_이름이고_한쪽이_없으면_비교하지_않는다() {
		assertThat(CompanyNames.differs("사이42", "네이버(주)")).isTrue();
		assertThat(CompanyNames.differs(null, "네이버(주)")).isFalse();
		assertThat(CompanyNames.differs("사이42", null)).isFalse();
	}

	@Test
	void 마스킹은_첫_글자와_마지막_글자만_남기고_길이를_드러내지_않는다() {
		assertThat(CompanyNames.mask("테스트기업")).isEqualTo("테***업");
		assertThat(CompanyNames.mask("사이42 주식회사")).isEqualTo("사***사");
		assertThat(CompanyNames.mask("가나다")).isEqualTo("가***다");
		assertThat(CompanyNames.mask("가나")).isEqualTo("가*");
		assertThat(CompanyNames.mask("가")).isEqualTo("*");
		assertThat(CompanyNames.mask("  테스트기업  ")).isEqualTo("테***업");
		assertThat(CompanyNames.mask(" ")).isNull();
		assertThat(CompanyNames.mask(null)).isNull();
	}
}
