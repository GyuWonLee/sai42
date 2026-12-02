package a509.sai42.integration.procurement.notice;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import a509.sai42.support.IntegrationTest;

/**
 * 나라장터 입찰공고정보서비스 설정이 기본값으로 02 버전(운영계정 트래픽 적용, 2026-11-14)에 묶이는지 확인한다.
 */
@IntegrationTest
class BidNoticeApiPropertiesBindingTest {

	@Autowired
	BidNoticeApiProperties properties;

	@Test
	void 기본값은_02_버전_주소와_오퍼레이션_접미사다() {
		assertThat(properties.baseUrl()).isEqualTo("https://apis.data.go.kr/1230000/ad/BidPublicInfoService02");
		assertThat(properties.operationSuffix()).isEqualTo("02");
		assertThat(properties.operationPath(NoticeConditionApiClient.SERVICE_BASE_AMOUNT_OPERATION))
			.isEqualTo("/getBidPblancListInfoServcBsisAmount02");
	}
}
