package a509.sai42.integration.procurement.contract;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
 * 나라장터 계약 정보 용역 계약(CntrctInfoService/getCntrctInfoListServcPPSSrch). 수집 작업 전용이다.
 * <ul>
 *   <li>사업자번호 필터는 동작하지 않아 inqryDiv=4 + 공고번호(ntceNo)로 그 공고의 계약을 조회한다(2026-10-30 실호출)</li>
 *   <li>한 공고에 여러 행이 온다: 확정 계약번호(dcsnCntrctNo)가 빈 행, 같은 계약의 변경 차수(끝 2자리)별 행(2026-11-01 실호출)</li>
 *   <li>업체 목록(corpList)은 {@code [순번^주계약업체/도급업체^단독/공동^업체명^대표^국가^지분율^업체명^^사업자번호]}를 쉼표로 잇는다</li>
 *   <li>공동수급 계약은 총계약금액(totCntrctAmt)이 0이고 금차 금액(thtmCntrctAmt)에 전체 금액이 온다</li>
 * </ul>
 */
@Component
public class G2bContractClient {

	public static final String SOURCE = "G2B";
	public static final String SERVICE = "CntrctInfoService";
	public static final String OPERATION = "getCntrctInfoListServcPPSSrch";
	public static final int ROWS = 100;
	private static final Pattern CORP = Pattern.compile("\\[([^\\]]*)\\]");

	private final RestClient restClient;
	private final String serviceKey;
	private final RecordedLookup recordedLookup;

	public G2bContractClient(LookupRestClientFactory restClients, ExternalLookupProperties properties,
		RecordedLookup recordedLookup) {
		this.restClient = restClients.create(properties.lookup().g2bContractBaseUrl(),
			properties.lookup().collectionReadTimeout());
		this.serviceKey = properties.openDataPortalServiceKey();
		this.recordedLookup = recordedLookup;
	}

	/**
	 * 공고 1건의 계약 1쪽.
	 *
	 * @param businessRegistrationNo 수집 중인 기업(호출 기록 범위용. 요청에는 보내지 않는다)
	 */
	public Recorded<Page> collect(String noticeNo, String businessRegistrationNo, int page, UUID syncJobId) {
		ApiCallRequest request = new ApiCallRequest(SOURCE, SERVICE, OPERATION, Versions.INITIAL,
			Map.of("inqryDiv", 4, "ntceNo", noticeNo, "pageNo", page, "numOfRows", ROWS),
			Map.of("bizno", businessRegistrationNo, "ntceNo", noticeNo), syncJobId);
		return recordedLookup.executeRecorded(request, () -> restClient.get()
			.uri("/" + OPERATION + "?serviceKey={serviceKey}&pageNo={page}&numOfRows={rows}&type=json&inqryDiv=4"
				+ "&ntceNo={ntceNo}", serviceKey, page, ROWS, noticeNo)
			.retrieve()
			.body(JsonNode.class), body -> parse(body, page));
	}

	private static Parsed<Page> parse(JsonNode body, int page) {
		JsonNode response = body.get("response");
		if (response == null) {
			throw PublicDataErrors.toProviderError(body);
		}
		String resultCode = LookupJson.text(response.get("header"), "resultCode");
		if (!"00".equals(resultCode)) {
			throw new ProviderErrorException(resultCode, LookupJson.text(response.get("header"), "resultMsg"));
		}
		List<JsonNode> items = LookupJson.items(response.path("body").get("items"));
		List<ContractRecord> records = IntStream.range(0, items.size())
			.mapToObj(index -> ContractRecord.of(index, items.get(index))).toList();
		long total = response.path("body").path("totalCount").asLong(0);
		return new Parsed<>(new Page(records, page, total), resultCode, null, total, records.size());
	}

	/**
	 * corpList 해석. 형식이 다른 항목은 건너뛴다.
	 */
	static List<Party> parties(String corpList) {
		List<Party> parties = new ArrayList<>();
		if (corpList == null) {
			return parties;
		}
		Matcher matcher = CORP.matcher(corpList);
		while (matcher.find()) {
			String[] fields = matcher.group(1).split("\\^", -1);
			if (fields.length < 10) {
				continue;
			}
			parties.add(new Party(blankToNull(fields[0]), blankToNull(fields[1]), blankToNull(fields[2]),
				blankToNull(fields[3]), blankToNull(fields[6]), blankToNull(fields[9])));
		}
		return parties;
	}

	private static String blankToNull(String value) {
		return value == null || value.isBlank() ? null : value.strip();
	}

	public record Page(List<ContractRecord> items, int pageNo, long totalCount) {

		public boolean hasNext() {
			return (long) pageNo * ROWS < totalCount;
		}
	}

	/**
	 * 계약 1행. 값은 원천 문자열 그대로이며 빈 값은 null이다.
	 *
	 * @param index                응답 items 배열 위치
	 * @param unifiedContractNo    통합 계약번호(untyCntrctNo). 행마다 다르다
	 * @param decisionContractNo   확정 계약번호(dcsnCntrctNo). 끝 2자리가 변경 차수다. 확정 전 행은 null
	 * @param jointContract        공동계약 여부(cmmnCntrctYn) Y/N
	 * @param longTermDivision     장기계속 구분(lngtrmCtnuDivNm). 예: 신규, 장기
	 * @param totalAmount          총계약금액(totCntrctAmt). 공동수급 계약은 0으로 온다
	 * @param thisTermAmount       금차 계약금액(thtmCntrctAmt)
	 * @param startDate            착수일(wbgnDate)
	 * @param thisTermEndDate      금차 준공일(thtmScmpltDate)
	 * @param totalEndDate         총 준공일(ttalScmpltDate)
	 * @param periodRaw            계약 기간 원문(cntrctPrd)
	 */
	public record ContractRecord(int index, String noticeNo, String unifiedContractNo, String decisionContractNo,
								 String contractName, String jointContract, String longTermDivision,
								 String concludedDate, String periodRaw, String totalAmount, String thisTermAmount,
								 String agencyName, String startDate, String thisTermEndDate, String totalEndDate,
								 String changedAt, List<Party> parties) {

		static ContractRecord of(int index, JsonNode item) {
			return new ContractRecord(index, LookupJson.text(item, "ntceNo"), LookupJson.text(item, "untyCntrctNo"),
				LookupJson.text(item, "dcsnCntrctNo"), LookupJson.text(item, "cntrctNm"),
				LookupJson.text(item, "cmmnCntrctYn"), LookupJson.text(item, "lngtrmCtnuDivNm"),
				LookupJson.text(item, "cntrctCnclsDate"), LookupJson.text(item, "cntrctPrd"),
				LookupJson.text(item, "totCntrctAmt"), LookupJson.text(item, "thtmCntrctAmt"),
				LookupJson.text(item, "cntrctInsttNm"), LookupJson.text(item, "wbgnDate"),
				LookupJson.text(item, "thtmScmpltDate"), LookupJson.text(item, "ttalScmpltDate"),
				LookupJson.text(item, "chgDt"), G2bContractClient.parties(LookupJson.text(item, "corpList")));
		}
	}

	/**
	 * 계약 업체 1곳.
	 *
	 * @param sequence    업체 순번
	 * @param role        주계약업체 또는 도급업체(공동수급 구성원)
	 * @param division    단독 또는 공동
	 * @param shareRate   지분율(%) 원문
	 */
	public record Party(String sequence, String role, String division, String name, String shareRate,
						String businessNo) {
	}
}
