package a509.sai42.integration.nps;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;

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
 * 국민연금공단 가입 사업장 조회(NpsBplcInfoInqireServiceV2). 수집 작업 전용이다.
 * <ul>
 *   <li>검색(getBassInfoSearchV2): 사업장명 일부 일치 + 사업자번호 앞 6자리. 응답 사업자번호는 뒷자리가 가려져 온다.
 *       사업장마다 최근 12개월 행이 오고 행마다 seq가 다르다(2026-10-31 실호출)</li>
 *   <li>상세(getDetailInfoSearchV2): seq 1건의 가입자 수(jnngpCnt)·당월 고지 금액·적용일·탈퇴일</li>
 * </ul>
 */
@Component
public class NpsWorkplaceClient {

	public static final String SOURCE = "NPS";
	public static final String SERVICE = "NpsBplcInfoInqireServiceV2";
	public static final String SEARCH = "getBassInfoSearchV2";
	public static final String DETAIL = "getDetailInfoSearchV2";
	public static final int ROWS = 100;

	private final RestClient restClient;
	private final String serviceKey;
	private final RecordedLookup recordedLookup;

	public NpsWorkplaceClient(LookupRestClientFactory restClients, ExternalLookupProperties properties,
		RecordedLookup recordedLookup) {
		this.restClient = restClients.create(properties.lookup().npsBaseUrl(),
			properties.lookup().collectionReadTimeout());
		this.serviceKey = properties.openDataPortalServiceKey();
		this.recordedLookup = recordedLookup;
	}

	/**
	 * 사업장 검색 1쪽.
	 *
	 * @param businessRegistrationNo 기업 사업자번호(요청에는 앞 6자리만 보낸다. 호출 기록 범위에는 전체를 남긴다)
	 * @param syncJobId              047 수집 작업 ID
	 */
	public Recorded<Page> search(String workplaceName, String businessRegistrationNo, int page, UUID syncJobId) {
		String prefix = businessRegistrationNo.substring(0, 6);
		ApiCallRequest request = new ApiCallRequest(SOURCE, SERVICE, SEARCH, Versions.INITIAL,
			Map.of("wkplNm", workplaceName, "bzowrRgstNo", prefix, "pageNo", page, "numOfRows", ROWS),
			Map.of("bizno", businessRegistrationNo), syncJobId);
		return recordedLookup.executeRecorded(request, () -> restClient.get()
			.uri("/" + SEARCH + "?serviceKey={serviceKey}&pageNo={page}&numOfRows={rows}&dataType=JSON"
				+ "&wkplNm={name}&bzowrRgstNo={prefix}", serviceKey, page, ROWS, workplaceName, prefix)
			.retrieve()
			.body(JsonNode.class), NpsWorkplaceClient::parseSearch);
	}

	/**
	 * 사업장 상세. 없으면 빈 값.
	 */
	public Recorded<Optional<WorkplaceDetail>> detail(String seq, String businessRegistrationNo, UUID syncJobId) {
		ApiCallRequest request = new ApiCallRequest(SOURCE, SERVICE, DETAIL, Versions.INITIAL, Map.of("seq", seq),
			Map.of("bizno", businessRegistrationNo), syncJobId);
		return recordedLookup.executeRecorded(request, () -> restClient.get()
			.uri("/" + DETAIL + "?serviceKey={serviceKey}&dataType=JSON&seq={seq}", serviceKey, seq)
			.retrieve()
			.body(JsonNode.class), NpsWorkplaceClient::parseDetail);
	}

	private static Parsed<Page> parseSearch(JsonNode body) {
		JsonNode response = response(body);
		List<JsonNode> items = LookupJson.items(response.path("body").path("items").get("item"));
		List<WorkplaceRow> rows = IntStream.range(0, items.size())
			.mapToObj(index -> WorkplaceRow.of(index, items.get(index))).toList();
		long total = response.path("body").path("totalCount").asLong(0);
		return new Parsed<>(new Page(rows, total), "00", null, total, rows.size());
	}

