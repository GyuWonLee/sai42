package a509.sai42.company.profile.collect;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import a509.sai42.collection.SourceCollector;
import a509.sai42.collection.SyncJob;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.profile.PublicDataCutoff;
import a509.sai42.company.profile.collect.SourceRecords.Observation;
import a509.sai42.company.profile.collect.SourceRecords.Source;
import a509.sai42.company.profile.collect.SourceRecords.ValueStatus;
import a509.sai42.integration.nps.NpsWorkplaceClient;
import a509.sai42.integration.nps.NpsWorkplaceClient.Page;
import a509.sai42.integration.nps.NpsWorkplaceClient.WorkplaceDetail;
import a509.sai42.integration.nps.NpsWorkplaceClient.WorkplaceRow;
import a509.sai42.integration.support.ExternalLookupException;
import a509.sai42.integration.support.RecordedLookup.Recorded;
import tools.jackson.databind.json.JsonMapper;

/**
 * 국민연금 가입 사업장 수집(NPS/WORKPLACE). 사업자번호 전체로 찾을 수 없어 대조를 통과한 사업장만 기업에 연결한다
 * (대조 정책 nps-match-v1, 2026-10-31 실호출로 확정).
 * <ol>
 *   <li>기업명(가입 시 상호, 금융위·나라장터 기업명 관측)을 정규화해 핵심 이름마다 검색한다(사업자번호 앞 6자리 함께)</li>
 *   <li>앞 6자리가 같은 행 중 최신 자료 월의 행만 본다(주소가 바뀌어도 사업장이 둘로 보이지 않게)</li>
 *   <li>가입 중이고 정규화한 이름이 같으며, 본사 시군구 코드를 알면 지역도 같은 행을 이 기업 사업장으로 본다</li>
 *   <li>정확히 1곳이면 048 후보 APPROVED + 060 사업장 + 061 월별 스냅숏 + 관측 npsSubscriberCount {month}를 남긴다.
 *       0곳이거나 여러 곳이면 최신 월 행을 048 후보(UNREVIEWED)로만 남기고 값은 만들지 않는다</li>
 * </ol>
 * 지역까지 맞으면 VERIFIED, 본사 시군구 코드를 몰라 지역을 보지 못했으면 UNVERIFIED다.
 */
@Component
public class NpsWorkplaceCollector implements SourceCollector {

	static final String DOMAIN = "WORKPLACE";
	static final String CANDIDATE_TYPE = "NPS_WORKPLACE";
	static final String MATCH_POLICY = "nps-match-v1";
	private static final String SYSTEM_REVIEWER = "system:" + MATCH_POLICY;
	static final int MAX_PAGES = 5;
	private static final DateTimeFormatter BASIC_MONTH = DateTimeFormatter.ofPattern("yyyyMM");
	private static final String ACTIVE = "1";
	private static final String NOT_WITHDRAWN = "00010101";

	private final NpsWorkplaceClient client;
	private final SourceRecords records;
	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper jsonMapper;
	private final CompanyNames companyNames;

	public NpsWorkplaceCollector(NpsWorkplaceClient client, SourceRecords records, NamedParameterJdbcTemplate jdbc,
		JsonMapper jsonMapper, CompanyNames companyNames) {
		this.client = client;
		this.records = records;
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
		this.companyNames = companyNames;
	}

	@Override
	public String sourceSystem() {
		return NpsWorkplaceClient.SOURCE;
	}

	@Override
	public String domainCode() {
		return DOMAIN;
	}

