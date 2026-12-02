package a509.sai42.integration.fsc;

import java.util.Comparator;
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
 * 금융위원회 기업기본정보 기업개황(GetCorpBasicInfoService_V2/getCorpOutline_V2).
 * 문서에는 법인등록번호(crno) 조회만 있지만 사업자번호(bzno)로도 조회된다(2026-10-28 실호출 확인).
 * 같은 기업의 변경 이력이 여러 건 오므로 응답 사업자번호가 같은 것 중 최종 처리일(lastOpegDt)이 가장 늦은 1건을 쓴다.
 * fssCorpUnqNo는 금융감독원 고유번호이며 OpenDART corp_code와 같다(2026-10-30 실호출 3/3 일치).
 */
@Component
public class FscCorpOutlineClient {

	public static final String SOURCE = "FSC";
	public static final String SERVICE = "GetCorpBasicInfoService_V2";
	public static final String OPERATION = "getCorpOutline_V2";
	private static final int ROWS = 100;

	private final RestClient restClient;
	private final RestClient collectionClient;
	private final String serviceKey;
	private final RecordedLookup recordedLookup;

	public FscCorpOutlineClient(LookupRestClientFactory restClients,
		ExternalLookupProperties properties, RecordedLookup recordedLookup) {
		this.restClient = restClients.create(properties.lookup().fscBaseUrl(), properties.lookup().readTimeout());
		this.collectionClient = restClients.create(properties.lookup().fscBaseUrl(),
			properties.lookup().collectionReadTimeout());
		this.serviceKey = properties.openDataPortalServiceKey();
		this.recordedLookup = recordedLookup;
	}

	/**
	 * @return 등록된 기업이 없으면 빈 값
	 */
	public Optional<FscCorpOutline> lookup(String businessRegistrationNo) {
		return recordedLookup.execute(request(businessRegistrationNo, null),
			() -> call(restClient, businessRegistrationNo), body -> parse(body, businessRegistrationNo))
			.map(FscOutlineRecord::outline);
	}

	/**
	 * 수집 작업용 조회. 최신 1행의 상세 값·응답 위치와 api_call ID를 함께 돌려준다. 등록된 기업이 없으면 빈 값(정상 0건).
	 *
	 * @param syncJobId 047 수집 작업 ID(041 api_call에 연결)
	 */
	public Recorded<Optional<FscOutlineRecord>> collect(String businessRegistrationNo, UUID syncJobId) {
		return recordedLookup.executeRecorded(request(businessRegistrationNo, syncJobId),
			() -> call(collectionClient, businessRegistrationNo), body -> parse(body, businessRegistrationNo));
	}

	private ApiCallRequest request(String businessRegistrationNo, UUID syncJobId) {
		return new ApiCallRequest(SOURCE, SERVICE, OPERATION, Versions.INITIAL,
			Map.of("bzno", businessRegistrationNo, "numOfRows", ROWS), Map.of("bizno", businessRegistrationNo),
			syncJobId);
	}

	private JsonNode call(RestClient client, String businessRegistrationNo) {
		return client.get()
			.uri("/getCorpOutline_V2?serviceKey={serviceKey}&pageNo=1&numOfRows={rows}&resultType=json&bzno={bzno}",
				serviceKey, ROWS, businessRegistrationNo)
			.retrieve()
			.body(JsonNode.class);
	}

	private static Parsed<Optional<FscOutlineRecord>> parse(JsonNode body, String businessRegistrationNo) {
		JsonNode response = body.get("response");
		if (response == null) {
			throw PublicDataErrors.toProviderError(body);
		}
		String resultCode = LookupJson.text(response.get("header"), "resultCode");
		if (!"00".equals(resultCode)) {
			throw new ProviderErrorException(resultCode, LookupJson.text(response.get("header"), "resultMsg"));
		}
		List<JsonNode> items = LookupJson.items(response.path("body").path("items").get("item"));
		Optional<FscOutlineRecord> latest = IntStream.range(0, items.size())
			.filter(index -> businessRegistrationNo.equals(LookupJson.text(items.get(index), "bzno")))
			.boxed()
			.max(Comparator.comparing(index -> String.valueOf(LookupJson.text(items.get(index), "lastOpegDt"))))
			.map(index -> FscOutlineRecord.of(index, items.get(index)));
		Long total = response.path("body").path("totalCount").asLong(0);
		return new Parsed<>(latest, resultCode, null, total, latest.isPresent() ? 1 : 0);
	}

	/**
	 * @param fssCorpUnqNo 금융감독원 고유번호(= OpenDART corp_code). 공시 대상이 아니면 null일 수 있다
	 */
	public record FscCorpOutline(String corpName, String homepageUrl, String fssCorpUnqNo) {
	}

	/**
	 * 최신 1행의 수집용 값. 날짜는 원천 형식(yyyyMMdd) 그대로, 빈 값은 null이다.
	 *
	 * @param index           응답 item 배열 위치(원천 위치 기록용)
	 * @param smallMediumFlag 중소기업 여부(smenpYn). 실측상 Y 또는 빈 값만 온다(빈 값은 모름)
	 * @param lastOpegDate    최종 처리일(lastOpegDt). 값의 기준일로 쓴다
	 * @param listingCode     상장 구분(corpRegMrktDcd). 실측상 P(유가증권)·E(기타)·빈 값
	 */
	public record FscOutlineRecord(int index, FscCorpOutline outline, String establishedDate, String smallMediumFlag,
								   String postalCode, String address, String addressDetail, String lastOpegDate,
								   String corporateRegistrationNo, String representativeName, String listingCode,
								   String listingName, String englishName) {

		static FscOutlineRecord of(int index, JsonNode item) {
			return new FscOutlineRecord(index, new FscCorpOutline(LookupJson.text(item, "corpNm"),
				LookupJson.text(item, "enpHmpgUrl"), LookupJson.text(item, "fssCorpUnqNo")),
				LookupJson.text(item, "enpEstbDt"), LookupJson.text(item, "smenpYn"), LookupJson.text(item, "enpOzpno"),
				LookupJson.text(item, "enpBsadr"), LookupJson.text(item, "enpDtadr"),
				LookupJson.text(item, "lastOpegDt"), LookupJson.text(item, "crno"), LookupJson.text(item, "enpRprFnm"),
				LookupJson.text(item, "corpRegMrktDcd"), LookupJson.text(item, "corpRegMrktDcdNm"),
				LookupJson.text(item, "corpEnsnNm"));
		}
	}
}