	private static Parsed<Optional<WorkplaceDetail>> parseDetail(JsonNode body) {
		JsonNode response = response(body);
		List<JsonNode> items = LookupJson.items(response.path("body").path("items").get("item"));
		Optional<WorkplaceDetail> detail = items.stream().findFirst().map(WorkplaceDetail::of);
		return new Parsed<>(detail, "00", null, (long) items.size(), items.size());
	}

	private static JsonNode response(JsonNode body) {
		JsonNode response = body.get("response");
		if (response == null) {
			throw PublicDataErrors.toProviderError(body);
		}
		String resultCode = LookupJson.text(response.get("header"), "resultCode");
		if (!"00".equals(resultCode)) {
			throw new ProviderErrorException(resultCode, LookupJson.text(response.get("header"), "resultMsg"));
		}
		return response;
	}

	/**
	 * @param totalCount 검색 결과 전체 건수(쪽 넘김 판단용)
	 */
	public record Page(List<WorkplaceRow> rows, long totalCount) {
	}

	/**
	 * 검색 결과 1행(사업장의 한 달 치). 값은 원천 문자열 그대로이며 빈 값은 null이다.
	 *
	 * @param index                 응답 item 배열 위치
	 * @param dataMonth             자료 생성 연월(dataCrtYm, yyyyMM)
	 * @param maskedRegistrationNo  사업자번호(bzowrRgstNo, 앞 6자리 + 가림)
	 * @param sidoCode              법정동 시도 코드(ldongAddrMgplDgCd, 2자리)
	 * @param sigunguCode           법정동 시군구 코드(ldongAddrMgplSgguCd, 3자리)
	 * @param eupmyeondongCode      법정동 읍면동 코드(ldongAddrMgplSgguEmdCd)
	 * @param joinStatusCode        가입 상태(wkplJnngStcd). 1 가입, 2 탈퇴
	 * @param styleCode             사업장 형태(wkplStylDvcd). 1 법인, 2 개인
	 */
	public record WorkplaceRow(int index, String seq, String dataMonth, String workplaceName,
							   String maskedRegistrationNo, String roadAddress, String sidoCode, String sigunguCode,
							   String eupmyeondongCode, String joinStatusCode, String styleCode) {

		static WorkplaceRow of(int index, JsonNode item) {
			return new WorkplaceRow(index, LookupJson.text(item, "seq"), LookupJson.text(item, "dataCrtYm"),
				LookupJson.text(item, "wkplNm"), LookupJson.text(item, "bzowrRgstNo"),
				LookupJson.text(item, "wkplRoadNmDtlAddr"), LookupJson.text(item, "ldongAddrMgplDgCd"),
				LookupJson.text(item, "ldongAddrMgplSgguCd"), LookupJson.text(item, "ldongAddrMgplSgguEmdCd"),
				LookupJson.text(item, "wkplJnngStcd"), LookupJson.text(item, "wkplStylDvcd"));
		}

		/**
		 * 시도 + 시군구 5자리(행정 구역 코드 형식). 둘 중 하나라도 없으면 null.
		 */
		public String regionCode() {
			return sidoCode == null || sigunguCode == null ? null : sidoCode + sigunguCode;
		}
	}

	/**
	 * 사업장 상세(첫 item). 날짜는 원천 형식(yyyyMMdd), 탈퇴하지 않았으면 탈퇴일은 00010101로 온다.
	 *
	 * @param subscriberCount  가입자 수(jnngpCnt)
	 * @param monthlyNotice    당월 고지 금액(crrmmNtcAmt)
	 * @param industryName     업종명(vldtVlKrnNm)
	 */
	public record WorkplaceDetail(String subscriberCount, String monthlyNotice, String adoptedDate,
								  String withdrawnDate, String industryName) {

		static WorkplaceDetail of(JsonNode item) {
			return new WorkplaceDetail(LookupJson.text(item, "jnngpCnt"), LookupJson.text(item, "crrmmNtcAmt"),
				LookupJson.text(item, "adptDt"), LookupJson.text(item, "scsnDt"), LookupJson.text(item, "vldtVlKrnNm"));
		}
	}
}