	@Override
	public Outcome collect(SyncJob job, Progress progress) {
		String bizno = SourceRecords.bizno(job);
		// 비교용 이름 → 검색어(대소문자는 원천 검색이 구분할 수 있어 원래 표기를 남긴다)
		Map<String, String> names = companyNames.of(job.companyId());
		String regionCode = headquartersRegionCode(job.companyId());
		List<Found> found = new ArrayList<>();
		boolean truncated = false;
		try {
			for (String searchName : new LinkedHashSet<>(names.values())) {
				truncated |= search(searchName, bizno, job.id(), found);
			}
		} catch (ExternalLookupException e) {
			return new Failed(NtsBusinessStatusCollector.LOOKUP_FAILED, e.getMessage(), true);
		}
		List<Found> latest = latestMonth(found, bizno);
		// 회원이 정한 결정을 이어 간다: 거절한 사업장은 자동 승인하지 않고, 다른 사업장을 승인해 뒀으면 자동 승인하지 않는다
		Map<String, Decision> decisions = memberDecisions(job.companyId());
		List<Found> matched = latest.stream()
			.filter(row -> ACTIVE.equals(row.row().joinStatusCode())
				&& names.containsKey(normalize(row.row().workplaceName()))
				&& (regionCode == null || regionMatches(regionCode, row.row().regionCode()))
				&& !Decision.rejected(decisions.get(row.row().seq())))
			.toList();
		boolean approvedElsewhere = decisions.entrySet().stream().anyMatch(entry -> entry.getValue().approved()
			&& matched.stream().noneMatch(row -> row.row().seq().equals(entry.getKey())));
		// 검색 결과를 다 받지 못했으면 유일한지 알 수 없으므로 자동 승인하지 않고 후보로만 남긴다
		if (truncated || matched.size() != 1 || approvedElsewhere) {
			Outcome result = truncated
				? SourceRecords.pageLimitExceeded("국민연금 사업장 검색 결과가 " + MAX_PAGES + "쪽을 넘었습니다.")
				: new Completed(Map.of("candidates", latest.size(), "matched", matched.size()));
			boolean stored = progress.store(() -> latest.forEach(row ->
				candidate(job.companyId(), row, null, names.keySet(), regionCode, bizno, decisions)));
			return stored ? result : new LeaseLost();
		}
		Found match = matched.getFirst();
		Recorded<Optional<WorkplaceDetail>> detail;
		try {
			detail = client.detail(match.row().seq(), bizno, job.id());
		} catch (ExternalLookupException e) {
			return new Failed(NtsBusinessStatusCollector.LOOKUP_FAILED, e.getMessage(), true);
		}
		String verification = regionCode == null ? "UNVERIFIED" : "VERIFIED";
		boolean stored = progress.store(() -> {
			UUID approved = null;
			for (Found row : latest) {
				UUID id = candidate(job.companyId(), row, row == match ? verification : null, names.keySet(),
					regionCode, bizno, decisions);
				if (row == match) {
					approved = id;
				}
			}
			save(job.companyId(), match, detail, approved, verification, bizno);
		});
		if (!stored) {
			return new LeaseLost();
		}
		return new Completed(Map.of("candidates", latest.size(), "matched", 1,
			"apiCallId", detail.callId().toString()));
	}

	// 같은 핵심 이름은 한 번만 검색한다. 쪽은 최대 MAX_PAGES까지이며, 그 뒤에도 남은 결과가 있으면 true
	private boolean search(String name, String bizno, UUID jobId, List<Found> found) {
		for (int page = 1; page <= MAX_PAGES; page++) {
			Recorded<Page> recorded = client.search(name, bizno, page, jobId);
			recorded.value().rows().forEach(row -> found.add(new Found(recorded.callId(), row)));
			if ((long) page * NpsWorkplaceClient.ROWS >= recorded.value().totalCount()) {
				return false;
			}
		}
		return true;
	}

	// 앞 6자리가 같은 행 중 최신 자료 월의 행(seq 기준 중복 제거)
	private static List<Found> latestMonth(List<Found> found, String bizno) {
		String prefix = bizno.substring(0, 6);
		List<Found> sameOwner = found.stream()
			.filter(row -> row.row().maskedRegistrationNo() != null && row.row().maskedRegistrationNo().startsWith(prefix)
				&& row.row().dataMonth() != null && row.row().seq() != null)
			.toList();
		String month = sameOwner.stream().map(row -> row.row().dataMonth()).max(String::compareTo).orElse(null);
		Map<String, Found> bySeq = new LinkedHashMap<>();
		sameOwner.stream().filter(row -> row.row().dataMonth().equals(month))
			.forEach(row -> bySeq.putIfAbsent(row.row().seq(), row));
		return List.copyOf(bySeq.values());
	}

	// 나라장터 본사 지역 관측의 시군구 코드(최신). 금융위는 이름만 주므로 코드가 없다
	private String headquartersRegionCode(UUID companyId) {
		return jdbc.queryForList("""
			SELECT value_json ->> 'sigunguCode' FROM source_observations
			WHERE company_id = :companyId AND field_code = :field AND value_status = 'PRESENT'
			  AND value_json ->> 'sigunguCode' IS NOT NULL AND %s
			ORDER BY observed_at DESC, id DESC
			LIMIT 1
			""".formatted(PublicDataCutoff.observationAfter("source_observations")), new MapSqlParameterSource("companyId", companyId)
			.addValue("field", ProfileFields.HEADQUARTERS_REGION), String.class).stream().findFirst().orElse(null);
	}

