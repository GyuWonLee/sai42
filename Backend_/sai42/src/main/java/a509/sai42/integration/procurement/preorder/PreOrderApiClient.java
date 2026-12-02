package a509.sai42.integration.procurement.preorder;

import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;


import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import a509.sai42.integration.support.ApiCallRequest;
import a509.sai42.integration.support.ApiCallRequest.Versions;
import a509.sai42.integration.support.ExternalLookupConfig.ExternalLookupProperties;
import a509.sai42.integration.support.ExternalLookupConfig.LookupRestClientFactory;
import a509.sai42.integration.support.LookupJson;
import a509.sai42.integration.support.PublicDataErrors;
import a509.sai42.integration.support.RecordedLookup;
import a509.sai42.integration.support.RecordedLookup.Parsed;
import a509.sai42.integration.support.RecordedLookup.ProviderErrorException;
import a509.sai42.integration.support.RecordedLookup.Recorded;
import tools.jackson.databind.JsonNode;

/**
 * 나라장터 사전규격·발주계획 용역 목록(NTC-009). 수집 작업 전용이며 호출마다 041 api_call에 남는다.
 *
 * <ul>
 *   <li>사전규격: {@code HrcspSsstndrdInfoService/getPublicPrcureThngInfoServc}, {@code inqryDiv=1} + 등록일시
 *       {@code inqryBgnDt}·{@code inqryEndDt}(yyyyMMddHHmm). 2026-11-06 실호출 200 확인</li>
 *   <li>발주계획: {@code OrderPlanSttusService/getOrderPlanSttusListServc}, {@code inqryDiv=1} + 발주년월
 *       {@code orderBgnYm}·{@code orderEndYm}(yyyyMM). 조회일시만 주면 {@code 08 필수값 입력 에러}(2026-11-06 실호출)</li>
 *   <li>0건이면 items가 빈 문자열이거나 없다. 1건이면 객체로 올 수 있다({@link LookupJson#items})</li>
 * </ul>
 *
 * <p>항목은 원천 JSON 그대로 돌려준다. 필드 해석·저장은 수집 서비스가 한다.</p>
 */
@Component
public class PreOrderApiClient {

	public static final String SOURCE = "G2B";
	public static final String PRE_SPEC_SERVICE = "HrcspSsstndrdInfoService";
	public static final String PRE_SPEC_OPERATION = "getPublicPrcureThngInfoServc";
	public static final String ORDER_PLAN_SERVICE = "OrderPlanSttusService";
	public static final String ORDER_PLAN_OPERATION = "getOrderPlanSttusListServc";
	public static final Versions VERSIONS = new Versions("v1", "v1", "v1", "pre-order-v1");

	private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("yyyyMMddHHmm");
	private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("yyyyMM");

	private final RestClient restClient;
	private final String serviceKey;
	private final RecordedLookup recordedLookup;

	public PreOrderApiClient(LookupRestClientFactory restClients, ExternalLookupProperties properties,
		RecordedLookup recordedLookup,
		@Value("${integration.procurement.pre-order.base-url:https://apis.data.go.kr/1230000/ao}") String baseUrl) {
		this.restClient = restClients.create(baseUrl, properties.lookup().collectionReadTimeout());
		this.serviceKey = properties.openDataPortalServiceKey();
		this.recordedLookup = recordedLookup;
	}

	public boolean configured() {
		return serviceKey != null && !serviceKey.isBlank();
	}

	/** 등록일시 기간(양 끝 포함)의 사전규격 한 쪽. */
	public Recorded<Page> preSpecs(LocalDateTime from, LocalDateTime to, int pageNo, int rows) {
		String begin = from.format(MINUTE);
		String end = to.format(MINUTE);
		Map<String, Object> params = new LinkedHashMap<>();
		params.put("inqryDiv", 1);
		params.put("inqryBgnDt", begin);
		params.put("inqryEndDt", end);
		params.put("pageNo", pageNo);
		params.put("numOfRows", rows);
		ApiCallRequest request = new ApiCallRequest(SOURCE, PRE_SPEC_SERVICE, PRE_SPEC_OPERATION, VERSIONS, params,
			Map.of("from", begin, "to", end, "page_no", pageNo), null);
		return recordedLookup.executeRecorded(request, () -> restClient.get()
			.uri("/" + PRE_SPEC_SERVICE + "/" + PRE_SPEC_OPERATION
				+ "?serviceKey={key}&pageNo={page}&numOfRows={rows}&type=json&inqryDiv=1"
				+ "&inqryBgnDt={begin}&inqryEndDt={end}", serviceKey, pageNo, rows, begin, end)
			.retrieve()
			.body(JsonNode.class), body -> parse(body, pageNo, rows));
	}

	/** 발주년월 기간(양 끝 포함)의 발주계획 한 쪽. */
	public Recorded<Page> orderPlans(YearMonth from, YearMonth to, int pageNo, int rows) {
		String begin = from.format(MONTH);
		String end = to.format(MONTH);
		Map<String, Object> params = new LinkedHashMap<>();
		params.put("inqryDiv", 1);
		params.put("orderBgnYm", begin);
		params.put("orderEndYm", end);
		params.put("pageNo", pageNo);
		params.put("numOfRows", rows);
		ApiCallRequest request = new ApiCallRequest(SOURCE, ORDER_PLAN_SERVICE, ORDER_PLAN_OPERATION, VERSIONS,
			params, Map.of("from", begin, "to", end, "page_no", pageNo), null);
		return recordedLookup.executeRecorded(request, () -> restClient.get()
			.uri("/" + ORDER_PLAN_SERVICE + "/" + ORDER_PLAN_OPERATION
				+ "?serviceKey={key}&pageNo={page}&numOfRows={rows}&type=json&inqryDiv=1"
				+ "&orderBgnYm={begin}&orderEndYm={end}", serviceKey, pageNo, rows, begin, end)
			.retrieve()
			.body(JsonNode.class), body -> parse(body, pageNo, rows));
	}

	private static Parsed<Page> parse(JsonNode body, int pageNo, int rows) {
		JsonNode response = body == null ? null : body.get("response");
		if (response == null) {
			throw PublicDataErrors.toProviderError(body);
		}
		String resultCode = LookupJson.text(response.get("header"), "resultCode");
		if (!"00".equals(resultCode)) {
			throw new ProviderErrorException(resultCode, LookupJson.text(response.get("header"), "resultMsg"));
		}
		List<JsonNode> items = LookupJson.items(response.path("body").get("items"));
		long total = response.path("body").path("totalCount").asLong(0);
		return new Parsed<>(new Page(List.copyOf(items), pageNo, rows, total), resultCode, null, total, items.size());
	}

	/**
	 * @param items      원천 항목(응답 items 배열 순서). 저장 때 위치는 {@code /response/body/items/{index}}
	 * @param totalCount 기간 전체 건수
	 */
	public record Page(List<JsonNode> items, int pageNo, int rows, long totalCount) {

		public boolean hasNext() {
			return !items.isEmpty() && (long) pageNo * rows < totalCount;
		}
	}
}
