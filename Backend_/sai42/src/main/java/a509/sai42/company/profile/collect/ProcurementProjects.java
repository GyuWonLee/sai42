package a509.sai42.company.profile.collect;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import a509.sai42.common.idempotency.RequestHasher;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.company.api.PerformanceRecord.AmountBasis;
import a509.sai42.company.api.PerformanceRecord.AmountScope;
import a509.sai42.company.api.PerformanceRecord.PartyRole;
import a509.sai42.company.api.PerformanceRecord.PerformanceType;
import a509.sai42.company.profile.collect.SourceRecords.Observation;
import a509.sai42.company.profile.collect.SourceRecords.Source;
import a509.sai42.company.profile.collect.SourceRecords.ValueStatus;
import a509.sai42.integration.procurement.award.G2bAwardClient;
import a509.sai42.integration.procurement.award.G2bAwardClient.AwardRecord;
import a509.sai42.integration.procurement.contract.G2bContractClient;
import a509.sai42.integration.procurement.contract.G2bContractClient.ContractRecord;
import a509.sai42.integration.procurement.contract.G2bContractClient.Page;
import a509.sai42.integration.procurement.contract.G2bContractClient.Party;
import a509.sai42.integration.support.RecordedLookup.Recorded;
import tools.jackson.databind.json.JsonMapper;

/**
 * 낙찰 1건과 그 공고의 계약으로 조달 수행 이력을 적재한다(ERD 066~069, 089·090, 049). 호출자 트랜잭션 안에서 쓴다.
 * 프로젝트(089)·출처(090)·수행 이력 관측 저장은 R&amp;D 과제 수집({@link NtisProjectCollector})도 함께 쓴다.
 * <ul>
 *   <li>계약 식별: 확정 계약번호(dcsnCntrctNo)의 끝 2자리를 뺀 값이 계약 1건, 끝 2자리는 변경 차수. 확정 전 행(번호 없음)은 쓰지 않는다.
 *       같은 계약은 가장 큰 차수 행을 현재 값으로 본다</li>
 *   <li>계약 전체 금액: 총계약금액이 0보다 크면 그 값, 아니면 금차 금액(공동수급은 총계약금액이 0으로 온다). 장기계속은 총차 금액</li>
 *   <li>이 기업 몫(corpList에서 사업자번호가 같은 업체): 단독이면 전체 금액(SOURCE_STATED), 지분율이 있으면 전체 × 지분율의 원 미만 버림
 *       (COMPUTED_FROM_SHARE, 원천에 기업 몫 금액이 없어 비교 대상이 없다), 지분율이 없으면 전체 금액만(TOTAL_CONTRACT)</li>
 *   <li>이 기업이 들어 있는 계약이 없으면 낙찰만으로 수행 이력을 만든다(낙찰 금액 = TOTAL_CONTRACT, 역할 모름). 다음 수집에서 계약이 생기면
 *       같은 프로젝트(공고 단위)를 계약 기준으로 바꾼다</li>
 *   <li>프로젝트마다 수행 이력 관측(procurementPerformance, 범위 {project})을 남긴다. 프로필 확정은 이 관측으로 수행 이력과 근거를 만든다</li>
 * </ul>
 */
@Component
public class ProcurementProjects {

	/** 049 수행 이력 관측의 항목 키(프로필 항목이 아니며 확정 시 수행 이력으로만 쓴다). */
	public static final String PERFORMANCE_FIELD = "procurementPerformance";
	/** 049 R&amp;D 과제 수행 이력 관측의 항목 키(NtisProjectCollector). */
	public static final String RND_FIELD = "rndPerformance";
	public static final String SOURCE_TYPE = "G2B_AWARD";
	public static final String RND_SOURCE_TYPE = "NTIS_PROJECT";
	static final String CONTRACT_SOURCE_TYPE = "G2B_CONTRACT";
	private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

	private final NamedParameterJdbcTemplate jdbc;
	private final SourceRecords records;
	private final JsonMapper jsonMapper;

	public ProcurementProjects(NamedParameterJdbcTemplate jdbc, SourceRecords records, JsonMapper jsonMapper) {
		this.jdbc = jdbc;
		this.records = records;
		this.jsonMapper = jsonMapper;
	}

