package a509.sai42.company.profile.collect;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.IntFunction;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import a509.sai42.collection.SourceCollector;
import a509.sai42.collection.SyncJob;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.profile.collect.SourceRecords.Observation;
import a509.sai42.company.profile.collect.SourceRecords.RowRecorder;
import a509.sai42.company.profile.collect.SourceRecords.Source;
import a509.sai42.integration.procurement.vendor.G2bVendorClient;
import a509.sai42.integration.procurement.vendor.G2bVendorClient.IndustryRecord;
import a509.sai42.integration.procurement.vendor.G2bVendorClient.Page;
import a509.sai42.integration.procurement.vendor.G2bVendorClient.ProductRecord;
import a509.sai42.integration.procurement.vendor.G2bVendorClient.VendorRecord;
import a509.sai42.integration.support.ExternalLookupException;
import a509.sai42.integration.support.RecordedLookup.Recorded;

/**
 * 나라장터 조달업체 수집(G2B/VENDOR). 기본정보 → 업종 → 공급물품 순서로 부르고, 단계마다 짧은 트랜잭션으로 적재한 뒤 진행 위치를 옮긴다.
 * <ul>
 *   <li>기본정보: 065 조달 등록, 083 주소, 049 companyName·establishedDate·headquartersRegion(코드 포함)·employeeCount·
 *       procurementRegistration. 항목 사전 v3: 대표자·영문명·홈페이지(금융위 대체값), 사업·제조 구분,
 *       본사 등록이면 headquartersAddress, 지사 등록이면 branchRegions(본사 지역·주소로 남기지 않음)</li>
 *   <li>조달업체 미등록은 정상 0건이다(procurementRegistration registered=false). 업종·물품은 부르지 않는다</li>
 *   <li>업종 087·공급물품 088은 모든 쪽을 받은 뒤 한 번에 넣고 049 industryCodes·supplyProducts 목록 관측 1건을 남긴다</li>
 *   <li>종업원 수 0은 "모름"으로 본다(금융위와 같은 기준)</li>
 * </ul>
 */
@Component
public class G2bVendorCollector implements SourceCollector {

	static final String DOMAIN = "VENDOR";
	static final String STEP = "step";
	static final String STEP_INDUSTRY = "INDUSTRY";
	static final String STEP_PRODUCT = "PRODUCT";
	// 나라장터 등록 주소는 업체당 하나라 지점 범위 키를 고정한다(주소가 바뀌면 같은 범위의 최신 관측이 이긴다)
	static final String BRANCH_KEY = "G2B";

	private final G2bVendorClient client;
	private final SourceRecords records;
	private final NamedParameterJdbcTemplate jdbc;

	public G2bVendorCollector(G2bVendorClient client, SourceRecords records, NamedParameterJdbcTemplate jdbc) {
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
		Object step = job.checkpoint().get(STEP);
		try {
			if (step == null) {
				Recorded<Page<VendorRecord>> basic = client.collectBasic(bizno, job.id());
				Source source = source(job, basic.callId(), G2bVendorClient.BASIC);
				if (basic.value().items().isEmpty()) {
					return progress.store(() -> saveUnregistered(source))
						? new Completed(Map.of("registered", false)) : new LeaseLost();
				}
				if (!progress.store(() -> saveBasic(source, basic.value().items().getFirst()))
					|| !progress.save(Map.of(STEP, STEP_INDUSTRY))) {
					return new LeaseLost();
				}
				step = STEP_INDUSTRY;
			}
			if (STEP_INDUSTRY.equals(step)) {
				List<Recorded<Page<IndustryRecord>>> pages = pages(page -> client.collectIndustries(bizno, page, job.id()));
				if (!progress.store(() -> saveIndustries(job, pages)) || !progress.save(Map.of(STEP, STEP_PRODUCT))) {
					return new LeaseLost();
				}
			}
			List<Recorded<Page<ProductRecord>>> pages = pages(page -> client.collectProducts(bizno, page, job.id()));
			return progress.store(() -> saveProducts(job, pages))
				? new Completed(Map.of("registered", true, "products", count(pages))) : new LeaseLost();
		} catch (ExternalLookupException e) {
			return new Failed(NtsBusinessStatusCollector.LOOKUP_FAILED, e.getMessage(), true);
		}
	}

	private static <T> List<Recorded<Page<T>>> pages(IntFunction<Recorded<Page<T>>> fetch) {
		List<Recorded<Page<T>>> pages = new ArrayList<>();
		Recorded<Page<T>> page = fetch.apply(1);
		pages.add(page);
		while (page.value().hasNext()) {
			page = fetch.apply(page.value().pageNo() + 1);
			pages.add(page);
		}
		return pages;
	}

