package a509.sai42.common.logging;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class SensitiveDataMaskerTest {

	private final SensitiveDataMasker masker = SensitiveDataMasker.defaults();

	@Test
	void 공공데이터_인증키는_대소문자와_관계없이_가린다() {
		String url = "https://apis.data.go.kr/B552015/NpsBplcInfoInqireServiceV2/getBassInfoSearchV2"
			+ "?serviceKey=abc%2B123&pageNo=1&ServiceKey=XYZ";

		assertThat(masker.maskText(url)).isEqualTo(
			"https://apis.data.go.kr/B552015/NpsBplcInfoInqireServiceV2/getBassInfoSearchV2"
				+ "?serviceKey=****&pageNo=1&ServiceKey=****");
	}

	@Test
	void DART_KIPRIS_NTIS_키도_가린다() {
		assertThat(masker.maskText("/api/company.json?crtfc_key=secret&corp_code=00126380"))
			.isEqualTo("/api/company.json?crtfc_key=****&corp_code=00126380");
		assertThat(masker.maskText("applicantNameSearchInfo?applicant=x&accessKey=secret"))
			.isEqualTo("applicantNameSearchInfo?applicant=x&accessKey=****");
		assertThat(masker.maskText("openApiList.do?apprvKey=secret&query=ai"))
			.isEqualTo("openApiList.do?apprvKey=****&query=ai");
		assertThat(masker.maskText("?access_key=secret&apprv_key=secret2"))
			.isEqualTo("?access_key=****&apprv_key=****");
	}

	@Test
	void S3_서명_URL의_인증_쿼리를_가린다() {
		String url = "https://bucket.s3.amazonaws.com/doc.pdf?X-Amz-Algorithm=AWS4-HMAC-SHA256"
			+ "&X-Amz-Credential=AKIA%2F20261026&X-Amz-Signature=deadbeef&X-Amz-Expires=300";

		assertThat(masker.maskText(url)).isEqualTo(
			"https://bucket.s3.amazonaws.com/doc.pdf?X-Amz-Algorithm=AWS4-HMAC-SHA256"
				+ "&X-Amz-Credential=****&X-Amz-Signature=****&X-Amz-Expires=300");
	}

	@Test
	void 응답_본문에_섞인_URL도_가린다() {
		String body = "<errMsg>invalid request: serviceKey=abc123</errMsg>";

		assertThat(masker.maskText(body)).isEqualTo("<errMsg>invalid request: serviceKey=****</errMsg>");
	}

	@Test
	void 이름이_비슷한_다른_파라미터는_가리지_않는다() {
		assertThat(masker.maskText("?myserviceKey=keep&serviceKeyword=keep"))
			.isEqualTo("?myserviceKey=keep&serviceKeyword=keep");
	}

	@Test
	void 인증_헤더와_쿠키를_가린다() {
		assertThat(masker.maskHeader("authorization", "Bearer token")).isEqualTo(SensitiveDataMasker.MASK);
		assertThat(masker.maskHeader("Cookie", "refresh=abc")).isEqualTo(SensitiveDataMasker.MASK);
		assertThat(masker.maskHeader("Set-Cookie", "refresh=abc")).isEqualTo(SensitiveDataMasker.MASK);
		assertThat(masker.maskHeader("Accept", "application/json")).isEqualTo("application/json");
	}

	@Test
	void api_call_기록용_파라미터에서는_인증키를_뺀다() {
		Map<String, Object> params = new LinkedHashMap<>();
		params.put("ServiceKey", "secret");
		params.put("bzno", "1234567890");
		params.put("Authorization", "Bearer x");

		assertThat(masker.withoutSensitiveParams(params)).containsOnlyKeys("bzno");
	}

	@Test
	void 설정으로_추가한_이름도_가린다() {
		SensitiveDataMasker custom = new SensitiveDataMasker(List.of("token"), List.of("X-Internal-Token"));

		assertThat(custom.maskText("?token=abc")).isEqualTo("?token=****");
		assertThat(custom.isSensitiveHeader("x-internal-token")).isTrue();
	}
}
