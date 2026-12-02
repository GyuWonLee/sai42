package a509.sai42.company.profile.collect;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import a509.sai42.collection.SourceCollector;
import a509.sai42.collection.SyncJob;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.profile.collect.SourceRecords.RowRecorder;
import a509.sai42.company.profile.collect.SourceRecords.Source;
import a509.sai42.integration.fsc.FscCorpOutlineClient;
import a509.sai42.integration.fsc.FscCorpOutlineClient.FscOutlineRecord;
import a509.sai42.integration.support.ExternalLookupException;
import a509.sai42.integration.support.RecordedLookup.Recorded;

/**
 * 금융위 기업개황 수집(FSC/CORP_OUTLINE). 최신 1행으로 049 관측·083 본사 주소·045 DART 고유번호를 한 트랜잭션에 넣는다.
 * <ul>
 *   <li>조회 결과 없음(금융위 미등록)은 정상 0건으로 완료한다</li>
 *   <li>중소기업 여부는 Y일 때만 SMALL_MEDIUM 관측이다. 빈 값은 "모름"(NOT_PROVIDED)이며 "중소기업 아님"이 아니다(실측상 N이 오지 않음)</li>
 *   <li>fssCorpUnqNo는 OpenDART corp_code와 같아 045 DART_CORP_CODE로 둔다(DART API는 호출하지 않음)</li>
 *   <li>주소는 문자열만 오므로 지역은 이름만 담고 코드는 null이다(표준 코드 변환은 하지 않는다)</li>
 *   <li>프로필 화면용(항목 사전 v3): 대표자·법인등록번호·상장 구분·영문명·상세 주소·홈페이지. 빈 값은 NOT_PROVIDED</li>
 * </ul>
 */
@Component
public class FscCorpOutlineCollector implements SourceCollector {

	static final String DOMAIN = "CORP_OUTLINE";
	static final String SMALL_MEDIUM = "SMALL_MEDIUM";
	private static final Logger log = LoggerFactory.getLogger(FscCorpOutlineCollector.class);

	private final FscCorpOutlineClient client;
	private final SourceRecords records;
	private final NamedParameterJdbcTemplate jdbc;

	public FscCorpOutlineCollector(FscCorpOutlineClient client, SourceRecords records,
		NamedParameterJdbcTemplate jdbc) {
		this.client = client;
		this.records = records;
		this.jdbc = jdbc;
	}

	@Override
	public String sourceSystem() {
		return FscCorpOutlineClient.SOURCE;
	}

	@Override
	public String domainCode() {
		return DOMAIN;
	}

	@Override
	public Outcome collect(SyncJob job, Progress progress) {
		Recorded<Optional<FscOutlineRecord>> recorded;
		try {
			recorded = client.collect(SourceRecords.bizno(job), job.id());
		} catch (ExternalLookupException e) {
			return new Failed(NtsBusinessStatusCollector.LOOKUP_FAILED, e.getMessage(), true);
		}
		Source source = new Source(job.companyId(), recorded.callId(), FscCorpOutlineClient.SOURCE,
			FscCorpOutlineClient.OPERATION);
		Optional<FscOutlineRecord> record = recorded.value();
		if (record.isPresent() && !progress.store(() -> save(source, record.get()))) {
			return new LeaseLost();
		}
		return new Completed(Map.of("received", recorded.value().isPresent() ? 1 : 0,
			"apiCallId", recorded.callId().toString()));
	}