	/**
	 * @param award 이 기업이 낙찰자인 091 행
	 * @param pages 그 공고의 계약 조회 결과(빈 목록이면 계약 없음)
	 */
	public void save(UUID companyId, String bizno, SavedAward award, List<Recorded<Page>> pages) {
		String projectKey = projectKey(award);
		Optional<OurContract> contract = ourContract(pages, bizno);
		if (contract.isPresent()) {
			saveContract(companyId, projectKey, award, contract.get());
		} else {
			saveAwardOnly(companyId, projectKey, award);
		}
	}

	/**
	 * 이미 계약이 있는 수행 이력을 다시 볼 때(정기 갱신의 진행 중 계약). 이 기업의 계약이 있을 때만 최신 변경 차수로 고친다.
	 * 계약이 안 나오면 아무것도 쓰지 않는다(일시적으로 빠진 응답 때문에 계약 실적이 낙찰만으로 바뀌지 않게).
	 *
	 * @return 계약을 반영했으면 true
	 */
	public boolean saveContractIfPresent(UUID companyId, String bizno, SavedAward award, List<Recorded<Page>> pages) {
		Optional<OurContract> contract = ourContract(pages, bizno);
		contract.ifPresent(found -> saveContract(companyId, projectKey(award), award, found));
		return contract.isPresent();
	}

	private static String projectKey(SavedAward award) {
		return "G2B:" + award.record().noticeNo() + "-" + nullToEmpty(award.record().noticeOrder());
	}

	// 이 기업이 업체 목록에 있는 계약(가장 큰 변경 차수 행). 여럿이면 먼저 나온 계약
	private static Optional<OurContract> ourContract(List<Recorded<Page>> pages, String bizno) {
		List<Row> rows = new ArrayList<>();
		pages.forEach(page -> page.value().items().stream()
			.filter(row -> row.decisionContractNo() != null && row.decisionContractNo().length() > 2)
			.forEach(row -> rows.add(new Row(page.callId(), row))));
		Map<String, List<Row>> byContract = rows.stream().collect(Collectors.groupingBy(row -> base(row.record()),
			LinkedHashMap::new, Collectors.toList()));
		for (List<Row> versions : byContract.values()) {
			Row latest = versions.stream().max(Comparator.comparing(row -> sequence(row.record()))).orElseThrow();
			Optional<Party> party = latest.record().parties().stream()
				.filter(candidate -> bizno.equals(candidate.businessNo())).findFirst();
			if (party.isPresent()) {
				return Optional.of(new OurContract(base(latest.record()), latest, versions, party.get()));
			}
		}
		return Optional.empty();
	}

	private void saveContract(UUID companyId, String projectKey, SavedAward award, OurContract contract) {
		ContractRecord row = contract.latest().record();
		BigDecimal total = contractTotal(row);
		PartyRole role = role(contract.party());
		BigDecimal share = shareRate(contract.party(), role);
		Share amount = share(total, role, share);
		UUID contractId = upsertContract(contract);
		contract.versions().forEach(version -> insertChange(contractId, version));
		String locator = "/response/body/items/" + row.index();
		Source source = new Source(companyId, contract.latest().callId(), G2bContractClient.SOURCE,
			G2bContractClient.OPERATION);
		UUID linkId = insertSourceLink(contractId, contract.latest(), source, locator, projectKey);
		UUID relationId = insertRelation(companyId, linkId, contract.party(), role, share, amount);
		LocalDate start = SourceRecords.parseIsoDate(row.startDate());
		LocalDate end = SourceRecords.parseIsoDate(row.totalEndDate()) != null ? SourceRecords.parseIsoDate(row.totalEndDate()) : SourceRecords.parseIsoDate(row.thisTermEndDate());
		// 기간이 뒤집힌 원천 값은 종료일을 모름으로 둔다(089 기간 CHECK)
		LocalDate safeEnd = start != null && end != null && end.isBefore(start) ? null : end;
		Project project = new Project(projectKey, PerformanceType.PROCUREMENT_CONTRACT,
			row.contractName() != null ? row.contractName() : award.record().noticeTitle(),
			row.agencyName() != null ? row.agencyName() : award.record().demandOrganizationName(),
			SourceRecords.parseIsoDate(row.concludedDate()), row.periodRaw(), start, safeEnd,
			amount.companyAmount(), total, amount.scope(), amount.basis(), CONTRACT_SOURCE_TYPE, role, share,
			contract.base());
		UUID projectId = upsertProject(companyId, project);
		jdbc.update("""
			UPDATE company_project_sources SET source_role = 'SUPPORTING'
			WHERE company_project_id = :projectId AND procurement_award_id IS NOT NULL
			""", new MapSqlParameterSource("projectId", projectId));
		insertSource(projectId, null, relationId, null, "PRIMARY", projectKey);
		insertSource(projectId, award.id(), null, null, "SUPPORTING", projectKey);
		observe(source, locator, projectId, project, SourceRecords.parseIsoDate(row.concludedDate()));
	}

