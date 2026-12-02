package a509.sai42.integration.procurement.vendor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;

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
 * 나라장터 사용자정보서비스(UsrInfoService02). 가입 자동 소속 확인은 조달업체 기본정보만, 기업 프로필 수집(72)은
 * 기본정보·업종·공급물품·부정당 제재를 부른다(2026-10-30 실호출 확인).
 * <ul>
 *   <li>기본정보 getPrcrmntCorpBasicInfo02: inqryDiv=3 + bizno</li>
 *   <li>업종 getPrcrmntCorpIndstrytyInfo02·공급물품 getPrcrmntCorpSplyPrdctInfo02·부정당 제재 getUnptRsttCorpInfo02:
 *       inqryDiv=1 + bizno(다른 구분값이면 08 필수값 입력 에러, 하이픈 넣은 번호는 0건)</li>
 *   <li>부정당 제재는 현재 유효한 제재만 준다(만료 이력 없음)</li>
 * </ul>
 * 홈페이지(hmpgAdrs)는 조달업체가 직접 등록한 값이라 쇼핑몰·홈페이지 빌더 주소가 섞여 있다(플랫폼 도메인은 DomainMatcher가 제외).
 */
@Component
public class G2bVendorClient {

	public static final String SOURCE = "G2B";
	public static final String SERVICE = "UsrInfoService02";
	public static final String BASIC = "getPrcrmntCorpBasicInfo02";
	public static final String INDUSTRY = "getPrcrmntCorpIndstrytyInfo02";
	public static final String PRODUCT = "getPrcrmntCorpSplyPrdctInfo02";
	public static final String SANCTION = "getUnptRsttCorpInfo02";
	public static final int PAGE_ROWS = 100;

	private final RestClient restClient;
	private final RestClient collectionClient;
	private final String serviceKey;
	private final RecordedLookup recordedLookup;

	public G2bVendorClient(LookupRestClientFactory restClients,
		ExternalLookupProperties properties, RecordedLookup recordedLookup) {
		this.restClient = restClients.create(properties.lookup().g2bVendorBaseUrl(), properties.lookup().g2bReadTimeout());
		this.collectionClient = restClients.create(properties.lookup().g2bVendorBaseUrl(),
			properties.lookup().collectionReadTimeout());
		this.serviceKey = properties.openDataPortalServiceKey();
		this.recordedLookup = recordedLookup;
	}

	/**
	 * @return 조달업체로 등록되지 않았으면 빈 값
	 */
	public Optional<G2bVendor> lookup(String businessRegistrationNo) {
		ApiCallRequest request = ApiCallRequest.of(SOURCE, SERVICE, BASIC,
			Map.of("inqryDiv", "3", "bizno", businessRegistrationNo), Map.of("bizno", businessRegistrationNo));
		Page<VendorRecord> page = recordedLookup.execute(request,
			() -> restClient.get()
				.uri("/" + BASIC + "?serviceKey={serviceKey}&pageNo=1&numOfRows=10&inqryDiv=3&bizno={bizno}&type=json",
					serviceKey, businessRegistrationNo)
				.retrieve()
				.body(JsonNode.class),
			body -> parsePage(body, businessRegistrationNo, 1, VendorRecord::of));
		return page.items().stream().findFirst().map(VendorRecord::vendor);
	}

	/**
	 * 수집용 조달업체 기본정보. 등록되지 않았으면 빈 쪽(정상 0건).
	 */
	public Recorded<Page<VendorRecord>> collectBasic(String businessRegistrationNo, UUID syncJobId) {
		return collect(BASIC, "3", businessRegistrationNo, 1, syncJobId, VendorRecord::of);
	}

	public Recorded<Page<IndustryRecord>> collectIndustries(String businessRegistrationNo, int pageNo,
		UUID syncJobId) {
		return collect(INDUSTRY, "1", businessRegistrationNo, pageNo, syncJobId, IndustryRecord::of);
	}