	private void save(Source source, FscOutlineRecord record) {
		String locator = "/response/body/items/item/" + record.index();
		LocalDate basisDate = SourceRecords.basicDate(record.lastOpegDate());
		RowRecorder row = records.row(source, basisDate, locator);
		row.text(ProfileFields.COMPANY_NAME, record.outline().corpName(), "/corpNm");
		row.value(ProfileFields.ESTABLISHED_DATE,
			SourceRecords.isoDate(SourceRecords.basicDate(record.establishedDate())), record.establishedDate(),
			"/enpEstbDt");
		row.value(ProfileFields.COMPANY_SIZE, "Y".equals(record.smallMediumFlag()) ? SMALL_MEDIUM : null,
			record.smallMediumFlag(), "/smenpYn");
		if (record.address() != null) {
			Region region = Region.ofName(record.address());
			row.value(ProfileFields.HEADQUARTERS_REGION, region.toValue(), record.address(), "/enpBsadr");
			saveAddress(source, record, region, locator);
		}
		row.value(ProfileFields.HEADQUARTERS_ADDRESS,
			SourceRecords.address(record.postalCode(), record.address(), record.addressDetail()), record.address(),
			"/enpBsadr");
		row.text(ProfileFields.REPRESENTATIVE_NAME, record.representativeName(), "/enpRprFnm");
		String corporateNo = SourceRecords.digits(record.corporateRegistrationNo());
		row.value(ProfileFields.CORPORATE_REGISTRATION_NO,
			corporateNo != null && corporateNo.length() == 13 ? corporateNo : null, record.corporateRegistrationNo(),
			"/crno");
		row.value(ProfileFields.LISTING_STATUS, SourceRecords.codeName(record.listingCode(), record.listingName()),
			record.listingCode(), "/corpRegMrktDcd");
		row.text(ProfileFields.ENGLISH_NAME, record.englishName(), "/corpEnsnNm");
		row.text(ProfileFields.HOMEPAGE_URL, record.outline().homepageUrl(), "/enpHmpgUrl");
		if (record.outline().fssCorpUnqNo() != null) {
			saveDartCorpCode(source, record.outline().fssCorpUnqNo(), locator);
		}
	}

	private void saveAddress(Source source, FscOutlineRecord record, Region region, String locator) {
		jdbc.update("""
			INSERT INTO company_addresses (id, company_id, address_type, postal_code, region_name, is_headquarters,
			    source_type, verification_status, api_call_id, record_locator, source_ref_json, address_line1,
			    address_line2)
			VALUES (:id, :companyId, 'HEAD_OFFICE', :postal, :region, true, 'FSC', 'VERIFIED', :callId, :locator,
			        CAST(:ref AS jsonb), :line1, :line2)
			ON CONFLICT ON CONSTRAINT uq_company_addresses DO NOTHING
			""", new MapSqlParameterSource()
			.addValue("id", IdGenerator.newId()).addValue("companyId", source.companyId())
			.addValue("postal", record.postalCode()).addValue("region", region.name())
			.addValue("callId", source.apiCallId()).addValue("locator", locator)
			.addValue("ref", records.sourceRef(source, locator, "/enpBsadr"))
			.addValue("line1", record.address()).addValue("line2", record.addressDetail()));
	}

	// 확인된 식별자는 원천·종류·값마다 한 기업에만 속한다(uqx_company_external_identifiers_verified)
	private void saveDartCorpCode(Source source, String corpCode, String locator) {
		int inserted = jdbc.update("""
			INSERT INTO company_external_identifiers (id, company_id, source_system, identifier_type, identifier_value,
			    verification_status, source_refs_json)
			VALUES (:id, :companyId, 'FSC', 'DART_CORP_CODE', :value, 'VERIFIED', CAST(:refs AS jsonb))
			ON CONFLICT (source_system, identifier_type, identifier_value) WHERE verification_status = 'VERIFIED'
			DO NOTHING
			""", new MapSqlParameterSource()
			.addValue("id", IdGenerator.newId()).addValue("companyId", source.companyId())
			.addValue("value", corpCode).addValue("refs", records.sourceRefs(source, locator, "/fssCorpUnqNo")));
		if (inserted == 0) {
			List<UUID> owners = jdbc.queryForList("""
				SELECT company_id FROM company_external_identifiers
				WHERE source_system = 'FSC' AND identifier_type = 'DART_CORP_CODE' AND identifier_value = :value
				  AND verification_status = 'VERIFIED'
				""", new MapSqlParameterSource("value", corpCode), UUID.class);
			if (!owners.contains(source.companyId())) {
				log.warn("DART 고유번호가 다른 기업에 이미 연결되어 있어 넣지 않았습니다. companyId={} owner={}",
					source.companyId(), owners);
			}
		}
	}
}
