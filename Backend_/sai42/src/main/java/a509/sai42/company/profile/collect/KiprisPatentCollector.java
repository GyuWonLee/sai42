package a509.sai42.company.profile.collect;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import a509.sai42.common.idempotency.RequestHasher;
import a509.sai42.collection.SourceCollector;
import a509.sai42.collection.SyncJob;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.company.profile.collect.SourceRecords.Source;
import a509.sai42.integration.kipris.KiprisPatentClient;
import a509.sai42.integration.kipris.KiprisPatentClient.Applicant;
import a509.sai42.integration.kipris.KiprisPatentClient.Page;
import a509.sai42.integration.kipris.KiprisPatentClient.PatentRecord;
import a509.sai42.integration.support.ExternalLookupException;
import a509.sai42.integration.support.RecordedLookup.Recorded;
import tools.jackson.databind.json.JsonMapper;

/**
 * KIPRIS 등록 특허 수집(KIPRIS/PATENT). KIPRIS 키가 있을 때만 켜진다.
 * <ul>
 *   <li>저장된 특허고객번호(045 KIPRIS_APPLICANT_CODE)가 없으면 사업자번호로 법인 출원인을 조회해 저장한다. 응답의 사업자번호가 이 기업과
 *       같은 행만 쓴다. 없으면 자동 수집하지 않는다(정상 0건, 회원 직접 입력)</li>
 *   <li>특허고객번호로 등록 특허만 받는다(출원·심사 중·거절은 원천에서 빠진다). 출원인 기준이라 양도된 특허도 남을 수 있다(알려진 한계)</li>
 *   <li>특허고객번호로 확인한 관계라 074는 VERIFIED다. 회원이 지운 관계(REJECTED)는 다시 수집해도 바꾸지 않는다</li>
 *   <li>최대 {@value #MAX_PAGES}쪽까지 받는다. 넘으면 받은 것은 저장하고 작업은 PAGE_LIMIT_EXCEEDED로 끝낸다</li>
 * </ul>
 * 프로필 특허 항목은 확정이 가장 최근 성공 수집의 관측으로 만든다. 분류(073)·공보(099)·도면(100)은 쓰는 곳이 없어 저장하지 않는다.
 */
@Component
@ConditionalOnExpression("!'${sai42.external-api.kipris-api-key:}'.isBlank()")
public class KiprisPatentCollector implements SourceCollector {

	private static final Logger log = LoggerFactory.getLogger(KiprisPatentCollector.class);

	static final String DOMAIN = "PATENT";
	static final String MATCH_POLICY = "kipris-applicant-code-v1";
	static final String IDENTIFIER_TYPE = "KIPRIS_APPLICANT_CODE";
	static final int MAX_PAGES = 5;

	private final KiprisPatentClient client;
	private final CompanyNames companyNames;
	private final SourceRecords records;
	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper jsonMapper;
	private final PatentObservations patents;

	public KiprisPatentCollector(KiprisPatentClient client, CompanyNames companyNames, SourceRecords records,
		NamedParameterJdbcTemplate jdbc, JsonMapper jsonMapper, PatentObservations patents) {
		this.client = client;
		this.companyNames = companyNames;
		this.records = records;
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
		this.patents = patents;
	}

	@Override
	public String sourceSystem() {
		return KiprisPatentClient.SOURCE;
	}

	@Override
	public String domainCode() {
		return DOMAIN;
	}

	@Override
	public Outcome collect(SyncJob job, Progress progress) {
		String bizno = SourceRecords.bizno(job);
		Map<String, Found> found = new LinkedHashMap<>();
		boolean truncated;
		String applicantNumber = storedApplicantNumber(job.companyId()).orElse(null);
		try {
			if (applicantNumber == null) {
				Recorded<List<Applicant>> lookup = client.findApplicants(bizno, job.id());
				Optional<Applicant> applicant = lookup.value().stream()
					.filter(row -> row.applicantNumber() != null
						&& bizno.equals(SourceRecords.digits(row.businessRegistrationNo())))
					.findFirst();
				if (applicant.isEmpty()) {
					return new Completed(Map.of("patents", 0, "reason", "NO_APPLICANT_CODE"));
				}
				if (!progress.store(() -> saveApplicantNumber(job.companyId(), lookup.callId(), applicant.get()))) {
					return new LeaseLost();
				}
				applicantNumber = applicant.get().applicantNumber();
			}
			Recorded<Page> page = client.registeredPatents(applicantNumber, bizno, 1, job.id());
			collectPage(page, found);
			while (page.value().hasNext() && page.value().pageNo() < MAX_PAGES) {
				page = client.registeredPatents(applicantNumber, bizno, page.value().pageNo() + 1, job.id());
				collectPage(page, found);
			}
			truncated = page.value().hasNext();
		} catch (ExternalLookupException e) {
			return new Failed(NtsBusinessStatusCollector.LOOKUP_FAILED, e.getMessage(), true);
		}
		Set<String> names = companyNames.of(job.companyId()).keySet();
		String code = applicantNumber;
		return progress.storeResult(() -> save(job.companyId(), code, names, List.copyOf(found.values())))
			.<Outcome>map(count -> truncated
				? SourceRecords.pageLimitExceeded("KIPRIS 등록 특허가 최대 " + MAX_PAGES * KiprisPatentClient.ROWS
					+ "건을 넘었습니다.")
				: new Completed(Map.of("patents", count)))
			.orElseGet(LeaseLost::new);
	}