	private static int count(List<? extends Recorded<? extends Page<?>>> pages) {
		return pages.stream().mapToInt(page -> page.value().items().size()).sum();
	}

	private static Source source(SyncJob job, UUID callId, String operation) {
		return new Source(job.companyId(), callId, G2bVendorClient.SOURCE, operation);
	}

	private void saveUnregistered(Source source) {
		Map<String, Object> value = new LinkedHashMap<>();
		value.put("registered", false);
		value.put("registeredAt", null);
		records.observe(Observation.verified(source, ProfileFields.PROCUREMENT_REGISTRATION, value, null,
			records.today(), "/response/body", "/totalCount"));
	}

	private void saveBasic(Source source, VendorRecord vendor) {
		String locator = "/response/body/items/" + vendor.index();
		LocalDate basisDate = SourceRecords.parseIsoDate(vendor.changedAt());
		Long employees = number(vendor.employeeCount());
		Region region = Region.ofCode(vendor.regionCode(), vendor.regionName());
		jdbc.update("""
			INSERT INTO company_procurement_registrations (id, company_id, basis_at, company_name, english_name,
			    ceo_name, opening_date, region_code, region_name, postal_code, homepage_url, fax_no,
			    head_office_division_name, country_name, business_division_code, business_division_name,
			    manufacturing_division_code, manufacturing_division_name, employee_count, api_call_id, record_locator,
			    source_ref_json, address_line1, address_line2)
			VALUES (:id, :companyId, :basisAt, :name, :englishName, :ceo, :opening, :regionCode, :regionName, :postal,
			        :homepage, :fax, :headOffice, :country, :businessCode, :businessName, :manufacturingCode,
			        :manufacturingName, :employees, :callId, :locator, CAST(:ref AS jsonb), :line1, :line2)
			ON CONFLICT ON CONSTRAINT uq_procurement_registrations DO NOTHING
			""", new MapSqlParameterSource()
			.addValue("id", IdGenerator.newId()).addValue("companyId", source.companyId())
			.addValue("basisAt", Timestamp.from(records.now())).addValue("name", vendor.vendor().corpName())
			.addValue("englishName", vendor.englishName()).addValue("ceo", vendor.ceoName())
			.addValue("opening", SourceRecords.date(SourceRecords.parseIsoDate(vendor.openingDate())))
			.addValue("regionCode", vendor.regionCode()).addValue("regionName", vendor.regionName())
			.addValue("postal", vendor.postalCode()).addValue("homepage", vendor.vendor().homepageUrl())
			.addValue("fax", vendor.faxNo()).addValue("headOffice", vendor.headOfficeDivision())
			.addValue("country", vendor.countryName()).addValue("businessCode", vendor.businessDivisionCode())
			.addValue("businessName", vendor.businessDivisionName())
			.addValue("manufacturingCode", vendor.manufacturingDivisionCode())
			.addValue("manufacturingName", vendor.manufacturingDivisionName()).addValue("employees", employees)
			.addValue("callId", source.apiCallId()).addValue("locator", locator)
			.addValue("ref", records.sourceRef(source, locator, "/")).addValue("line1", vendor.address())
			.addValue("line2", vendor.addressDetail()));
		if (vendor.address() != null) {
			saveAddress(source, vendor, region, locator);
		}
		RowRecorder row = records.row(source, basisDate, locator);
		row.text(ProfileFields.COMPANY_NAME, vendor.vendor().corpName(), "/corpNm");
		row.value(ProfileFields.ESTABLISHED_DATE, SourceRecords.isoDate(SourceRecords.parseIsoDate(vendor.openingDate())),
			vendor.openingDate(), "/opbizDt");
		if (isHeadOffice(vendor)) {
			observeHeadOffice(row, vendor, region);
		} else {
			observeBranch(row, vendor, region);
		}
		// 금융위에 자료가 없는 기업의 대체값(확정은 금융위 → 나라장터 순)
		row.text(ProfileFields.REPRESENTATIVE_NAME, vendor.ceoName(), "/ceoNm");
		row.text(ProfileFields.ENGLISH_NAME, vendor.englishName(), "/engCorpNm");
		row.text(ProfileFields.HOMEPAGE_URL, vendor.vendor().homepageUrl(), "/hmpgAdrs");
		row.value(ProfileFields.BUSINESS_DIVISION,
			SourceRecords.codeName(vendor.businessDivisionCode(), vendor.businessDivisionName()),
			vendor.businessDivisionCode(), "/corpBsnsDivCd");
		row.value(ProfileFields.MANUFACTURING_DIVISION,
			SourceRecords.codeName(vendor.manufacturingDivisionCode(), vendor.manufacturingDivisionName()),
			vendor.manufacturingDivisionCode(), "/mnfctDivCd");
		Map<String, Object> employeeCount = null;
		if (employees != null && employees > 0) {
			employeeCount = new LinkedHashMap<>();
			employeeCount.put("count", employees);
			employeeCount.put("basis", "G2B_REGISTERED");
		}
		row.value(ProfileFields.EMPLOYEE_COUNT, employeeCount, vendor.employeeCount(), "/emplyeNum");
		Map<String, Object> registration = new LinkedHashMap<>();
		registration.put("registered", true);
		registration.put("registeredAt", SourceRecords.isoDate(SourceRecords.parseIsoDate(vendor.registeredAt())));
		row.value(ProfileFields.PROCUREMENT_REGISTRATION, registration, vendor.registeredAt(), "/rgstDt");
	}

