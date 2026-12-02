package a509.sai42.company.profile.collect;

import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import a509.sai42.collection.SourceCollector;
import a509.sai42.collection.SyncJob;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.profile.collect.SourceRecords.RowRecorder;
import a509.sai42.company.profile.collect.SourceRecords.Source;
import a509.sai42.integration.nts.NtsBusinessStatusClient;
import a509.sai42.integration.nts.NtsBusinessStatusClient.NtsStatusRecord;
import a509.sai42.integration.support.ExternalLookupException;
import a509.sai42.integration.support.RecordedLookup.Recorded;

/**
 * 국세청 사업자 상태 수집(NTS/BUSINESS_STATUS). 044 확인 결과·098 상세·049 businessStatus·taxType·businessStatusDetail을
 * 한 트랜잭션에 넣는다.
 * 국세청 미등록은 정상 응답이다(044 REJECTED, businessStatus UNKNOWN). 호출·해석 실패만 재시도한다.
 */
@Component
public class NtsBusinessStatusCollector implements SourceCollector {

	static final String DOMAIN = "BUSINESS_STATUS";
	static final String LOOKUP_FAILED = "LOOKUP_FAILED";
	// 직전 과세 유형 코드 99(해당없음)
	private static final String NOT_APPLICABLE = "99";

	private final NtsBusinessStatusClient client;
	private final SourceRecords records;
	private final NamedParameterJdbcTemplate jdbc;

	public NtsBusinessStatusCollector(NtsBusinessStatusClient client, SourceRecords records,
		NamedParameterJdbcTemplate jdbc) {
		this.client = client;
		this.records = records;
		this.jdbc = jdbc;
	}

	@Override
	public String sourceSystem() {
		return NtsBusinessStatusClient.SOURCE;
	}

	@Override
	public String domainCode() {
		return DOMAIN;
	}

	@Override
	public Outcome collect(SyncJob job, Progress progress) {
		Recorded<NtsStatusRecord> recorded;
		try {
			recorded = client.collect(SourceRecords.bizno(job), job.id());
		} catch (ExternalLookupException e) {
			return new Failed(LOOKUP_FAILED, e.getMessage(), true);
		}
		NtsStatusRecord record = recorded.value();
		Source source = new Source(job.companyId(), recorded.callId(), NtsBusinessStatusClient.SOURCE,
			NtsBusinessStatusClient.OPERATION);
		if (!progress.store(() -> save(source, record))) {
			return new LeaseLost();
		}
		return new Completed(Map.of("received", record.status().isRegistered() ? 1 : 0,
			"apiCallId", recorded.callId().toString()));
	}