	private Optional<String> storedApplicantNumber(UUID companyId) {
		return jdbc.queryForList("""
			SELECT identifier_value FROM company_external_identifiers
			WHERE company_id = :companyId AND source_system = :source AND identifier_type = :type
			  AND verification_status = 'VERIFIED'
			ORDER BY created_at DESC
			LIMIT 1
			""", new MapSqlParameterSource("companyId", companyId).addValue("source", KiprisPatentClient.SOURCE)
			.addValue("type", IDENTIFIER_TYPE), String.class).stream().findFirst();
	}

	// 확인된 식별자는 원천·종류·값마다 한 기업에만 속한다(uqx_company_external_identifiers_verified)
	private void saveApplicantNumber(UUID companyId, UUID callId, Applicant applicant) {
		Source source = new Source(companyId, callId, KiprisPatentClient.SOURCE,
			KiprisPatentClient.APPLICANT_OPERATION);
		String locator = "/response/body/items/corpBsApplicantInfo/" + applicant.index();
		int inserted = jdbc.update("""
			INSERT INTO company_external_identifiers (id, company_id, source_system, identifier_type, identifier_value,
			    verification_status, source_refs_json)
			VALUES (:id, :companyId, :source, :type, :value, 'VERIFIED', CAST(:refs AS jsonb))
			ON CONFLICT (source_system, identifier_type, identifier_value) WHERE verification_status = 'VERIFIED'
			DO NOTHING
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("companyId", companyId)
			.addValue("source", KiprisPatentClient.SOURCE).addValue("type", IDENTIFIER_TYPE)
			.addValue("value", applicant.applicantNumber())
			.addValue("refs", records.sourceRefs(source, locator, "/ApplicantNumber")));
		if (inserted == 0) {
			log.warn("KIPRIS 특허고객번호가 다른 기업에 이미 연결되어 있어 넣지 않았습니다. companyId={}", companyId);
		}
	}

	// 출원번호마다 처음 받은 것만 쓴다
	private static void collectPage(Recorded<Page> page, Map<String, Found> found) {
		for (PatentRecord patent : page.value().items()) {
			if (patent.applicationNumber() != null) {
				found.putIfAbsent(patent.applicationNumber(), new Found(page.callId(), patent));
			}
		}
	}

	private int save(UUID companyId, String applicantNumber, Set<String> names, List<Found> found) {
		Instant now = records.now();
		for (Found item : found) {
			UUID patentId = upsertPatent(item, now);
			UUID partyId = insertParties(item, patentId, names);
			Map<String, Object> basis = new LinkedHashMap<>();
			basis.put("policy", MATCH_POLICY);
			basis.put("applicantNumber", applicantNumber);
			// 이름 검색 때 남은 확인 전 관계는 확인으로 올리고, 회원이 지운 관계(REJECTED)는 그대로 둔다
			jdbc.update("""
				INSERT INTO company_patent_relations (id, company_id, patent_id, patent_party_id, relation_type,
				    verification_status, match_basis_json)
				VALUES (:id, :companyId, :patentId, :partyId, 'APPLICANT', 'VERIFIED', CAST(:basis AS jsonb))
				ON CONFLICT ON CONSTRAINT uq_company_patent_relations DO UPDATE
				SET verification_status = 'VERIFIED', match_basis_json = EXCLUDED.match_basis_json
				WHERE company_patent_relations.verification_status = 'UNVERIFIED'
				""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("companyId", companyId)
				.addValue("patentId", patentId).addValue("partyId", partyId)
				.addValue("basis", jsonMapper.writeValueAsString(basis)));
		}
		found.forEach(item -> patents.observe(companyId, item.callId(), locator(item.patent()), item.patent()));
		return found.size();
	}

	private UUID upsertPatent(Found item, Instant now) {
		PatentRecord patent = item.patent();
		Source source = new Source(null, item.callId(), KiprisPatentClient.SOURCE, KiprisPatentClient.PATENT_OPERATION);
		return jdbc.queryForObject("""
			INSERT INTO patents (id, jurisdiction_code, application_number, application_date, invention_title,
			    abstract_text, opening_number, opening_date, registration_number, registration_date,
			    registration_status_raw, observed_at, source_refs_json)
			VALUES (:id, 'KR', :number, :applicationDate, :title, :abstract, :openingNumber, :openingDate,
			        :registrationNumber, :registrationDate, :status, :now, CAST(:refs AS jsonb))
			ON CONFLICT ON CONSTRAINT uq_patents_application DO UPDATE
			SET invention_title = EXCLUDED.invention_title, abstract_text = EXCLUDED.abstract_text,
			    opening_number = EXCLUDED.opening_number, opening_date = EXCLUDED.opening_date,
			    registration_number = EXCLUDED.registration_number, registration_date = EXCLUDED.registration_date,
			    registration_status_raw = EXCLUDED.registration_status_raw, observed_at = EXCLUDED.observed_at,
			    source_refs_json = EXCLUDED.source_refs_json
			RETURNING id
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId())
			.addValue("number", patent.applicationNumber())
			.addValue("applicationDate", sqlDate(patent.applicationDate()))
			.addValue("title", patent.inventionName()).addValue("abstract", patent.abstractText())
			.addValue("openingNumber", patent.openingNumber()).addValue("openingDate", sqlDate(patent.openingDate()))
			.addValue("registrationNumber", patent.registrationNumber())
			.addValue("registrationDate", sqlDate(patent.registrationDate())).addValue("status", patent.status())
			.addValue("now", Timestamp.from(now)).addValue("refs", records.sourceRefs(source, locator(patent), "/")),
			UUID.class);
	}

	// 072 출원인 전체(순서 유지). 관계는 이 기업과 이름이 같은 출원인을, 없으면 첫 출원인을 가리킨다
	private UUID insertParties(Found item, UUID patentId, Set<String> names) {
		PatentRecord patent = item.patent();
		int matchedOrder = 0;
		for (int order = 0; order < patent.applicants().size(); order++) {
			if (names.contains(CompanyNames.normalize(patent.applicants().get(order)))) {
				matchedOrder = order;
				break;
			}
		}
		UUID matched = null;
		for (int order = 0; order < patent.applicants().size(); order++) {
			String name = patent.applicants().get(order);
			jdbc.update("""
				INSERT INTO patent_parties (id, patent_id, api_call_id, party_kind, party_order, party_name,
				    verification_status, source_business_key, record_locator, source_field_path, record_hash)
				VALUES (:id, :patentId, :callId, 'APPLICANT', :order, :name, 'UNVERIFIED', :key, :locator,
				        '/applicantName', :hash)
				ON CONFLICT ON CONSTRAINT uq_patent_parties DO NOTHING
				""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("patentId", patentId)
				.addValue("callId", item.callId()).addValue("order", order).addValue("name", name)
				.addValue("key", "KIPRIS:KR:" + patent.applicationNumber()).addValue("locator", locator(patent))
				.addValue("hash", RequestHasher.sha256(name)));
			if (order == matchedOrder) {
				matched = jdbc.queryForObject("""
					SELECT id FROM patent_parties
					WHERE patent_id = :patentId AND api_call_id = :callId AND record_locator = :locator
					  AND party_kind = 'APPLICANT' AND party_order = :order
					""", new MapSqlParameterSource().addValue("patentId", patentId).addValue("callId", item.callId())
					.addValue("locator", locator(patent)).addValue("order", order), UUID.class);
			}
		}
		return matched;
	}

	private static String locator(PatentRecord patent) {
		return "/response/body/items/item/" + patent.index();
	}

	private static Date sqlDate(String raw) {
		LocalDate date = SourceRecords.basicDate(raw);
		return date == null ? null : Date.valueOf(date);
	}

	private record Found(UUID callId, PatentRecord patent) {
	}
}
