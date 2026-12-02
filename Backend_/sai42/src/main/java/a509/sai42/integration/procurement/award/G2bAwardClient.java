package a509.sai42.integration.procurement.award;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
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
 * 나라장터 낙찰 정보 용역 낙찰자 목록(ScsbidInfoService/getScsbidListSttusServcPPSSrch). 수집 작업 전용이다.
 * <ul>
 *   <li>inqryDiv=1(공고게시일시 기간) + bizno로 그 사업자가 낙찰자인 건만 온다. 기간은 응답에 없는 입찰공고 게시일 기준이다
 *       (2026-11-13 실호출: 조회한 날 낙찰의 공고를 입찰공고 API로 보면 bidNtceDt가 그날). inqryDiv=2는 기간 기준 날짜가
 *       응답 칸(개찰·낙찰·등록)과 맞지 않아 쓰지 않는다</li>
 *   <li>조회 기간은 7일 미만이다(2026-11-10 나라장터 개정, 전에는 31일). 시작일 00:00 ~ 6일 뒤 23:59는 정상이고 7일째 00:00부터
 *       resultCode 07(입력범위값 초과)이다. 기간 없이 bizno만 넣으면 08(필수값), 공고번호 조회(inqryDiv=4)는 07이다</li>
 *   <li>0건이면 body에 items가 없다. 응답 시간 편차가 크다(실측 1~7초)</li>
 *   <li>낙찰자는 대표사만 온다. 공동수급 구성원으로만 참여한 건은 이 조회로 찾지 못한다</li>
 * </ul>
 */
@Component
public class G2bAwardClient {

	public static final String SOURCE = "G2B";
	public static final String SERVICE = "ScsbidInfoService";
	public static final String OPERATION = "getScsbidListSttusServcPPSSrch";
	public static final int ROWS = 100;
	/** 한 번에 조회할 수 있는 날 수(양 끝 포함). 시작일부터 6일 뒤까지 */
	public static final int MAX_PERIOD_DAYS = 7;
	private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");

	private final RestClient restClient;
	private final String serviceKey;
	private final RecordedLookup recordedLookup;

	public G2bAwardClient(LookupRestClientFactory restClients, ExternalLookupProperties properties,
		RecordedLookup recordedLookup) {
		this.restClient = restClients.create(properties.lookup().g2bAwardBaseUrl(),
			properties.lookup().collectionReadTimeout());
		this.serviceKey = properties.openDataPortalServiceKey();
		this.recordedLookup = recordedLookup;
	}

	/**
	 * 공고게시일 기간(양 끝 날짜 포함, {@link #MAX_PERIOD_DAYS}일 이내)의 용역 낙찰 1쪽.
	 */
	public Recorded<Page> collect(String businessRegistrationNo, LocalDate from, LocalDate to, int page,
		UUID syncJobId) {
		if (to.isBefore(from) || to.isAfter(from.plusDays(MAX_PERIOD_DAYS - 1))) {
			throw new IllegalArgumentException("낙찰 조회 기간은 " + MAX_PERIOD_DAYS + "일 이내여야 합니다: " + from + "~" + to);
		}
		String begin = from.format(DAY) + "0000";
		String end = to.format(DAY) + "2359";
		ApiCallRequest request = new ApiCallRequest(SOURCE, SERVICE, OPERATION, Versions.INITIAL,
			Map.of("inqryDiv", 1, "inqryBgnDt", begin, "inqryEndDt", end, "bizno", businessRegistrationNo,
				"pageNo", page, "numOfRows", ROWS),
			Map.of("bizno", businessRegistrationNo, "from", from.toString(), "to", to.toString()), syncJobId);
		return recordedLookup.executeRecorded(request, () -> restClient.get()
			.uri("/" + OPERATION + "?serviceKey={serviceKey}&pageNo={page}&numOfRows={rows}&type=json&inqryDiv=1"
				+ "&inqryBgnDt={begin}&inqryEndDt={end}&bizno={bizno}", serviceKey, page, ROWS, begin, end,
				businessRegistrationNo)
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
		List<AwardRecord> records = IntStream.range(0, items.size())
			.mapToObj(index -> AwardRecord.of(index, items.get(index))).toList();
		long total = response.path("body").path("totalCount").asLong(0);
		return new Parsed<>(new Page(records, page, total), resultCode, null, total, records.size());
	}

	/**
	 * @param pageNo     이 쪽 번호(1부터)
	 * @param totalCount 기간 전체 건수
	 */
	public record Page(List<AwardRecord> items, int pageNo, long totalCount) {

		public boolean hasNext() {
			return (long) pageNo * ROWS < totalCount;
		}
	}

	/**
	 * 낙찰 1건. 값은 원천 문자열 그대로이며 빈 값은 null이다.
	 *
	 * @param index            응답 items 배열 위치
	 * @param classificationNo 입찰 분류 번호(bidClsfcNo)
	 * @param awardDate        최종 낙찰일(fnlSucsfDate, yyyy-MM-dd)
	 * @param openedAt         실제 개찰 일시(rlOpengDt, yyyy-MM-dd HH:mm:ss)
	 */
	public record AwardRecord(int index, String noticeNo, String noticeOrder, String classificationNo,
							  String rebidNo, String noticeTitle, String winnerName, String winnerBusinessNo,
							  String awardAmount, String awardRate, String openedAt, String awardDate,
							  String demandOrganizationName) {

		static AwardRecord of(int index, JsonNode item) {
			return new AwardRecord(index, LookupJson.text(item, "bidNtceNo"), LookupJson.text(item, "bidNtceOrd"),
				LookupJson.text(item, "bidClsfcNo"), LookupJson.text(item, "rbidNo"), LookupJson.text(item, "bidNtceNm"),
				LookupJson.text(item, "bidwinnrNm"), LookupJson.text(item, "bidwinnrBizno"),
				LookupJson.text(item, "sucsfbidAmt"), LookupJson.text(item, "sucsfbidRate"),
				LookupJson.text(item, "rlOpengDt"), LookupJson.text(item, "fnlSucsfDate"),
				LookupJson.text(item, "dminsttNm"));
		}
	}
}