	static String normalize(String name) {
		return CompanyNames.normalize(name);
	}

	static String searchTerm(String name) {
		return CompanyNames.searchTerm(name);
	}

	/**
	 * 행정 구역 코드(시도 2 + 시군구 3) 비교. 같거나, 한쪽이 시 단위 코드(끝자리 0)이고 앞 4자리가 같으면 같은 지역이다
	 * (나라장터 41590 화성시와 국민연금 41597 화성시 동탄구처럼 일반구가 있는 시).
	 */
	static boolean regionMatches(String expected, String actual) {
		if (expected == null || actual == null || expected.length() != 5 || actual.length() != 5) {
			return false;
		}
		if (expected.equals(actual)) {
			return true;
		}
		return expected.regionMatches(0, actual, 0, 4) && (expected.endsWith("0") || actual.endsWith("0"));
	}

	/**
	 * 048 후보 1건. 대조를 통과한 유일한 사업장이면 APPROVED(시스템 검토), 그 밖에는 UNREVIEWED.
	 * <ul>
	 *   <li>그 사업장의 최신 후보와 내용(자료 월·가입 상태 등)이 같으면 새로 넣지 않고 그 후보를 쓴다(다시 받기마다 같은 후보가
	 *       늘지 않게). 확인 전 후보가 이번에 자동 승인 대상이면 승인으로만 바꾼다. 호출 원문은 api_call에 따로 남는다</li>
	 *   <li>내용이 다르면(다음 달 자료, 같은 달 가입 상태 변경 등) 새 후보(가입 확인 판정의 근거). 회원이 정한 결정(승인·거절)이
	 *       있으면 그대로 이어받는다</li>
	 * </ul>
	 *
	 * @param approvedVerification 승인한 후보의 검증 상태. 승인하지 않으면 null
	 * @param names                기업의 비교용 이름
	 * @param decisions            사업장 번호별 회원 최신 결정
	 */
	private UUID candidate(UUID companyId, Found found, String approvedVerification, Set<String> names,
		String regionCode, String bizno, Map<String, Decision> decisions) {
		WorkplaceRow row = found.row();
		boolean approved = approvedVerification != null;
		Map<String, Object> identifiers = new LinkedHashMap<>();
		identifiers.put("seq", row.seq());
		identifiers.put("maskedRegistrationNo", row.maskedRegistrationNo());
		identifiers.put("dataMonth", row.dataMonth());
		identifiers.put("regionCode", row.regionCode());
		Map<String, Object> basis = new LinkedHashMap<>();
		basis.put("policy", MATCH_POLICY);
		basis.put("registrationPrefix", row.maskedRegistrationNo() != null
			&& row.maskedRegistrationNo().startsWith(bizno.substring(0, 6)));
		basis.put("nameMatched", names.contains(normalize(row.workplaceName())));
		basis.put("active", ACTIVE.equals(row.joinStatusCode()));
		basis.put("expectedRegionCode", regionCode);
		basis.put("regionMatched", regionCode == null ? null : regionMatches(regionCode, row.regionCode()));
		String name = row.workplaceName() == null ? row.seq() : row.workplaceName();
		String identifiersJson = jsonMapper.writeValueAsString(identifiers);
		String basisJson = jsonMapper.writeValueAsString(basis);
		Optional<UUID> same = sameContentCandidate(companyId, row.seq(), name, identifiersJson, basisJson);
		if (same.isPresent()) {
			if (approved) {
				jdbc.update("""
					UPDATE company_match_candidates
					SET review_status = 'APPROVED', reviewed_by_ref = :reviewer, reviewed_at = :now, decision_reason = :reason
					WHERE id = :id AND review_status = 'UNREVIEWED'
					""", new MapSqlParameterSource().addValue("id", same.get())
					.addValue("reviewer", SYSTEM_REVIEWER).addValue("now", Timestamp.from(records.now()))
					.addValue("reason", autoReason(regionCode)));
			}
			return same.get();
		}
		Decision carried = decisions.get(row.seq());
		Source source = source(companyId, found.callId(), NpsWorkplaceClient.SEARCH);
		String locator = "/response/body/items/item/" + row.index();
		UUID id = IdGenerator.newId();
		MapSqlParameterSource params = new MapSqlParameterSource().addValue("id", id).addValue("callId", found.callId())
			.addValue("companyId", companyId).addValue("source", NpsWorkplaceClient.SOURCE)
			.addValue("type", CANDIDATE_TYPE).addValue("key", row.seq()).addValue("name", name)
			.addValue("identifiers", identifiersJson).addValue("basis", basisJson)
			.addValue("locator", locator).addValue("ref", records.sourceRef(source, locator, "/"));
		if (carried != null) {
			params.addValue("status", carried.status()).addValue("reviewer", "user")
				.addValue("reviewerId", carried.userId()).addValue("reviewedAt", Timestamp.from(carried.reviewedAt()))
				.addValue("reason", carried.reason());
		} else {
			params.addValue("status", approved ? "APPROVED" : "UNREVIEWED")
				.addValue("reviewer", approved ? SYSTEM_REVIEWER : null).addValue("reviewerId", null)
				.addValue("reviewedAt", approved ? Timestamp.from(records.now()) : null)
				.addValue("reason", approved ? autoReason(regionCode) : null);
		}
		jdbc.update("""
			INSERT INTO company_match_candidates (id, api_call_id, company_id, source_system, candidate_type,
			    candidate_business_key, candidate_name, candidate_identifiers_json, match_basis_json, review_status,
			    reviewed_by_ref, reviewed_by_user_id, reviewed_at, decision_reason, record_locator, source_ref_json)
			VALUES (:id, :callId, :companyId, :source, :type, :key, :name, CAST(:identifiers AS jsonb),
			        CAST(:basis AS jsonb), :status, :reviewer, :reviewerId, :reviewedAt, :reason, :locator,
			        CAST(:ref AS jsonb))
			ON CONFLICT ON CONSTRAINT uq_company_match_candidates DO NOTHING
			""", params);
		return jdbc.queryForObject("""
			SELECT id FROM company_match_candidates
			WHERE company_id = :companyId AND api_call_id = :callId AND record_locator = :locator
			  AND candidate_type = :type AND candidate_business_key = :key
			""", new MapSqlParameterSource().addValue("companyId", companyId).addValue("callId", found.callId())
			.addValue("locator", locator).addValue("type", CANDIDATE_TYPE).addValue("key", row.seq()), UUID.class);
	}