	// 본사·지사 등록은 바뀔 수 있다. 확정은 출처별 최신 관측을 쓰므로, 이번 등록과 맞지 않는 쪽은 값 없음(NOT_PROVIDED)으로
	// 새로 남겨 예전 나라장터 본사 지역·지점이 새 확정본에 다시 뽑히지 않게 한다(관측은 추가 전용이라 과거 확정본은 그대로)
	private static void observeHeadOffice(RowRecorder row, VendorRecord vendor, Region region) {
		row.value(ProfileFields.HEADQUARTERS_REGION, region.sidoName() == null ? null : region.toValue(),
			vendor.regionCode(), "/rgnCd");
		row.value(ProfileFields.HEADQUARTERS_ADDRESS,
			SourceRecords.address(vendor.postalCode(), vendor.address(), vendor.addressDetail()), vendor.address(),
			"/adrs");
		row.scoped(ProfileFields.BRANCH_REGIONS, Map.of("branchKey", BRANCH_KEY), null, null, "/adrs");
	}

	// 지사로 등록한 업체의 주소는 본사가 아니라 지점이다
	private static void observeBranch(RowRecorder row, VendorRecord vendor, Region region) {
		row.value(ProfileFields.HEADQUARTERS_REGION, null, vendor.regionCode(), "/rgnCd");
		row.value(ProfileFields.HEADQUARTERS_ADDRESS, null, vendor.address(), "/adrs");
		Map<String, Object> branch = null;
		if (vendor.address() != null) {
			branch = new LinkedHashMap<>(region.toValue());
			branch.put("address", vendor.address());
			branch.put("detail", vendor.addressDetail());
		}
		row.scoped(ProfileFields.BRANCH_REGIONS, Map.of("branchKey", BRANCH_KEY), branch, vendor.address(), "/adrs");
	}

	// 본사 구분이 없거나 "본사"이면 본사 등록이다
	private static boolean isHeadOffice(VendorRecord vendor) {
		return vendor.headOfficeDivision() == null || "본사".equals(vendor.headOfficeDivision());
	}

	// 본사로 등록한 업체만 HEAD_OFFICE, 그 밖(지사 등록)은 WORKPLACE
	private void saveAddress(Source source, VendorRecord vendor, Region region, String locator) {
		boolean headOffice = isHeadOffice(vendor);
		jdbc.update("""
			INSERT INTO company_addresses (id, company_id, address_type, postal_code, region_name, is_headquarters,
			    source_type, verification_status, api_call_id, record_locator, source_ref_json, address_line1,
			    address_line2)
			VALUES (:id, :companyId, :type, :postal, :region, :headquarters, 'G2B', 'VERIFIED', :callId, :locator,
			        CAST(:ref AS jsonb), :line1, :line2)
			ON CONFLICT ON CONSTRAINT uq_company_addresses DO NOTHING
			""", new MapSqlParameterSource()
			.addValue("id", IdGenerator.newId()).addValue("companyId", source.companyId())
			.addValue("type", headOffice ? "HEAD_OFFICE" : "WORKPLACE").addValue("postal", vendor.postalCode())
			.addValue("region", region.name()).addValue("headquarters", headOffice)
			.addValue("callId", source.apiCallId()).addValue("locator", locator)
			.addValue("ref", records.sourceRef(source, locator, "/adrs")).addValue("line1", vendor.address())
			.addValue("line2", vendor.addressDetail()));
	}

