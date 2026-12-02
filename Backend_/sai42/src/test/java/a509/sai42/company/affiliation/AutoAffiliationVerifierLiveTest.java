package a509.sai42.company.affiliation;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;

import a509.sai42.company.affiliation.AffiliationEnums.HomepageSource;
import a509.sai42.company.affiliation.AutoAffiliationVerifier.AutoAffiliationResult;
import a509.sai42.company.affiliation.AutoAffiliationVerifier.AutoResultReason;
import a509.sai42.company.affiliation.AutoAffiliationVerifier.BusinessCheck;
import a509.sai42.support.IntegrationTest;

/**
 * 실제 공공 API 호출 확인(수동 실행 전용). 평소 빌드·CI에서는 건너뛴다.
 * 실행: LIVE_API_TEST=true와 OPEN_DATA_PORTAL_SERVICE_KEY·DART_API_KEY 환경 변수를 넣고
 * ./gradlew test --tests "*AutoAffiliationVerifierLiveTest"
 */
@IntegrationTest
@EnabledIfEnvironmentVariable(named = "LIVE_API_TEST", matches = "true")
class AutoAffiliationVerifierLiveTest {

	@Autowired
	AutoAffiliationVerifier verifier;

	@Test
	void 삼성전자_사업자번호와_회사_도메인_이메일은_금융위_홈페이지로_자동_확인된다() {
		AutoAffiliationResult result = verifier.verify("1248100998", "sample-0fd660a0@example.invalid");

		assertThat(result.businessCheck()).isEqualTo(BusinessCheck.ACTIVE);
		assertThat(result.reason()).isEqualTo(AutoResultReason.MATCHED);
		assertThat(result.homepageSource()).isEqualTo(HomepageSource.FSC);
	}

	@Test
	void 다른_회사_도메인_이메일은_불일치다() {
		AutoAffiliationResult result = verifier.verify("1248100998", "sample-9ea3f14d@example.invalid");

		assertThat(result.reason()).isEqualTo(AutoResultReason.DOMAIN_MISMATCH);
	}
}