	private static String autoReason(String regionCode) {
		return "사업자번호 앞 6자리·상호" + (regionCode == null ? "" : "·지역") + " 일치, 유일한 가입 사업장";
	}

	// 그 사업장의 최신 후보(성공한 수집)가 이번과 내용이 같으면(이름·자료 월 등 식별 정보·대조 근거가 모두 같음) 그 후보.
	// 같은 달이라도 가입 상태 등이 바뀌었으면 새 후보다. 최신과만 비교해 예전 내용으로 돌아온 경우도 새 후보로 남긴다.
	// 가입 확인 판정과 같이 실패한 수집의 후보는 쓰지 않는다
	private Optional<UUID> sameContentCandidate(UUID companyId, String seq, String name, String identifiersJson,
		String basisJson) {
		return jdbc.queryForList("""
			WITH latest AS (
			    SELECT c.id, c.candidate_name, c.candidate_identifiers_json, c.match_basis_json
			    FROM company_match_candidates c
			    JOIN api_call a ON a.id = c.api_call_id
			    JOIN external_api_sync_jobs j ON j.id = a.external_api_sync_job_id AND j.job_status = 'SUCCEEDED'
			    WHERE c.company_id = :companyId AND c.candidate_type = :type AND c.candidate_business_key = :key
			    ORDER BY c.candidate_identifiers_json ->> 'dataMonth' DESC, j.completed_at DESC, c.id DESC
			    LIMIT 1
			)
			SELECT id FROM latest
			WHERE candidate_name = :name AND candidate_identifiers_json = CAST(:identifiers AS jsonb)
			  AND match_basis_json = CAST(:basis AS jsonb)
			""", new MapSqlParameterSource().addValue("companyId", companyId).addValue("type", CANDIDATE_TYPE)
			.addValue("key", seq).addValue("name", name).addValue("identifiers", identifiersJson)
			.addValue("basis", basisJson), UUID.class).stream().findFirst();
	}