	public Recorded<Page<ProductRecord>> collectProducts(String businessRegistrationNo, int pageNo, UUID syncJobId) {
		return collect(PRODUCT, "1", businessRegistrationNo, pageNo, syncJobId, ProductRecord::of);
	}

	public Recorded<Page<SanctionRecord>> collectSanctions(String businessRegistrationNo, int pageNo,
		UUID syncJobId) {
		return collect(SANCTION, "1", businessRegistrationNo, pageNo, syncJobId, SanctionRecord::of);
	}

	private <T> Recorded<Page<T>> collect(String operation, String inquiryDivision, String businessRegistrationNo,
		int pageNo, UUID syncJobId, BiFunction<Integer, JsonNode, T> mapper) {
		ApiCallRequest request = new ApiCallRequest(SOURCE, SERVICE, operation, Versions.INITIAL,
			Map.of("inqryDiv", inquiryDivision, "bizno", businessRegistrationNo, "pageNo", pageNo,
				"numOfRows", PAGE_ROWS), Map.of("bizno", businessRegistrationNo), syncJobId);
		return recordedLookup.executeRecorded(request,
			() -> collectionClient.get()
				.uri("/" + operation + "?serviceKey={serviceKey}&pageNo={pageNo}&numOfRows={rows}&inqryDiv={div}"
						+ "&bizno={bizno}&type=json", serviceKey, pageNo, PAGE_ROWS, inquiryDivision,
					businessRegistrationNo)
				.retrieve()
				.body(JsonNode.class),
			body -> parsePage(body, businessRegistrationNo, pageNo, mapper));
	}

	// 다른 사업자번호 행은 버린다(필터가 무시되는 경우 방어). index는 응답 items 배열 위치
	private static <T> Parsed<Page<T>> parsePage(JsonNode body, String businessRegistrationNo, int pageNo,
		BiFunction<Integer, JsonNode, T> mapper) {
		JsonNode response = body.get("response");
		if (response == null) {
			throw PublicDataErrors.toProviderError(body);
		}
		String resultCode = LookupJson.text(response.get("header"), "resultCode");
		if (!"00".equals(resultCode)) {
			throw new ProviderErrorException(resultCode, LookupJson.text(response.get("header"), "resultMsg"));
		}
		List<JsonNode> items = LookupJson.items(response.path("body").get("items"));
		List<T> mine = new ArrayList<>();
		for (int index = 0; index < items.size(); index++) {
			String bizno = LookupJson.text(items.get(index), "bizno");
			if (bizno != null && businessRegistrationNo.equals(bizno.replace("-", ""))) {
				mine.add(mapper.apply(index, items.get(index)));
			}
		}
		long total = response.path("body").path("totalCount").asLong(0);
		return new Parsed<>(new Page<>(pageNo, total, items.size(), mine), resultCode, null, total, mine.size());
	}

	public record G2bVendor(String corpName, String homepageUrl) {
	}

	/**
	 * 한 쪽 결과.
	 *
	 * @param totalCount 전체 건수(totalCount)
	 * @param received   이 쪽에서 받은 행 수(다른 사업자번호 행 포함). 다음 쪽 판단에 쓴다
	 * @param items      요청한 사업자번호의 행
	 */
	public record Page<T>(int pageNo, long totalCount, int received, List<T> items) {

		public Page {
			items = List.copyOf(items);
		}

		public boolean hasNext() {
			return received > 0 && (long)pageNo * PAGE_ROWS < totalCount;
		}
	}

