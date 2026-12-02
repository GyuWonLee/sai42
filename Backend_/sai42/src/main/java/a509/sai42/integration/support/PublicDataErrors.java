package a509.sai42.integration.support;

import a509.sai42.integration.support.RecordedLookup.ProviderErrorException;
import tools.jackson.databind.JsonNode;

/**
 * 공공데이터포털 게이트웨이 오류(인증키 오류·서비스 없음 등)는 정상 응답과 다른 형태(OpenAPI_ServiceResponse)로 온다.
 * 나라장터는 요청값 오류(예: 08 필수값 입력 에러)를 nkoneps.com.response.ResponseError로 돌려준다(2026-10-30 실호출).
 */
public final class PublicDataErrors {

	private PublicDataErrors() {
	}

	public static ProviderErrorException toProviderError(JsonNode body) {
		JsonNode g2bHeader = body.path("nkoneps.com.response.ResponseError").path("header");
		if (!g2bHeader.isMissingNode()) {
			String code = LookupJson.text(g2bHeader, "resultCode");
			return new ProviderErrorException(code == null ? "UNKNOWN_FORMAT" : code,
				LookupJson.text(g2bHeader, "resultMsg"));
		}
		JsonNode header = body.path("OpenAPI_ServiceResponse").path("cmmMsgHeader");
		String code = LookupJson.text(header, "returnReasonCode");
		String message = LookupJson.text(header, "returnAuthMsg");
		return new ProviderErrorException(code == null ? "UNKNOWN_FORMAT" : code,
			message == null ? "알 수 없는 응답 형식" : message);
	}
}
