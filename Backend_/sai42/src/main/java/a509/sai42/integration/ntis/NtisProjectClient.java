package a509.sai42.integration.ntis;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;


import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.w3c.dom.Document;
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
 * NTIS 국가R&amp;D 과제 검색(rndopen/openApi/public_project, collection=project). 수집 작업 전용이다.
 * <ul>
 *   <li>SRWR=하이픈 사업자번호로 검색하면 과제의 CorporateRegistrationNumber가 그 번호와 같은 과제가 온다(2026-10-30 실호출)</li>
 *   <li>응답은 XML이다. 결과는 RESULTSET/HIT, 전체 건수는 TOTALHITS. displayCnt 최대 100, startPosition으로 쪽을 넘긴다</li>
 *   <li>호출 서버 IP가 등록되지 않았으면 HTTP 200에 {@code <error>접근 허용 IP가 아닙니다.</error>}가 온다(2026-11-01).
 *       0건으로 보지 않고 원천 오류로 처리한다</li>
 *   <li>참여 역할 필드가 없다. 연차 기간(Start·End)은 yyyyMMdd, 총 연구기간(TotalStart·TotalEnd)은
 *       "yyyy-MM-dd HH:mm:ss.S"로 온다. 비밀 과제는 사업자번호 칸이 SECRET으로 와서 번호 대조에서 빠진다(2026-11-02 실호출)</li>
 *   <li>연속 과제는 기준년도마다 다른 과제번호의 행으로 온다. PrePjtId는 바로 앞 연도 과제번호, SeriesProject는 같은 연속 과제의
 *       앞뒤 과제번호를 {@code before=a,b}·{@code after=c}로 주고 둘 다 있으면 {@code before=...after=...}처럼 붙어 온다.
 *       TotalFunds는 그 기준년도 금액이다(원 단위, 2026-11-04 실호출·NTIS 과제 상세 화면 대조)</li>
 * </ul>
 * XML은 {@link SafeXml}로 읽는다(외부 엔티티 차단, XML 선언 인코딩).
 * 응답 원문은 호출 기록(041)에 남기지 않으므로 바이트를 이진 노드로 넘긴다.
 */
@Component
public class NtisProjectClient {

	public static final String SOURCE = "NTIS";
	public static final String SERVICE = "rndopen";
	public static final String OPERATION = "public_project";
	public static final int ROWS = 100;

	private final RestClient restClient;
	private final String apiKey;
	private final RecordedLookup recordedLookup;

	public NtisProjectClient(LookupRestClientFactory restClients, ExternalLookupProperties properties,
		RecordedLookup recordedLookup) {
		this.restClient = restClients.create(properties.lookup().ntisBaseUrl(),
			properties.lookup().collectionReadTimeout());
		this.apiKey = properties.ntisApiKey();
		this.recordedLookup = recordedLookup;
	}

	/**
	 * 사업자번호로 과제 1쪽.
	 *
	 * @param startPosition 시작 위치(1부터)
	 */
	public Recorded<Page> collect(String businessRegistrationNo, int startPosition, UUID syncJobId) {
		String srwr = BusinessRegistrationNumbers.hyphenated(businessRegistrationNo);
		ApiCallRequest request = new ApiCallRequest(SOURCE, SERVICE, OPERATION, Versions.INITIAL,
			Map.of("collection", "project", "SRWR", srwr, "displayCnt", ROWS, "startPosition", startPosition),
			Map.of("bizno", businessRegistrationNo), syncJobId);
		return recordedLookup.executeRecorded(request, () -> JsonNodeFactory.instance.binaryNode(restClient.get()
			.uri("/" + OPERATION + "?apprvKey={key}&collection=project&SRWR={srwr}&displayCnt={rows}"
				+ "&startPosition={start}", apiKey, srwr, ROWS, startPosition)
			.retrieve()
			.body(byte[].class)), body -> parse(body, startPosition));
	}

	static Parsed<Page> parse(JsonNode body, int startPosition) {
		Document document = SafeXml.parse(body.binaryValue());
		Element root = document.getDocumentElement();
		if ("error".equalsIgnoreCase(root.getTagName())) {
			throw new ProviderErrorException("ERROR", root.getTextContent().strip());
		}
		long total = number(SafeXml.text(root, "TOTALHITS"));
		NodeList hits = root.getElementsByTagName("HIT");
		List<ProjectRecord> records = new ArrayList<>();
		for (int index = 0; index < hits.getLength(); index++) {
			records.add(ProjectRecord.of(index, (Element) hits.item(index)));
		}
		return new Parsed<>(new Page(records, startPosition, total), "00", null, total, records.size());
	}

