package a509.sai42.company.profile.collect;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import a509.sai42.common.idempotency.RequestHasher;
import a509.sai42.collection.SourceCollector;
import a509.sai42.collection.SyncJob;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.profile.collect.SourceRecords.Observation;
import a509.sai42.company.profile.collect.SourceRecords.Source;
import a509.sai42.integration.procurement.vendor.G2bVendorClient;
import a509.sai42.integration.procurement.vendor.G2bVendorClient.Page;
import a509.sai42.integration.procurement.vendor.G2bVendorClient.SanctionRecord;
import a509.sai42.integration.support.ExternalLookupException;
import a509.sai42.integration.support.RecordedLookup.Recorded;

/**
 * 나라장터 부정당 제재 수집(G2B/SANCTION, 기능명세 BR-F06). 081 조회 기록·082 제재 기록·049 sanctionStatus를 한 트랜잭션에 넣는다.
 * <ul>
 *   <li>원천은 현재 유효한 제재만 준다(만료 이력 없음). 0건은 정상 결과(NOT_FOUND, sanctioned=false)다</li>
 *   <li>제재정지(rsttProgrsNm)는 효력이 없다고 본다. 제재·제재정정·재개는 기간 안이면 유효하다</li>
 *   <li>082 sanction_type은 임시 text라 원천 근거 법령 구분(lawordNm)을 그대로 둔다</li>
 * </ul>
 */
@Component
public class G2bSanctionCollector implements SourceCollector {

	static final String DOMAIN = "SANCTION";
	static final String SUSPENDED = "제재정지";

	private final G2bVendorClient client;
	private final SourceRecords records;
	private final NamedParameterJdbcTemplate jdbc;

	public G2bSanctionCollector(G2bVendorClient client, SourceRecords records, NamedParameterJdbcTemplate jdbc) {
		this.client = client;
		this.records = records;
		this.jdbc = jdbc;
	}

	@Override
	public String sourceSystem() {
		return G2bVendorClient.SOURCE;
	}

	@Override
	public String domainCode() {
		return DOMAIN;
	}

	@Override
	public Outcome collect(SyncJob job, Progress progress) {
		String bizno = SourceRecords.bizno(job);
		List<Recorded<Page<SanctionRecord>>> pages = new ArrayList<>();
		try {
			Recorded<Page<SanctionRecord>> page = client.collectSanctions(bizno, 1, job.id());
			pages.add(page);
			while (page.value().hasNext()) {
				page = client.collectSanctions(bizno, page.value().pageNo() + 1, job.id());
				pages.add(page);
			}
		} catch (ExternalLookupException e) {
			return new Failed(NtsBusinessStatusCollector.LOOKUP_FAILED, e.getMessage(), true);
		}
		return progress.storeResult(() -> save(job, bizno, pages))
			.<Outcome>map(found -> new Completed(Map.of("received", found))).orElseGet(LeaseLost::new);
	}

	private int save(SyncJob job, String bizno, List<Recorded<Page<SanctionRecord>>> pages) {
		Source first = new Source(job.companyId(), pages.getFirst().callId(), G2bVendorClient.SOURCE,
			G2bVendorClient.SANCTION);
		int total = pages.stream().mapToInt(page -> page.value().items().size()).sum();
		UUID checkId = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_sanction_checks (id, company_id, api_call_id, query_scope_json, checked_at, check_status,
			    returned_count)
			VALUES (:id, :companyId, :callId, CAST(:scope AS jsonb), :checkedAt, :status, :count)
			""", new MapSqlParameterSource()
			.addValue("id", checkId).addValue("companyId", job.companyId()).addValue("callId", first.apiCallId())
			.addValue("scope", "{\"bizno\":\"" + bizno + "\",\"inqryDiv\":\"1\",\"coverage\":\"CURRENTLY_EFFECTIVE\"}")
			.addValue("checkedAt", Timestamp.from(records.now()))
			.addValue("status", total == 0 ? "NOT_FOUND" : "FOUND").addValue("count", total));
		LocalDate today = records.today();
		List<Map<String, Object>> sanctions = new ArrayList<>();
		boolean sanctioned = false;
		for (Recorded<Page<SanctionRecord>> page : pages) {
			Source source = new Source(job.companyId(), page.callId(), G2bVendorClient.SOURCE, G2bVendorClient.SANCTION);
			for (SanctionRecord record : page.value().items()) {
				String locator = "/response/body/items/" + record.index();
				LocalDate from = SourceRecords.parseIsoDate(record.startDate());
				LocalDate to = SourceRecords.parseIsoDate(record.endDate());
				jdbc.update("""
					INSERT INTO company_sanction_records (id, company_sanction_check_id, source_event_key, sanction_type,
					    reason_text, effective_from, effective_to, verification_status, source_refs_json)
					VALUES (:id, :checkId, :eventKey, :type, :reason, :from, :to, 'VERIFIED', CAST(:refs AS jsonb))
					ON CONFLICT ON CONSTRAINT uq_sanction_records DO NOTHING
					""", new MapSqlParameterSource()
					.addValue("id", IdGenerator.newId()).addValue("checkId", checkId)
					.addValue("eventKey", eventKey(bizno, record)).addValue("type", record.lawName())
					.addValue("reason", record.reason()).addValue("from", SourceRecords.date(from))
					.addValue("to", SourceRecords.date(to))
					.addValue("refs", records.sourceRefs(source, locator, "/")));
				boolean effective = isEffective(record.progress(), from, to, today);
				sanctioned |= effective;
				Map<String, Object> value = new LinkedHashMap<>();
				value.put("agency", record.agencyName());
				value.put("from", from == null ? null : from.toString());
				value.put("until", to == null ? null : to.toString());
				value.put("progress", record.progress());
				// 미충족 이유 표시용(010 SANCTION 판정). 사유는 원천 조항 코드명, 근거 법령은 원천 법령명이다
				value.put("reason", record.reason());
				value.put("lawName", record.lawName());
				value.put("effective", effective);
				sanctions.add(value);
			}
		}
		Map<String, Object> status = new LinkedHashMap<>();
		status.put("sanctioned", sanctioned);
		status.put("records", sanctions);
		records.observe(Observation.verified(first, ProfileFields.SANCTION_STATUS, status, null, today,
			"/response/body", "/items"));
		return total;
	}

	static boolean isEffective(String progress, LocalDate from, LocalDate to, LocalDate today) {
		if (SUSPENDED.equals(progress)) {
			return false;
		}
		return (from == null || !today.isBefore(from)) && (to == null || !today.isAfter(to));
	}

	// 원천에 제재 ID가 없어 처분 내용으로 만든다(같은 처분은 같은 키)
	private static String eventKey(String bizno, SanctionRecord record) {
		String text = String.join("|", bizno, Objects.toString(record.startDate(), ""),
			Objects.toString(record.endDate(), ""), Objects.toString(record.agencyCode(), ""),
			Objects.toString(record.documentName(), ""), Objects.toString(record.lawClause(), ""));
		return RequestHasher.sha256(text);
	}
}