	private void saveAwardOnly(UUID companyId, String projectKey, SavedAward award) {
		AwardRecord record = award.record();
		BigDecimal amount = SourceRecords.decimal(record.awardAmount());
		Project project = new Project(projectKey, PerformanceType.PROCUREMENT_AWARD,
			record.noticeTitle() != null ? record.noticeTitle() : record.noticeNo(), record.demandOrganizationName(),
			SourceRecords.parseIsoDate(record.awardDate()), null, null, null, null, amount,
			amount == null ? AmountScope.UNKNOWN : AmountScope.TOTAL_CONTRACT,
			amount == null ? AmountBasis.NONE : AmountBasis.SOURCE_STATED, SOURCE_TYPE, null, null, null);
		UUID projectId = upsertProject(companyId, project);
		insertSource(projectId, award.id(), null, null, "PRIMARY", projectKey);
		Source source = new Source(companyId, award.callId(), G2bAwardClient.SOURCE, G2bAwardClient.OPERATION);
		observe(source, "/response/body/items/" + record.index(), projectId, project, SourceRecords.parseIsoDate(record.awardDate()));
	}

	/**
	 * 계약 전체 금액. 총계약금액이 0보다 크면 그 값, 아니면 금차 금액. 둘 다 없으면 null.
	 */
	static BigDecimal contractTotal(ContractRecord row) {
		BigDecimal total = SourceRecords.decimal(row.totalAmount());
		if (total != null && total.signum() > 0) {
			return total;
		}
		return SourceRecords.decimal(row.thisTermAmount());
	}

	static PartyRole role(Party party) {
		if ("단독".equals(party.division())) {
			return PartyRole.SOLE;
		}
		return "주계약업체".equals(party.role()) ? PartyRole.JOINT_LEAD : PartyRole.JOINT_MEMBER;
	}

	// 단독인데 지분율이 비어 있으면 100%로 본다
	private static BigDecimal shareRate(Party party, PartyRole role) {
		BigDecimal share = SourceRecords.decimal(party.shareRate());
		if (share == null && role == PartyRole.SOLE) {
			return HUNDRED;
		}
		return share == null || share.signum() < 0 || share.compareTo(HUNDRED) > 0 ? null : share;
	}

	/**
	 * 이 기업 몫 금액과 그 산출 방식.
	 */
	static Share share(BigDecimal total, PartyRole role, BigDecimal share) {
		if (total == null) {
			return new Share(null, AmountScope.UNKNOWN, AmountBasis.NONE);
		}
		if (role == PartyRole.SOLE) {
			return new Share(total, AmountScope.COMPANY_SHARE, AmountBasis.SOURCE_STATED);
		}
		if (share != null) {
			return new Share(total.multiply(share).divide(HUNDRED, 0, RoundingMode.DOWN), AmountScope.COMPANY_SHARE,
				AmountBasis.COMPUTED_FROM_SHARE);
		}
		return new Share(null, AmountScope.TOTAL_CONTRACT, AmountBasis.SOURCE_STATED);
	}