	private static long number(String raw) {
		try {
			return raw == null ? 0 : Long.parseLong(raw);
		} catch (NumberFormatException e) {
			return 0;
		}
	}

	/**
	 * @param startPosition 이 쪽 시작 위치
	 * @param totalCount    전체 건수(TOTALHITS)
	 */
	public record Page(List<ProjectRecord> items, int startPosition, long totalCount) {

		public boolean hasNext() {
			return startPosition - 1L + ROWS < totalCount;
		}

		public int nextStart() {
			return startPosition + ROWS;
		}
	}

	/**
	 * 과제 1건. 값은 원천 문자열 그대로이며 빈 값은 null이다.
	 *
	 * @param index                 응답 HIT 위치
	 * @param businessRegistrationNo CorporateRegistrationNumber(하이픈 포함일 수 있음)
	 * @param goal                  연구 목표(Goal의 Full). 원천은 약 200자에서 잘리고 끝에 "..."가 붙는다. Teaser는 코드가 섞여 쓰지 않는다
	 * @param abstractText          연구 내용 요약(Abstract의 Full). 잘림은 goal과 같다
	 * @param effect                기대 효과(Effect의 Full). 잘림은 goal과 같다
	 * @param keywordsKorean        국문 키워드(Keyword의 Korean, 쉼표 구분 원문)
	 * @param keywordsEnglish       영문 키워드(Keyword의 English, 쉼표 구분 원문)
	 */
	public record ProjectRecord(int index, String projectNumber, String projectYear, String secretProject,
								String titleKorean, String titleEnglish, String managerName, String orderAgency,
								String researchAgency, String manageAgency, String ministry, String performAgent,
								String businessRegistrationNo, String start, String end, String totalStart,
								String totalEnd, String governmentFunds, String sbusinessFunds, String totalFunds,
								String prePjtId, List<String> seriesBefore, List<String> seriesAfter, String goal,
								String abstractText, String effect, String keywordsKorean, String keywordsEnglish) {

		public ProjectRecord {
			seriesBefore = seriesBefore == null ? List.of() : List.copyOf(seriesBefore);
			seriesAfter = seriesAfter == null ? List.of() : List.copyOf(seriesAfter);
		}

		static ProjectRecord of(int index, Element hit) {
			Element title = SafeXml.first(hit, "ProjectTitle");
			Element period = SafeXml.first(hit, "ProjectPeriod");
			Element keyword = SafeXml.first(hit, "Keyword");
			return new ProjectRecord(index, SafeXml.text(hit, "ProjectNumber"), SafeXml.text(hit, "ProjectYear"),
				SafeXml.text(hit, "SecretProject"), child(title, "Korean"), child(title, "English"),
				SafeXml.name(hit, "Manager"), SafeXml.name(hit, "OrderAgency"), SafeXml.name(hit, "ResearchAgency"),
				SafeXml.name(hit, "ManageAgency"), SafeXml.name(hit, "Ministry"), SafeXml.text(hit, "PerformAgent"),
				SafeXml.text(hit, "CorporateRegistrationNumber"), child(period, "Start"), child(period, "End"),
				child(period, "TotalStart"), child(period, "TotalEnd"), SafeXml.text(hit, "GovernmentFunds"),
				SafeXml.text(hit, "SbusinessFunds"), SafeXml.text(hit, "TotalFunds"), SafeXml.text(hit, "PrePjtId"),
				series(SafeXml.text(hit, "SeriesProject"), "before="), series(SafeXml.text(hit, "SeriesProject"), "after="),
				full(hit, "Goal"), full(hit, "Abstract"), full(hit, "Effect"), child(keyword, "Korean"),
				child(keyword, "English"));
		}

		/**
		 * SeriesProject에서 before= 또는 after= 뒤의 과제번호 목록. 없으면 빈 목록.
		 */
		public static List<String> series(String raw, String label) {
			if (raw == null) {
				return List.of();
			}
			int start = raw.indexOf(label);
			if (start < 0) {
				return List.of();
			}
			start += label.length();
			int end = raw.length();
			for (String other : List.of("before=", "after=")) {
				int next = raw.indexOf(other, start);
				if (next >= 0 && next < end) {
					end = next;
				}
			}
			return List.of(raw.substring(start, end).split(",")).stream().map(String::strip)
				.filter(number -> !number.isEmpty()).toList();
		}

		private static String child(Element parent, String tag) {
			return parent == null ? null : SafeXml.text(parent, tag);
		}

		// <Goal><Full>…</Full><Teaser>…</Teaser></Goal> 같은 칸의 Full
		private static String full(Element hit, String tag) {
			return child(SafeXml.first(hit, tag), "Full");
		}
	}
}