	/**
	 * 조달업체 기본정보. 날짜는 원천 문자열(yyyy-MM-dd HH:mm:ss) 그대로다.
	 *
	 * @param regionCode    rgnCd(시군구 5자리 행정구역 코드)
	 * @param employeeCount emplyeNum(조달업체가 등록한 종업원 수)
	 */
	public record VendorRecord(int index, G2bVendor vendor, String englishName, String ceoName, String openingDate,
							   String regionCode, String regionName, String postalCode, String address,
							   String addressDetail, String faxNo, String headOfficeDivision, String countryName,
							   String businessDivisionCode, String businessDivisionName, String manufacturingDivisionCode,
							   String manufacturingDivisionName, String employeeCount, String registeredAt,
							   String changedAt) {

		static VendorRecord of(int index, JsonNode item) {
			return new VendorRecord(index, new G2bVendor(LookupJson.text(item, "corpNm"),
				LookupJson.text(item, "hmpgAdrs")), LookupJson.text(item, "engCorpNm"), LookupJson.text(item, "ceoNm"),
				LookupJson.text(item, "opbizDt"), LookupJson.text(item, "rgnCd"), LookupJson.text(item, "rgnNm"),
				LookupJson.text(item, "zip"), LookupJson.text(item, "adrs"), LookupJson.text(item, "dtlAdrs"),
				LookupJson.text(item, "faxNo"), LookupJson.text(item, "hdoffceDivNm"), LookupJson.text(item, "cntryNm"),
				LookupJson.text(item, "corpBsnsDivCd"), LookupJson.text(item, "corpBsnsDivNm"),
				LookupJson.text(item, "mnfctDivCd"), LookupJson.text(item, "mnfctDivNm"),
				LookupJson.text(item, "emplyeNum"), LookupJson.text(item, "rgstDt"), LookupJson.text(item, "chgDt"));
		}
	}

	/**
	 * 등록 업종.
	 *
	 * @param validUntil     vldPrdExprtDt(유효기간 만료일). 비면 null
	 * @param representative rprsntIndstrytyYn
	 * @param statusName     indstrytyStatsNm. 실측상 대부분 빈 값
	 */
	public record IndustryRecord(int index, String code, String name, String validUntil, String representative,
								 String statusName) {

		static IndustryRecord of(int index, JsonNode item) {
			return new IndustryRecord(index, LookupJson.text(item, "indstrytyCd"), LookupJson.text(item, "indstrytyNm"),
				LookupJson.text(item, "vldPrdExprtDt"), LookupJson.text(item, "rprsntIndstrytyYn"),
				LookupJson.text(item, "indstrytyStatsNm"));
		}
	}

	/**
	 * 공급 물품(세부 품명).
	 *
	 * @param manufacturer   mnfctYn(제조 여부)
	 * @param representative rprsntPrdctClsfcNoNmYn
	 */
	public record ProductRecord(int index, String productNo, String productName, String manufacturer,
								String representative) {

		static ProductRecord of(int index, JsonNode item) {
			return new ProductRecord(index, LookupJson.text(item, "dtilPrdctClsfcNo"),
				LookupJson.text(item, "dtilPrdctClsfcNoNm"), LookupJson.text(item, "mnfctYn"),
				LookupJson.text(item, "rprsntPrdctClsfcNoNmYn"));
		}
	}

	/**
	 * 부정당 제재 1건(현재 유효한 제재만 온다).
	 *
	 * @param progress  rsttProgrsNm: 제재·제재정지·제재정정·재개. 제재정지는 효력이 없다
	 * @param startDate rsttBgnDate(yyyy-MM-dd)
	 * @param endDate   rsttEndDate(yyyy-MM-dd)
	 */
	public record SanctionRecord(int index, String corpName, String startDate, String endDate, String progress,
								 String agencyCode, String agencyName, String lawName, String lawClause,
								 String reason, String documentName, String notifiedAt) {

		static SanctionRecord of(int index, JsonNode item) {
			return new SanctionRecord(index, LookupJson.text(item, "corpNm"), LookupJson.text(item, "rsttBgnDate"),
				LookupJson.text(item, "rsttEndDate"), LookupJson.text(item, "rsttProgrsNm"),
				LookupJson.text(item, "insttCd"), LookupJson.text(item, "insttNm"), LookupJson.text(item, "lawordNm"),
				LookupJson.text(item, "lawordArtclClause"), LookupJson.text(item, "lawordArtclClauseCdNm"),
				LookupJson.text(item, "unptRsttDocNm"), LookupJson.text(item, "ntfcnDt"));
		}
	}
}