	private void saveIndustries(SyncJob job, List<Recorded<Page<IndustryRecord>>> pages) {
		List<Map<String, Object>> industries = new ArrayList<>();
		for (Recorded<Page<IndustryRecord>> page : pages) {
			Source source = source(job, page.callId(), G2bVendorClient.INDUSTRY);
			for (IndustryRecord industry : page.value().items()) {
				if (industry.code() == null) {
					continue;
				}
				String locator = "/response/body/items/" + industry.index();
				LocalDate validUntil = SourceRecords.parseIsoDate(industry.validUntil());
				jdbc.update("""
					INSERT INTO company_industry_registrations (id, company_id, industry_code, industry_name,
					    registration_status_raw, is_representative, valid_until, basis_at, verification_status,
					    api_call_id, record_locator, source_ref_json)
					VALUES (:id, :companyId, :code, :name, :status, :representative, :validUntil, :basisAt, 'VERIFIED',
					        :callId, :locator, CAST(:ref AS jsonb))
					ON CONFLICT ON CONSTRAINT uq_industry_registrations DO NOTHING
					""", new MapSqlParameterSource()
					.addValue("id", IdGenerator.newId()).addValue("companyId", job.companyId())
					.addValue("code", industry.code()).addValue("name", industry.name())
					// 실측상 상태명이 대부분 비어 온다. 원천 값이 없음을 그대로 남긴다
					.addValue("status", industry.statusName() == null ? "NOT_PROVIDED" : industry.statusName())
					.addValue("representative", flag(industry.representative()))
					.addValue("validUntil", SourceRecords.date(validUntil))
					.addValue("basisAt", Timestamp.from(records.now()))
					.addValue("callId", page.callId()).addValue("locator", locator)
					.addValue("ref", records.sourceRef(source, locator, "/")));
				Map<String, Object> value = new LinkedHashMap<>();
				value.put("code", industry.code());
				value.put("name", industry.name());
				value.put("isRepresentative", flag(industry.representative()));
				value.put("validUntil", validUntil == null ? null : validUntil.toString());
				industries.add(value);
			}
		}
		Source first = source(job, pages.getFirst().callId(), G2bVendorClient.INDUSTRY);
		records.observe(Observation.verified(first, ProfileFields.INDUSTRY_CODES, industries, null, records.today(),
			"/response/body/items", "/"));
	}

	private void saveProducts(SyncJob job, List<Recorded<Page<ProductRecord>>> pages) {
		List<Map<String, Object>> products = new ArrayList<>();
		for (Recorded<Page<ProductRecord>> page : pages) {
			Source source = source(job, page.callId(), G2bVendorClient.PRODUCT);
			for (ProductRecord product : page.value().items()) {
				if (product.productNo() == null || product.productName() == null) {
					continue;
				}
				String locator = "/response/body/items/" + product.index();
				jdbc.update("""
					INSERT INTO company_supply_products (id, company_id, detail_product_no, detail_product_name,
					    is_manufacturer, is_representative, basis_at, verification_status, api_call_id, record_locator,
					    source_ref_json)
					VALUES (:id, :companyId, :no, :name, :manufacturer, :representative, :basisAt, 'VERIFIED', :callId,
					        :locator, CAST(:ref AS jsonb))
					ON CONFLICT ON CONSTRAINT uq_supply_products DO NOTHING
					""", new MapSqlParameterSource()
					.addValue("id", IdGenerator.newId()).addValue("companyId", job.companyId())
					.addValue("no", product.productNo()).addValue("name", product.productName())
					.addValue("manufacturer", flag(product.manufacturer()))
					.addValue("representative", flag(product.representative()))
					.addValue("basisAt", Timestamp.from(records.now()))
					.addValue("callId", page.callId()).addValue("locator", locator)
					.addValue("ref", records.sourceRef(source, locator, "/")));
				Map<String, Object> value = new LinkedHashMap<>();
				value.put("productNo", product.productNo());
				value.put("name", product.productName());
				value.put("isManufacturer", flag(product.manufacturer()));
				products.add(value);
			}
		}
		Source first = source(job, pages.getFirst().callId(), G2bVendorClient.PRODUCT);
		records.observe(Observation.verified(first, ProfileFields.SUPPLY_PRODUCTS, products, null, records.today(),
			"/response/body/items", "/"));
	}

	// 나라장터 일시(yyyy-MM-dd HH:mm:ss)·날짜(yyyy-MM-dd)의 날짜 부분. 비었거나 형식이 다르면 null
	private static Long number(String raw) {
		if (raw == null || !raw.matches("\\d{1,18}")) {
			return null;
		}
		return Long.parseLong(raw);
	}

	private static Boolean flag(String raw) {
		if ("Y".equals(raw)) {
			return true;
		}
		return "N".equals(raw) ? false : null;
	}
}