	private UUID upsertContract(OurContract contract) {
		ContractRecord row = contract.latest().record();
		String key = "G2B:" + contract.base();
		Map<String, Object> identity = new LinkedHashMap<>();
		identity.put("decisionContractBase", contract.base());
		identity.put("noticeNo", row.noticeNo());
		identity.put("unifiedContractNo", row.unifiedContractNo());
		String status = sequence(row) > 0 ? "CHANGED" : "ACTIVE";
		jdbc.update("""
			INSERT INTO procurement_contracts (id, internal_contract_key, contract_name, contract_status,
			    identity_basis_json, identified_at)
			VALUES (:id, :key, :name, :status, CAST(:identity AS jsonb), :now)
			ON CONFLICT (internal_contract_key) DO UPDATE
			SET contract_name = EXCLUDED.contract_name, contract_status = EXCLUDED.contract_status,
			    updated_at = EXCLUDED.identified_at
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("key", key)
			.addValue("name", row.contractName() == null ? contract.base() : row.contractName())
			.addValue("status", status).addValue("identity", json(identity))
			.addValue("now", Timestamp.from(records.now())));
		return jdbc.queryForObject("SELECT id FROM procurement_contracts WHERE internal_contract_key = :key",
			new MapSqlParameterSource("key", key), UUID.class);
	}

	private void insertChange(UUID contractId, Row version) {
		ContractRecord row = version.record();
		Source source = new Source(null, version.callId(), G2bContractClient.SOURCE, G2bContractClient.OPERATION);
		String locator = "/response/body/items/" + row.index();
		Map<String, Object> details = new LinkedHashMap<>();
		details.put("longTermDivision", row.longTermDivision());
		details.put("period", row.periodRaw());
		details.put("jointContract", row.jointContract());
		LocalDate concluded = SourceRecords.parseIsoDate(row.concludedDate());
		jdbc.update("""
			INSERT INTO procurement_contract_changes (id, procurement_contract_id, source_change_key, change_sequence,
			    effective_at, changed_at, contract_amount, total_contract_amount, currency, change_details_json,
			    verification_status, source_refs_json)
			VALUES (:id, :contractId, :key, :sequence, :effectiveAt, :changedAt, :amount, :total, 'KRW',
			        CAST(:details AS jsonb), 'VERIFIED', CAST(:refs AS jsonb))
			ON CONFLICT ON CONSTRAINT uq_contract_changes DO NOTHING
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("contractId", contractId)
			.addValue("key", row.decisionContractNo())
			.addValue("sequence", row.decisionContractNo().substring(row.decisionContractNo().length() - 2))
			.addValue("effectiveAt", concluded == null ? null
				: Timestamp.from(concluded.atStartOfDay(SourceRecords.KST).toInstant()))
			.addValue("changedAt", dateTime(row.changedAt())).addValue("amount", SourceRecords.decimal(row.thisTermAmount()))
			.addValue("total", contractTotal(row)).addValue("details", json(details))
			.addValue("refs", records.sourceRefs(source, locator, "/")));
	}