	// 사업장 번호별 회원의 최신 결정(승인·거절). 시스템 자동 승인은 결정이 아니다
	private Map<String, Decision> memberDecisions(UUID companyId) {
		Map<String, Decision> decisions = new LinkedHashMap<>();
		jdbc.query("""
			SELECT DISTINCT ON (candidate_business_key) candidate_business_key, review_status, reviewed_by_user_id,
			       reviewed_at, decision_reason
			FROM company_match_candidates
			WHERE company_id = :companyId AND candidate_type = :type AND reviewed_by_ref = 'user'
			  AND review_status IN ('APPROVED', 'REJECTED')
			ORDER BY candidate_business_key, reviewed_at DESC, id DESC
			""", new MapSqlParameterSource().addValue("companyId", companyId).addValue("type", CANDIDATE_TYPE),
			(RowCallbackHandler) rs -> decisions.put(rs.getString("candidate_business_key"),
				new Decision(rs.getString("review_status"), rs.getObject("reviewed_by_user_id", UUID.class),
					rs.getTimestamp("reviewed_at").toInstant(), rs.getString("decision_reason"))));
		return decisions;
	}

	/**
	 * 회원이 한 사업장 결정. 다시 수집한 새 달 후보가 그대로 이어받는다.
	 */
	private record Decision(String status, UUID userId, Instant reviewedAt, String reason) {

		boolean approved() {
			return "APPROVED".equals(status);
		}

		static boolean rejected(Decision decision) {
			return decision != null && "REJECTED".equals(decision.status);
		}
	}