	private void save(Source source, NtsStatusRecord record) {
		String locator = "/data/" + record.index();
		boolean registered = record.status().isRegistered();
		UUID verificationId = IdGenerator.newId();
		int inserted = jdbc.update("""
			INSERT INTO company_verifications (id, company_id, verification_type, verification_status,
			    business_status_code, business_status_name, tax_type_code, tax_type_name, closed_date,
			    tax_type_changed_date, checked_at, reason_text, api_call_id, record_locator, source_ref_json)
			VALUES (:id, :companyId, 'BUSINESS_STATUS', :verification, :statusCode, :statusName, :taxTypeCode,
			        :taxType, :closedDate, :taxTypeChanged, :checkedAt, :reason, :callId, :locator, CAST(:ref AS jsonb))
			ON CONFLICT ON CONSTRAINT uq_company_verifications_source DO NOTHING
			""", new MapSqlParameterSource()
			.addValue("id", verificationId).addValue("companyId", source.companyId())
			.addValue("verification", registered ? "VERIFIED" : "REJECTED")
			.addValue("statusCode", record.status().statusCode()).addValue("statusName", record.status().statusName())
			.addValue("taxTypeCode", registered ? record.taxTypeCode() : null)
			.addValue("taxType", registered ? record.status().taxType() : null)
			.addValue("closedDate", SourceRecords.date(SourceRecords.basicDate(record.endDate())))
			.addValue("taxTypeChanged", SourceRecords.date(SourceRecords.basicDate(record.taxTypeChangedDate())))
			.addValue("checkedAt", Timestamp.from(records.now()))
			// 미등록이면 국세청 안내 문구가 과세 유형 자리에 온다
			.addValue("reason", registered ? null : record.status().taxType())
			.addValue("callId", source.apiCallId()).addValue("locator", locator)
			.addValue("ref", records.sourceRef(source, locator, "/")));
		if (inserted == 1 && registered) {
			jdbc.update("""
				INSERT INTO company_business_status_details (id, company_id, company_verification_id,
				    invoice_applied_date, previous_tax_type_name, previous_tax_type_code, utcc_flag_raw, checked_at,
				    api_call_id, record_locator, source_ref_json)
				VALUES (:id, :companyId, :verificationId, :invoiceApplied, :previousTaxType, :previousTaxTypeCode,
				        :utcc, :checkedAt, :callId, :locator, CAST(:ref AS jsonb))
				ON CONFLICT ON CONSTRAINT uq_business_status_details_verification DO NOTHING
				""", new MapSqlParameterSource()
				.addValue("id", IdGenerator.newId()).addValue("companyId", source.companyId())
				.addValue("verificationId", verificationId)
				.addValue("invoiceApplied", SourceRecords.date(SourceRecords.basicDate(record.invoiceAppliedDate())))
				.addValue("previousTaxType", record.previousTaxType())
				.addValue("previousTaxTypeCode", record.previousTaxTypeCode())
				.addValue("utcc", record.utccFlag()).addValue("checkedAt", Timestamp.from(records.now()))
				.addValue("callId", source.apiCallId()).addValue("locator", locator)
				.addValue("ref", records.sourceRef(source, locator, "/")));
		}
		RowRecorder row = records.row(source, records.today(), locator);
		row.value(ProfileFields.BUSINESS_STATUS, businessStatus(record.status().statusCode()),
			record.status().statusCode(), "/b_stt_cd");
		// 미등록이면 과세 유형 자리에 안내 문구가 오므로 과세 유형·상세는 모름으로 둔다
		if (!registered) {
			row.value(ProfileFields.TAX_TYPE, null, null, "/tax_type_cd");
			row.value(ProfileFields.BUSINESS_STATUS_DETAIL, null, null, "/");
			return;
		}
		row.value(ProfileFields.TAX_TYPE, SourceRecords.codeName(record.taxTypeCode(), record.status().taxType()),
			record.taxTypeCode(), "/tax_type_cd");
		row.value(ProfileFields.BUSINESS_STATUS_DETAIL, statusDetail(record), null, "/");
	}

	// 사업자 상태 상세. 직전 과세 유형 99(해당없음)는 null로 둔다
	private static Map<String, Object> statusDetail(NtsStatusRecord record) {
		Map<String, Object> value = new LinkedHashMap<>();
		value.put("closedDate", SourceRecords.isoDate(SourceRecords.basicDate(record.endDate())));
		value.put("taxTypeChangedDate", SourceRecords.isoDate(SourceRecords.basicDate(record.taxTypeChangedDate())));
		value.put("invoiceAppliedDate", SourceRecords.isoDate(SourceRecords.basicDate(record.invoiceAppliedDate())));
		value.put("previousTaxType", NOT_APPLICABLE.equals(record.previousTaxTypeCode()) ? null
			: SourceRecords.codeName(record.previousTaxTypeCode(), record.previousTaxType()));
		return value;
	}

	// ERD d_companies_company_status와 같은 값. 미등록은 UNKNOWN
	static String businessStatus(String statusCode) {
		if (statusCode == null) {
			return "UNKNOWN";
		}
		return switch (statusCode) {
			case "01" -> "ACTIVE";
			case "02" -> "SUSPENDED";
			case "03" -> "CLOSED";
			default -> "UNKNOWN";
		};
	}
}