	private UUID insertSourceLink(UUID contractId, Row latest, Source source, String locator, String projectKey) {
		ContractRecord row = latest.record();
		Map<String, Object> snapshot = new LinkedHashMap<>();
		snapshot.put("contractName", row.contractName());
		snapshot.put("totalAmount", row.totalAmount());
		snapshot.put("thisTermAmount", row.thisTermAmount());
		snapshot.put("concludedDate", row.concludedDate());
		snapshot.put("parties", row.parties());
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO procurement_contract_source_links (id, procurement_contract_id, api_call_id, number_type,
			    source_contract_no, unified_contract_no, contract_sequence, source_snapshot_json, match_status,
			    match_method, match_basis_json, observed_at, record_locator, source_ref_json)
			VALUES (:id, :contractId, :callId, 'SOURCE_CONTRACT_NO', :contractNo, :unifiedNo, :sequence,
			        CAST(:snapshot AS jsonb), 'MATCHED', 'EXACT_NUMBER', CAST(:basis AS jsonb), :now, :locator,
			        CAST(:ref AS jsonb))
			ON CONFLICT ON CONSTRAINT uq_contract_source_links DO NOTHING
			""", new MapSqlParameterSource().addValue("id", id).addValue("contractId", contractId)
			.addValue("callId", latest.callId()).addValue("contractNo", row.decisionContractNo())
			.addValue("unifiedNo", row.unifiedContractNo())
			.addValue("sequence", row.decisionContractNo().substring(row.decisionContractNo().length() - 2))
			.addValue("snapshot", json(snapshot)).addValue("basis", json(Map.of("noticeNo", row.noticeNo() == null
				? "" : row.noticeNo(), "project", projectKey)))
			.addValue("now", Timestamp.from(records.now())).addValue("locator", locator)
			.addValue("ref", records.sourceRef(source, locator, "/")));
		return jdbc.queryForObject("""
			SELECT id FROM procurement_contract_source_links
			WHERE api_call_id = :callId AND record_locator = :locator AND number_type = 'SOURCE_CONTRACT_NO'
			""", new MapSqlParameterSource().addValue("callId", latest.callId()).addValue("locator", locator),
			UUID.class);
	}

	private UUID insertRelation(UUID companyId, UUID linkId, Party party, PartyRole role, BigDecimal share,
		Share amount) {
		String partyKey = party.sequence() == null ? party.businessNo() : party.sequence();
		jdbc.update("""
			INSERT INTO company_contract_relations (id, company_id, procurement_contract_source_link_id, party_role,
			    source_party_key, share_rate, attributed_amount, currency, verification_status, match_basis_json,
			    confirmed_at)
			VALUES (:id, :companyId, :linkId, :role, :partyKey, :share, :amount, 'KRW', 'VERIFIED',
			        CAST(:basis AS jsonb), :now)
			ON CONFLICT ON CONSTRAINT uq_company_contract_relations DO NOTHING
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("companyId", companyId)
			.addValue("linkId", linkId).addValue("role", role.name()).addValue("partyKey", partyKey)
			.addValue("share", share).addValue("amount", amount.companyAmount())
			.addValue("basis", json(Map.of("businessNo", "MATCHED", "role", nullToEmpty(party.role()),
				"division", nullToEmpty(party.division()))))
			.addValue("now", Timestamp.from(records.now())));
		return jdbc.queryForObject("""
			SELECT id FROM company_contract_relations
			WHERE company_id = :companyId AND procurement_contract_source_link_id = :linkId
			  AND source_party_key = :partyKey AND party_role = :role
			""", new MapSqlParameterSource().addValue("companyId", companyId).addValue("linkId", linkId)
			.addValue("partyKey", partyKey).addValue("role", role.name()), UUID.class);
	}

	// 프로젝트는 기업·공고 단위 1건(project_hash = 공고 키의 SHA-256). 다시 수집하면 값을 최신으로 바꾼다
	UUID upsertProject(UUID companyId, Project project) {
		String hash = RequestHasher.sha256(project.key());
		LocalDate today = records.today();
		String completion = project.endDate() != null && !project.endDate().isBefore(today) ? "IN_PROGRESS" : "UNKNOWN";
		MapSqlParameterSource params = new MapSqlParameterSource().addValue("companyId", companyId)
			.addValue("hash", hash).addValue("name", project.title()).addValue("client", project.agency())
			.addValue("contractDate", date(project.contractDate())).addValue("periodRaw", project.periodRaw())
			.addValue("start", date(project.startDate())).addValue("end", date(project.endDate()))
			.addValue("amount", project.companyAmount()).addValue("total", project.totalAmount())
			.addValue("currency", project.totalAmount() == null ? null : "KRW")
			.addValue("scope", project.scope().name()).addValue("completion", completion)
			.addValue("kind", project.type() == PerformanceType.RND_PROJECT ? "RND" : "PROCUREMENT");
		List<UUID> existing = jdbc.queryForList("""
			SELECT id FROM company_projects WHERE company_id = :companyId AND project_hash = :hash
			""", params, UUID.class);
		if (!existing.isEmpty()) {
			jdbc.update("""
				UPDATE company_projects
				SET project_name = :name, client_name = :client, contract_date = :contractDate, period_raw = :periodRaw,
				    start_date = :start, end_date = :end, contract_amount = :amount, total_amount = :total,
				    currency = :currency, amount_scope = :scope, completion_status = :completion
				WHERE id = :id
				""", params.addValue("id", existing.getFirst()));
			return existing.getFirst();
		}
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_projects (id, company_id, project_name, client_name, contract_date, period_raw,
			    start_date, end_date, contract_amount, total_amount, currency, amount_scope, verification_status,
			    completion_status, project_hash, project_kind)
			VALUES (:id, :companyId, :name, :client, :contractDate, :periodRaw, :start, :end, :amount, :total,
			        :currency, :scope, 'VERIFIED', :completion, :hash, :kind)
			""", params.addValue("id", id));
		return id;
	}

	void insertSource(UUID projectId, UUID awardId, UUID relationId, UUID rndProjectId, String role,
		String projectKey) {
		jdbc.update("""
			INSERT INTO company_project_sources (id, company_project_id, procurement_award_id,
			    company_contract_relation_id, company_rnd_project_id, source_role, match_basis_json,
			    source_snapshot_json)
			VALUES (:id, :projectId, :awardId, :relationId, :rndId, :role, CAST(:basis AS jsonb), '{}'::jsonb)
			ON CONFLICT DO NOTHING
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("projectId", projectId)
			.addValue("awardId", awardId).addValue("relationId", relationId).addValue("rndId", rndProjectId)
			.addValue("role", role).addValue("basis", json(Map.of("project", projectKey))));
	}

	/**
	 * 확정 때 수행 이력·근거로 쓰는 관측. 값은 PerformanceRecord를 만들 수 있는 요약이다.
	 * R&amp;D 과제는 항목 키 {@link #RND_FIELD}, 출처 유형 NTIS_PROJECT로 남긴다.
	 */
	void observe(Source source, String locator, UUID projectId, Project project, LocalDate basisDate) {
		observe(source, locator, projectId, project, basisDate, Map.of());
	}

	/**
	 * @param extra 요약 뒤에 덧붙일 값(NTIS 연속 과제의 linkStatus·completeness·periodStatus·amountComposition)
	 */
	void observe(Source source, String locator, UUID projectId, Project project, LocalDate basisDate,
		Map<String, Object> extra) {
		boolean rnd = project.type() == PerformanceType.RND_PROJECT;
		Map<String, Object> value = new LinkedHashMap<>();
		value.put("projectId", projectId.toString());
		value.put("sourceType", rnd ? RND_SOURCE_TYPE : SOURCE_TYPE);
		value.put("type", project.type().name());
		value.put("title", project.title());
		value.put("agency", project.agency());
		value.put("startDate", project.startDate() == null ? null : project.startDate().toString());
		value.put("endDate", project.endDate() == null ? null : project.endDate().toString());
		// 실제 계약 체결일만(010 계약 기준 판정). 낙찰만 있는 실적의 낙찰일은 계약일이 아니라 넣지 않는다
		value.put("contractDate", project.type() != PerformanceType.PROCUREMENT_CONTRACT || project.contractDate() == null
			? null : project.contractDate().toString());
		value.put("amount", project.scope() == AmountScope.TOTAL_CONTRACT ? project.totalAmount()
			: project.companyAmount());
		value.put("totalAmount", project.totalAmount());
		value.put("amountScope", project.scope().name());
		value.put("amountBasis", project.basis().name());
		value.put("amountSourceType", project.basis() == AmountBasis.NONE ? null : project.amountSourceType());
		value.put("partyRole", project.role() == null ? null : project.role().name());
		value.put("shareRate", project.shareRate());
		value.put("contractNo", project.contractBase());
		// 요약 값은 덮어쓰지 않는다
		extra.forEach(value::putIfAbsent);
		records.observe(new Observation(source, rnd ? RND_FIELD : PERFORMANCE_FIELD, Map.of("project", project.key()),
			value, null, null, basisDate, "VERIFIED", ValueStatus.PRESENT, locator, "/"));
	}

	static String base(ContractRecord row) {
		String no = row.decisionContractNo();
		return no.substring(0, no.length() - 2);
	}

	static int sequence(ContractRecord row) {
		String no = row.decisionContractNo();
		try {
			return Integer.parseInt(no.substring(no.length() - 2));
		} catch (NumberFormatException e) {
			return 0;
		}
	}

	private String json(Object value) {
		return jsonMapper.writeValueAsString(value);
	}

	private static Timestamp dateTime(String raw) {
		LocalDate date = SourceRecords.parseIsoDate(raw);
		return date == null ? null : Timestamp.from(date.atStartOfDay(SourceRecords.KST).toInstant());
	}

	private static Date date(LocalDate date) {
		return date == null ? null : Date.valueOf(date);
	}

	private static String nullToEmpty(String value) {
		return value == null ? "" : value;
	}

	/**
	 * 091에 넣은 낙찰 1건.
	 */
	public record SavedAward(UUID id, UUID callId, AwardRecord record) {
	}

	private record Row(UUID callId, ContractRecord record) {
	}

	private record OurContract(String base, Row latest, List<Row> versions, Party party) {
	}

	/**
	 * @param companyAmount 기업 몫 금액(원 미만 버림). TOTAL_CONTRACT·UNKNOWN이면 null
	 */
	record Share(BigDecimal companyAmount, AmountScope scope, AmountBasis basis) {
	}

	record Project(String key, PerformanceType type, String title, String agency, LocalDate contractDate,
						   String periodRaw, LocalDate startDate, LocalDate endDate, BigDecimal companyAmount,
						   BigDecimal totalAmount, AmountScope scope, AmountBasis basis, String amountSourceType,
						   PartyRole role, BigDecimal shareRate, String contractBase) {
	}
}