	private void save(UUID companyId, Found match, Recorded<Optional<WorkplaceDetail>> detail, UUID candidateId,
		String verification, String bizno) {
		WorkplaceRow row = match.row();
		Source search = source(companyId, match.callId(), NpsWorkplaceClient.SEARCH);
		String searchLocator = "/response/body/items/item/" + row.index();
		String workplaceKey = "NPS:" + bizno.substring(0, 6) + ":" + normalize(row.workplaceName());
		jdbc.update("""
			INSERT INTO company_workplaces (id, company_id, workplace_key, workplace_name, address_text, workplace_type,
			    workplace_style_code, legal_dong_sido_code, legal_dong_sigungu_code, legal_dong_eupmyeondong_code,
			    verification_status, source_refs_json)
			VALUES (:id, :companyId, :key, :name, :address, 'UNKNOWN', :style, :sido, :sigungu, :emd, :verification,
			        CAST(:refs AS jsonb))
			ON CONFLICT ON CONSTRAINT uq_company_workplaces DO NOTHING
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("companyId", companyId)
			.addValue("key", workplaceKey).addValue("name", row.workplaceName()).addValue("address", row.roadAddress())
			.addValue("style", row.styleCode()).addValue("sido", row.sidoCode()).addValue("sigungu", row.sigunguCode())
			.addValue("emd", row.eupmyeondongCode()).addValue("verification", verification)
			.addValue("refs", records.sourceRefs(search, searchLocator, "/")));
		UUID workplaceId = jdbc.queryForObject("""
			SELECT id FROM company_workplaces WHERE company_id = :companyId AND workplace_key = :key
			""", new MapSqlParameterSource().addValue("companyId", companyId).addValue("key", workplaceKey), UUID.class);
		LocalDate month = month(row.dataMonth());
		Optional<WorkplaceDetail> value = detail.value();
		Source detailSource = source(companyId, detail.callId(), NpsWorkplaceClient.DETAIL);
		String detailLocator = "/response/body/items/item/0";
		if (value.isPresent()) {
			WorkplaceDetail d = value.get();
			jdbc.update("""
				INSERT INTO company_employment_snapshots (id, company_workplace_id, company_match_candidate_id,
				    api_call_id, source_workplace_key, source_sequence, basis_month, subscriber_count,
				    monthly_notice_amount, adopted_date, withdrawn_date, workplace_style_code, legal_dong_sido_code,
				    legal_dong_sigungu_code, legal_dong_eupmyeondong_code, valid_value_name, verification_status,
				    record_locator, source_ref_json)
				VALUES (:id, :workplaceId, :candidateId, :callId, :key, :seq, :month, :count, :notice, :adopted,
				        :withdrawn, :style, :sido, :sigungu, :emd, :industry, :verification, :locator, CAST(:ref AS jsonb))
				ON CONFLICT ON CONSTRAINT uq_employment_snapshots DO NOTHING
				""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("workplaceId", workplaceId)
				.addValue("candidateId", candidateId).addValue("callId", detail.callId()).addValue("key", workplaceKey)
				.addValue("seq", row.seq()).addValue("month", SourceRecords.date(month))
				.addValue("count", number(d.subscriberCount())).addValue("notice", SourceRecords.decimal(d.monthlyNotice()))
				.addValue("adopted", SourceRecords.date(SourceRecords.basicDate(d.adoptedDate())))
				.addValue("withdrawn", NOT_WITHDRAWN.equals(d.withdrawnDate()) ? null
					: SourceRecords.date(SourceRecords.basicDate(d.withdrawnDate())))
				.addValue("style", row.styleCode()).addValue("sido", row.sidoCode()).addValue("sigungu", row.sigunguCode())
				.addValue("emd", row.eupmyeondongCode()).addValue("industry", d.industryName())
				.addValue("verification", verification).addValue("locator", detailLocator)
				.addValue("ref", records.sourceRef(detailSource, detailLocator, "/")));
		}
		Long count = value.map(d -> number(d.subscriberCount())).orElse(null);
		// 후보에 연결해 두면 그 후보를 거절했을 때 어느 월 값이든 확정에서 빠진다
		records.observe(new Observation(detailSource, ProfileFields.NPS_SUBSCRIBER_COUNT,
			Map.of("month", YearMonth.from(month).toString()), count,
			value.map(WorkplaceDetail::subscriberCount).orElse(null), null, month, verification,
			count == null ? ValueStatus.NOT_PROVIDED : ValueStatus.PRESENT, detailLocator, "/jnngpCnt"), candidateId);
	}

	/**
	 * 회원이 후보 사업장을 승인하기 전 외부 조회(트랜잭션 밖). 그 사업장 이름으로 다시 검색해 같은 사업장 번호의 최신 행을 찾고
	 * 상세(가입자 수)를 받는다. 후보에는 원래 응답(주소·지역 코드)을 남기지 않아 다시 부른다.
	 *
	 * @return 검색에서 그 사업장을 찾지 못하면 empty
	 * @throws ExternalLookupException 국민연금 호출 실패
	 */
	public Optional<Approval> prepareApproval(String workplaceName, String seq, String bizno) {
		List<Found> found = new ArrayList<>();
		search(searchTerm(workplaceName), bizno, null, found);
		Optional<Found> match = latestMonth(found, bizno).stream().filter(row -> seq.equals(row.row().seq()))
			.findFirst();
		if (match.isEmpty()) {
			return Optional.empty();
		}
		return Optional.of(new Approval(match.get(), client.detail(seq, bizno, null)));
	}

	/**
	 * 회원이 승인한 사업장을 저장한다(060 사업장, 061 스냅숏, 관측 npsSubscriberCount). 승인 트랜잭션 안에서 부른다.
	 * 회원이 확인했으므로 VERIFIED다.
	 */
	public void saveApproved(UUID companyId, Approval approval, UUID candidateId, String bizno) {
		save(companyId, approval.found, approval.detail, candidateId, "VERIFIED", bizno);
	}

	/**
	 * 승인 전 외부 조회 결과(검색 행과 상세). 승인 트랜잭션에서 {@link #saveApproved}로 넘긴다.
	 */
	public static final class Approval {

		private final Found found;
		private final Recorded<Optional<WorkplaceDetail>> detail;

		private Approval(Found found, Recorded<Optional<WorkplaceDetail>> detail) {
			this.found = found;
			this.detail = detail;
		}
	}

	private Source source(UUID companyId, UUID callId, String operation) {
		return new Source(companyId, callId, NpsWorkplaceClient.SOURCE, operation);
	}

	private static LocalDate month(String dataMonth) {
		try {
			return YearMonth.parse(dataMonth, BASIC_MONTH).atDay(1);
		} catch (DateTimeParseException e) {
			throw new IllegalStateException("국민연금 자료 월 형식이 다릅니다: " + dataMonth, e);
		}
	}

	private static Long number(String raw) {
		try {
			return raw == null ? null : Long.valueOf(raw);
		} catch (NumberFormatException e) {
			return null;
		}
	}

	/**
	 * 검색 결과 1행과 그 행을 받은 호출(041).
	 */
	private record Found(UUID callId, WorkplaceRow row) {
	}
}
