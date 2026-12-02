package a509.sai42.integration.nts;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import a509.sai42.integration.support.ApiCallRequest;
import a509.sai42.integration.support.ApiCallRequest.Versions;
import a509.sai42.integration.support.ExternalLookupConfig.ExternalLookupProperties;
import a509.sai42.integration.support.ExternalLookupConfig.LookupRestClientFactory;
import a509.sai42.integration.support.LookupJson;
import a509.sai42.integration.support.RecordedLookup;
import a509.sai42.integration.support.RecordedLookup.Parsed;
import a509.sai42.integration.support.RecordedLookup.ProviderErrorException;
import a509.sai42.integration.support.RecordedLookup.Recorded;
import tools.jackson.databind.JsonNode;

/**
 * 국세청 사업자등록 상태조회(공공데이터포털 nts-businessman/v1/status). 가입 자동 소속 확인의 필수 단계이고,
 * 기업 프로필 수집(72)에서도 같은 조회로 상세 값까지 받는다.
 */
@Component
public class NtsBusinessStatusClient {

	public static final String SOURCE = "NTS";
	public static final String SERVICE = "nts-businessman";
	public static final String OPERATION = "status";

	private final RestClient restClient;
	private final RestClient collectionClient;
	private final String serviceKey;
	private final RecordedLookup recordedLookup;

	public NtsBusinessStatusClient(LookupRestClientFactory restClients,
		ExternalLookupProperties properties, RecordedLookup recordedLookup) {
		this.restClient = restClients.create(properties.lookup().ntsBaseUrl(), properties.lookup().readTimeout());
		this.collectionClient = restClients.create(properties.lookup().ntsBaseUrl(),
			properties.lookup().collectionReadTimeout());
		this.serviceKey = properties.openDataPortalServiceKey();
		this.recordedLookup = recordedLookup;
	}

	/**
	 * @param businessRegistrationNo 숫자 10자리
	 * @throws a509.sai42.integration.support.ExternalLookupException 호출·해석 실패
	 */
	public NtsBusinessStatus lookup(String businessRegistrationNo) {
		return recordedLookup.execute(request(businessRegistrationNo, null),
			() -> call(restClient, businessRegistrationNo), body -> parse(body, businessRegistrationNo)).status();
	}

	/**
	 * 수집 작업용 조회. 응답 위치·상세 값과 api_call ID를 함께 돌려준다.
	 *
	 * @param syncJobId 047 수집 작업 ID(041 api_call에 연결)
	 * @throws a509.sai42.integration.support.ExternalLookupException 호출·해석 실패
	 */
	public Recorded<NtsStatusRecord> collect(String businessRegistrationNo, UUID syncJobId) {
		return recordedLookup.executeRecorded(request(businessRegistrationNo, syncJobId),
			() -> call(collectionClient, businessRegistrationNo), body -> parse(body, businessRegistrationNo));
	}

	private ApiCallRequest request(String businessRegistrationNo, UUID syncJobId) {
		return new ApiCallRequest(SOURCE, SERVICE, OPERATION, Versions.INITIAL, Map.of("b_no", businessRegistrationNo),
			Map.of("bizno", businessRegistrationNo), syncJobId);
	}

	private JsonNode call(RestClient client, String businessRegistrationNo) {
		return client.post()
			.uri("/status?serviceKey={serviceKey}", serviceKey)
			.contentType(MediaType.APPLICATION_JSON)
			.body(Map.of("b_no", List.of(businessRegistrationNo)))
			.retrieve()
			.body(JsonNode.class);
	}

	private static Parsed<NtsStatusRecord> parse(JsonNode body, String businessRegistrationNo) {
		String statusCode = LookupJson.text(body, "status_code");
		if (!"OK".equals(statusCode)) {
			throw new ProviderErrorException(statusCode, LookupJson.text(body, "message"));
		}
		List<JsonNode> data = LookupJson.items(body.get("data"));
		for (int index = 0; index < data.size(); index++) {
			JsonNode item = data.get(index);
			if (!businessRegistrationNo.equals(LookupJson.text(item, "b_no"))) {
				continue;
			}
			NtsBusinessStatus status = new NtsBusinessStatus(LookupJson.text(item, "b_stt_cd"),
				LookupJson.text(item, "b_stt"), LookupJson.text(item, "tax_type"));
			NtsStatusRecord record = new NtsStatusRecord(index, status, LookupJson.text(item, "tax_type_cd"),
				LookupJson.text(item, "end_dt"), LookupJson.text(item, "tax_type_change_dt"),
				LookupJson.text(item, "invoice_apply_dt"), LookupJson.text(item, "rbf_tax_type"),
				LookupJson.text(item, "rbf_tax_type_cd"), LookupJson.text(item, "utcc_yn"));
			return new Parsed<>(record, statusCode, null, null, status.isRegistered() ? 1 : 0);
		}
		throw new IllegalStateException("요청한 사업자번호의 결과가 없습니다.");
	}

	/**
	 * @param statusCode 01 계속사업자, 02 휴업자, 03 폐업자, null 국세청 미등록
	 * @param taxType    과세 유형 이름. 미등록이면 국세청 안내 문구
	 */
	public record NtsBusinessStatus(String statusCode, String statusName, String taxType) {

		public boolean isActive() {
			return "01".equals(statusCode);
		}

		public boolean isRegistered() {
			return statusCode != null;
		}
	}

	/**
	 * 응답 data 배열의 한 행. 날짜는 원천 형식(yyyyMMdd) 그대로다.
	 *
	 * @param index               응답 data 배열 위치(원천 위치 기록용)
	 * @param endDate             폐업일
	 * @param previousTaxType     직전 과세 유형(rbf_tax_type)
	 * @param utccFlag            단위과세전환 폐업 여부(utcc_yn)
	 */
	public record NtsStatusRecord(int index, NtsBusinessStatus status, String taxTypeCode, String endDate,
								  String taxTypeChangedDate, String invoiceAppliedDate, String previousTaxType,
								  String previousTaxTypeCode, String utccFlag) {
	}
}
