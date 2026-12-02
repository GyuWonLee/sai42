package a509.sai42.integration.kipris;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import a509.sai42.integration.support.ApiCallRequest;
import a509.sai42.integration.support.ApiCallRequest.Versions;
import a509.sai42.integration.support.BusinessRegistrationNumbers;
import a509.sai42.integration.support.ExternalLookupConfig.ExternalLookupProperties;
import a509.sai42.integration.support.ExternalLookupConfig.LookupRestClientFactory;
import a509.sai42.integration.support.RecordedLookup;
import a509.sai42.integration.support.RecordedLookup.Parsed;
import a509.sai42.integration.support.RecordedLookup.ProviderErrorException;
import a509.sai42.integration.support.RecordedLookup.Recorded;
import a509.sai42.integration.support.SafeXml;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * KIPRIS Plus 특허 조회(수집 작업 전용). 같은 키로 두 오퍼레이션을 쓰지만 경로와 키 파라미터 이름이 다르다(2026-11-04 실호출).
 * <ul>
 *   <li>법인 출원인 {@value #APPLICANT_SERVICE}/{@value #APPLICANT_OPERATION}: 사업자번호(하이픈 포함 xxx-xx-xxxxx, 하이픈이 없으면
 *       오류 없이 빈 결과)로 특허고객번호(ApplicantNumber)를 준다. 경로 /openapi/rest, 키 accessKey. 정상이면 resultCode가 빈 값이다</li>
 *   <li>등록 특허 {@value #PATENT_SERVICE}/{@value #PATENT_OPERATION}: 특허고객번호로 등록(lastvalue=R) 특허만 준다(실용신안 제외).
 *       경로 /kipo-api/kipi, 키 ServiceKey. 정상이면 successYN Y·resultCode 00, 전체 건수는 count/totalCount</li>
 *   <li>공동 출원인은 applicantName에 {@code |}로 이어서 온다. 날짜는 yyyyMMdd. 도면 링크는 쓰지 않는다</li>
 * </ul>
 */
@Component
public class KiprisPatentClient {

	public static final String SOURCE = "KIPRIS";
	public static final String APPLICANT_SERVICE = "CorpBsApplicantService";
	public static final String APPLICANT_OPERATION = "corpBsApplicantInfoV3";
	public static final String PATENT_SERVICE = "patUtiModInfoSearchSevice";
	public static final String PATENT_OPERATION = "getAdvancedSearch";
	public static final int ROWS = 500;

	private final RestClient restClient;
	private final String apiKey;
	private final RecordedLookup recordedLookup;

	public KiprisPatentClient(LookupRestClientFactory restClients, ExternalLookupProperties properties,
		RecordedLookup recordedLookup) {
		this.restClient = restClients.create(properties.lookup().kiprisBaseUrl(),
			properties.lookup().collectionReadTimeout());
		this.apiKey = properties.kiprisApiKey();
		this.recordedLookup = recordedLookup;
	}

	/**
	 * 사업자번호(숫자 10자리)로 법인 출원인. 결과가 없으면 빈 목록이다.
	 */
	public Recorded<List<Applicant>> findApplicants(String businessRegistrationNo, UUID syncJobId) {
		String hyphenated = BusinessRegistrationNumbers.hyphenated(businessRegistrationNo);
		ApiCallRequest request = new ApiCallRequest(SOURCE, APPLICANT_SERVICE, APPLICANT_OPERATION, Versions.INITIAL,
			Map.of("BusinessRegistrationNumber", hyphenated), Map.of("bizno", businessRegistrationNo), syncJobId);
		return recordedLookup.executeRecorded(request, () -> JsonNodeFactory.instance.binaryNode(restClient.get()
			.uri("/openapi/rest/" + APPLICANT_SERVICE + "/" + APPLICANT_OPERATION
				+ "?BusinessRegistrationNumber={brn}&accessKey={key}", hyphenated, apiKey)
			.retrieve()
			.body(byte[].class)), KiprisPatentClient::parseApplicants);
	}

	/**
	 * 특허고객번호의 등록 특허 1쪽.
	 *
	 * @param pageNo 쪽 번호(1부터)
	 */
	public Recorded<Page> registeredPatents(String applicantNumber, String businessRegistrationNo, int pageNo,
		UUID syncJobId) {
		ApiCallRequest request = new ApiCallRequest(SOURCE, PATENT_SERVICE, PATENT_OPERATION, Versions.INITIAL,
			Map.of("applicant", applicantNumber, "lastvalue", "R", "patent", true, "utility", false,
				"pageNo", pageNo, "numOfRows", ROWS),
			Map.of("bizno", businessRegistrationNo), syncJobId);
		return recordedLookup.executeRecorded(request, () -> JsonNodeFactory.instance.binaryNode(restClient.get()
			.uri("/kipo-api/kipi/" + PATENT_SERVICE + "/" + PATENT_OPERATION + "?applicant={applicant}&lastvalue=R"
				+ "&patent=true&utility=false&pageNo={page}&numOfRows={rows}&ServiceKey={key}",
				applicantNumber, pageNo, ROWS, apiKey)
			.retrieve()
			.body(byte[].class)), body -> parsePatents(body, pageNo));
	}

	static Parsed<List<Applicant>> parseApplicants(JsonNode body) {
		Element root = SafeXml.parse(body.binaryValue()).getDocumentElement();
		Element header = SafeXml.first(root, "header");
		String resultCode = text(header, "resultCode");
		if (resultCode != null && !"00".equals(resultCode)) {
			throw new ProviderErrorException(resultCode, text(header, "resultMsg"));
		}
		NodeList items = root.getElementsByTagName("corpBsApplicantInfo");
		List<Applicant> applicants = new ArrayList<>();
		for (int index = 0; index < items.getLength(); index++) {
			Element item = (Element) items.item(index);
			applicants.add(new Applicant(index, SafeXml.text(item, "ApplicantNumber"),
				SafeXml.text(item, "ApplicantName"), SafeXml.text(item, "BusinessRegistrationNumber")));
		}
		return new Parsed<>(List.copyOf(applicants), resultCode, null, (long) applicants.size(), applicants.size());
	}

	static Parsed<Page> parsePatents(JsonNode body, int pageNo) {
		Element root = SafeXml.parse(body.binaryValue()).getDocumentElement();
		Element header = SafeXml.first(root, "header");
		String resultCode = text(header, "resultCode");
		if (!"Y".equals(text(header, "successYN")) || !"00".equals(resultCode)) {
			throw new ProviderErrorException(resultCode, text(header, "resultMsg"));
		}
		long total = number(SafeXml.text(root, "totalCount"));
		Element itemsElement = SafeXml.first(root, "items");
		NodeList items = itemsElement == null ? null : itemsElement.getElementsByTagName("item");
		List<PatentRecord> records = new ArrayList<>();
		for (int index = 0; items != null && index < items.getLength(); index++) {
			records.add(PatentRecord.of(index, (Element) items.item(index)));
		}
		return new Parsed<>(new Page(records, pageNo, total), resultCode, null, total, records.size());
	}

	// 헤더가 없으면 null
	private static String text(Element header, String name) {
		return header == null ? null : SafeXml.text(header, name);
	}

	private static long number(String raw) {
		try {
			return raw == null ? 0 : Long.parseLong(raw);
		} catch (NumberFormatException e) {
			return 0;
		}
	}

	/**
	 * @param index                  응답 corpBsApplicantInfo 위치
	 * @param applicantNumber        특허고객번호
	 * @param businessRegistrationNo 응답의 사업자번호(하이픈 포함 원문)
	 */
	public record Applicant(int index, String applicantNumber, String name, String businessRegistrationNo) {
	}

	/**
	 * @param pageNo     이 쪽 번호
	 * @param totalCount 전체 건수(count/totalCount)
	 */
	public record Page(List<PatentRecord> items, int pageNo, long totalCount) {

		public boolean hasNext() {
			return (long) pageNo * ROWS < totalCount;
		}
	}

	/**
	 * 등록 특허 1건. 값은 원천 문자열 그대로이며 빈 값은 null이다.
	 *
	 * @param index      응답 item 위치
	 * @param applicants 출원인(원천 {@code |} 구분을 나눈 목록)
	 * @param status     등록 상태(registerStatus). 이 조회는 등록만 준다
	 */
	public record PatentRecord(int index, List<String> applicants, String applicationNumber, String applicationDate,
							   String inventionName, String abstractText, String openingNumber, String openingDate,
							   String registrationNumber, String registrationDate, String status) {

		static PatentRecord of(int index, Element item) {
			String applicant = SafeXml.text(item, "applicantName");
			List<String> applicants = applicant == null ? List.of()
				: List.of(applicant.split("\\|")).stream().map(String::strip).filter(name -> !name.isEmpty()).toList();
			return new PatentRecord(index, applicants, SafeXml.text(item, "applicationNumber"),
				SafeXml.text(item, "applicationDate"), SafeXml.text(item, "inventionTitle"),
				SafeXml.text(item, "astrtCont"), SafeXml.text(item, "openNumber"), SafeXml.text(item, "openDate"),
				SafeXml.text(item, "registerNumber"), SafeXml.text(item, "registerDate"),
				SafeXml.text(item, "registerStatus"));
		}
	}
}
