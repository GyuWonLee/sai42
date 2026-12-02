package a509.sai42.company.profile.collect;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.stereotype.Component;

import a509.sai42.company.profile.collect.SourceRecords.Observation;
import a509.sai42.company.profile.collect.SourceRecords.Source;
import a509.sai42.company.profile.collect.SourceRecords.ValueStatus;
import a509.sai42.integration.kipris.KiprisPatentClient;
import a509.sai42.integration.kipris.KiprisPatentClient.PatentRecord;

/**
 * KIPRIS 등록 특허 1건을 받은 응답 위치 그대로 관측한다(내부 항목 {@value #RECORD_FIELD}, 범위 {applicationNo}).
 * 특허고객번호로 받은 특허라 VERIFIED다. 프로필 항목 patents(항목 사전 v5, 빈 범위)는 확정이 가장 최근 성공 수집의 관측으로 만든다.
 * 값은 {applicationNo, title, status, applicationDate, registrationNo, registrationDate, applicants}다.
 */
@Component
public class PatentObservations {

	/** 특허 1건 관측의 항목 코드(프로필 항목이 아니다). */
	public static final String RECORD_FIELD = "patent";

	private final SourceRecords records;

	public PatentObservations(SourceRecords records) {
		this.records = records;
	}

	/**
	 * @param callId  그 특허를 받은 KIPRIS 호출
	 * @param locator 응답 안 그 특허 위치
	 */
	public void observe(UUID companyId, UUID callId, String locator, PatentRecord patent) {
		LocalDate applicationDate = SourceRecords.basicDate(patent.applicationDate());
		Map<String, Object> item = new LinkedHashMap<>();
		item.put("applicationNo", patent.applicationNumber());
		item.put("title", patent.inventionName());
		item.put("status", patent.status());
		item.put("applicationDate", Objects.toString(applicationDate, null));
		item.put("registrationNo", patent.registrationNumber());
		item.put("registrationDate", Objects.toString(SourceRecords.basicDate(patent.registrationDate()), null));
		item.put("applicants", patent.applicants());
		records.observe(new Observation(
			new Source(companyId, callId, KiprisPatentClient.SOURCE, KiprisPatentClient.PATENT_OPERATION),
			RECORD_FIELD, Map.of("applicationNo", patent.applicationNumber()), item, null, null, records.today(),
			"VERIFIED",
			ValueStatus.PRESENT, locator, "/"));
	}
}
