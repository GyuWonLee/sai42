package a509.sai42.company.profile.collect;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import a509.sai42.common.idempotency.RequestHasher;
import a509.sai42.collection.SourceCollector;
import a509.sai42.collection.SyncJob;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.company.api.PerformanceRecord.AgencyKind;
import a509.sai42.company.api.PerformanceRecord.AmountBasis;
import a509.sai42.company.api.PerformanceRecord.AmountComposition;
import a509.sai42.company.api.PerformanceRecord.AmountLine;
import a509.sai42.company.api.PerformanceRecord.AmountScope;
import a509.sai42.company.api.PerformanceRecord.PerformanceType;
import a509.sai42.company.api.PerformanceRecord.ResearchDetails;
import a509.sai42.company.profile.collect.NtisSeries.Group;
import a509.sai42.company.profile.collect.NtisSeries.Row;
import a509.sai42.company.profile.collect.ProcurementProjects.Project;
import a509.sai42.company.profile.collect.SourceRecords.Observation;
import a509.sai42.company.profile.collect.SourceRecords.Source;
import a509.sai42.company.profile.collect.SourceRecords.ValueStatus;
import a509.sai42.integration.ntis.NtisProjectClient;
import a509.sai42.integration.ntis.NtisProjectClient.Page;
import a509.sai42.integration.ntis.NtisProjectClient.ProjectRecord;
import a509.sai42.integration.support.ExternalLookupException;
import a509.sai42.integration.support.RecordedLookup.Recorded;
import tools.jackson.databind.json.JsonMapper;

/**
 * NTIS 국가R&amp;D 과제 수집(NTIS/PROJECT). NTIS 키가 있을 때만 켜진다(없으면 출처 SKIPPED·수집 상태 SOURCE_DISABLED).
 * <ul>
 *   <li>사업자번호로 모든 쪽을 받고, CorporateRegistrationNumber가 이 기업 번호와 같은 행만 쓴다. 쪽 상한을 넘으면 받은 것은
 *       저장하되 작업은 FAILED(PAGE_LIMIT_EXCEEDED)다. 그래서 SUCCEEDED는 검색 결과 전체를 받은 수집이다</li>
 *   <li>기준년도 행을 연속 과제로 묶는다({@link NtisSeries}). 총 기간(없으면 당해 기간) 종료일이 최근 3년 안이거나 모르는 행이
 *       하나라도 있는 묶음만 넣는다(조달 실적과 같은 기준)</li>
 *   <li>행마다 093 원천 과제 → 070 기업 과제(VERIFIED, 역할 RESEARCH_AGENCY) → 049 연도 행 관측({@value #YEAR_FIELD},
 *       근거용). 묶음마다 089 프로젝트(RND) 1건, 090 출처는 행마다, 049 수행 이력 관측(rndPerformance) 1건</li>
 *   <li>금액은 연도별 TotalFunds(원) 합계(SUM_OF_YEARLY_AMOUNTS, 과제 전체 연구비라 TOTAL_CONTRACT). 보류 사유가 있으면 금액 없음</li>
 *   <li>089 내부 ID는 묶음 키로 고정한다. 이전 수집의 묶음 과제와 과제번호가 겹치면 그 과제를 다시 쓰고, 둘 이상과 겹치면
 *       CONFLICT로 금액을 보류한다. 예전 연도별 키(NTIS:번호-연도) 과제는 다시 쓰지 않는다(확정은 가장 최근 성공 수집만 쓴다)</li>
 * </ul>
 * 과제 분류(094)·연계 과제(095)는 쓰는 곳이 없어 저장하지 않는다.
 */
@Component
@ConditionalOnExpression("!'${sai42.external-api.ntis-api-key:}'.isBlank()")
public class NtisProjectCollector implements SourceCollector {

	static final String DOMAIN = "PROJECT";
	static final String COMPANY_ROLE = "RESEARCH_AGENCY";
	/** 연도 행 관측의 항목 코드(프로필 항목이 아니다). 확정 때 금액 구성 행의 근거가 된다. */
	public static final String YEAR_FIELD = "rndProjectYear";
	static final int YEARS = 3;
	static final int MAX_PAGES = 20;
	// NTIS가 약 200자에서 자른 글 끝에 붙이는 표시
	private static final String ELLIPSIS = "...";

	private final NtisProjectClient client;
	private final ProcurementProjects projects;
	private final SourceRecords records;
	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper jsonMapper;
	private final NtisSeriesKeyRepository seriesKeys;

	public NtisProjectCollector(NtisProjectClient client, ProcurementProjects projects, SourceRecords records,
		NamedParameterJdbcTemplate jdbc, JsonMapper jsonMapper, NtisSeriesKeyRepository seriesKeys) {
		this.client = client;
		this.projects = projects;
		this.records = records;
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
		this.seriesKeys = seriesKeys;
	}

	@Override
	public String sourceSystem() {
		return NtisProjectClient.SOURCE;
	}

	@Override
	public String domainCode() {
		return DOMAIN;
	}

	@Override
	public Outcome collect(SyncJob job, Progress progress) {
		String bizno = SourceRecords.bizno(job);
		List<Recorded<Page>> pages = new ArrayList<>();
		try {
			Recorded<Page> page = client.collect(bizno, 1, job.id());
			pages.add(page);
			while (page.value().hasNext() && pages.size() < MAX_PAGES) {
				page = client.collect(bizno, page.value().nextStart(), job.id());
				pages.add(page);
			}
		} catch (ExternalLookupException e) {
			return new Failed(NtsBusinessStatusCollector.LOOKUP_FAILED, e.getMessage(), true);
		}
		long total = pages.getFirst().value().totalCount();
		boolean truncated = pages.getLast().value().hasNext();
		List<Row> rows = new ArrayList<>();
		pages.forEach(page -> page.value().items().stream().filter(record -> matches(record, bizno))
			.forEach(record -> rows.add(Row.of(page.callId(), record))));
		LocalDate today = records.today();
		LocalDate since = today.minusYears(YEARS);
		// 총 기간(없으면 당해 기간) 종료일이 기준일 이후거나 모르는 행이 하나라도 있는 묶음
		List<Group> groups = NtisSeries.group(rows, today).stream()
			.filter(group -> group.rows().stream()
				.anyMatch(row -> row.totalEnd() == null || !row.totalEnd().isBefore(since))).toList();
		return progress.storeResult(() -> {
			Map<String, Set<String>> previousKeys = seriesKeys.findKeysByNumber(job.companyId(),
				groups.stream().flatMap(group -> group.linkedNumbers().stream()).toList());
			reconcile(groups, previousKeys).forEach(group -> save(job.companyId(), group));
			return groups.size();
		}).<Outcome>map(saved -> truncated
			? SourceRecords.pageLimitExceeded("NTIS 과제 " + total + "건 중 " + MAX_PAGES + "쪽까지만 받았습니다.")
			: new Completed(Map.of("received", total, "projects", saved)))
			.orElseGet(LeaseLost::new);
	}

	// 이 기업 번호와 같고 과제번호·연도가 있는 행
	static boolean matches(ProjectRecord record, String bizno) {
		return record.businessRegistrationNo() != null && bizno.equals(SourceRecords.digits(record.businessRegistrationNo()))
			&& record.projectNumber() != null && year(record.projectYear()) != null;
	}

	private void save(UUID companyId, Group group) {
		Instant now = records.now();
		List<UUID> rndIds = new ArrayList<>();
		List<AmountLine> lines = new ArrayList<>();
		for (Row row : group.rows()) {
			rndIds.add(saveRow(companyId, row));
			Long amount = row.amount();
			lines.add(new AmountLine(row.number(), row.year(), row.start(), validEnd(row.start(), row.end()), amount,
				amount == null ? null : "KRW", amount == null ? null : "WON", now, null));
		}
		Row latest = group.latest();
		boolean summed = !group.held() && group.amount() != null;
		ProjectRecord record = latest.record();
		AgencyKind agencyKind = record.orderAgency() != null ? AgencyKind.ORDER_AGENCY
			: record.manageAgency() != null ? AgencyKind.MANAGING_AGENCY
			: record.ministry() != null ? AgencyKind.MINISTRY : null;
		String agency = agencyKind == null ? null : switch (agencyKind) {
			case ORDER_AGENCY -> record.orderAgency();
			case MANAGING_AGENCY -> record.manageAgency();
			case MINISTRY -> record.ministry();
		};
		Project project = new Project(group.key(), PerformanceType.RND_PROJECT,
			record.titleKorean() != null ? record.titleKorean() : record.projectNumber(), agency, null, null,
			group.totalStart(), validEnd(group.totalStart(), group.totalEnd()), null,
			summed ? BigDecimal.valueOf(group.amount()) : null,
			summed ? AmountScope.TOTAL_CONTRACT : AmountScope.UNKNOWN,
			summed ? AmountBasis.SUM_OF_YEARLY_AMOUNTS : AmountBasis.NONE, ProcurementProjects.RND_SOURCE_TYPE, null,
			null, null);
		UUID projectId = projects.upsertProject(companyId, project);
		rndIds.forEach(rndId -> projects.insertSource(projectId, null, null, rndId, "PRIMARY", group.key()));
		Map<String, Object> extra = new LinkedHashMap<>();
		extra.put("seriesPolicy", NtisSeries.POLICY);
		extra.put("linkStatus", group.linkStatus().name());
		extra.put("periodStatus", group.periodStatus().name());
		// 과업 적합도 실적 설명용(묶음의 최신 연도 행 값). 기관 종류는 기관 이름을 고른 칸
		ResearchDetails research = research(record);
		if (research != null) {
			extra.put("research", research);
		}
		if (agencyKind != null) {
			extra.put("agencyKind", agencyKind.name());
		}
		extra.put("amountComposition", new AmountComposition(group.linkedNumbers(), lines, group.missingNumbers(),
			group.completeness(), now, group.holdReasons()));
		projects.observe(new Source(companyId, latest.callId(), NtisProjectClient.SOURCE, NtisProjectClient.OPERATION),
			locator(latest.record()), projectId, project, group.totalStart(), extra);
	}

	/**
	 * 이번 수집의 묶음을 이전 수집의 묶음 과제와 맞춘다. 예전 연도별 키(NTIS:번호-연도)는 대상이 아니다.
	 * <ul>
	 *   <li>겹치는 이전 묶음이 하나이고 이번 수집에서 그 묶음과 겹치는 묶음도 하나뿐이면 그 키를 다시 쓴다(최소 번호가 바뀌어도 같은 내부 ID)</li>
	 *   <li>이전 묶음 여럿과 겹치면(합쳐짐) CONFLICT</li>
	 *   <li>이전 묶음 하나를 이번 수집의 묶음 여럿이 나눠 가지면(나뉨) 그 묶음 모두 CONFLICT. 같은 키를 다시 쓰면 한 과제만 남는다</li>
	 * </ul>
	 * CONFLICT 묶음은 이전 ID를 다시 쓰지 않고 자기 키로 새 ID를 받으며 금액을 보류한다.
	 */
	static List<Group> reconcile(List<Group> groups, Map<String, Set<String>> previousKeys) {
		List<Set<String>> overlaps = groups.stream().map(group -> {
			Set<String> keys = new HashSet<>();
			group.linkedNumbers().forEach(number -> keys.addAll(previousKeys.getOrDefault(number, Set.of())));
			return keys;
		}).toList();
		Map<String, Integer> claims = new HashMap<>();
		overlaps.forEach(keys -> keys.forEach(key -> claims.merge(key, 1, Integer::sum)));
		List<Group> reconciled = new ArrayList<>();
		for (int index = 0; index < groups.size(); index++) {
			Group group = groups.get(index);
			Set<String> keys = overlaps.get(index);
			String only = keys.size() == 1 ? keys.iterator().next() : null;
			if (keys.isEmpty()) {
				reconciled.add(group);
			} else if (only != null && claims.get(only) == 1) {
				reconciled.add(group.withKey(only));
			} else {
				reconciled.add(group.asConflict());
			}
		}
		return reconciled;
	}

	// 행 1건: 093 원천 과제, 070 기업 과제, 049 연도 행 관측
	private UUID saveRow(UUID companyId, Row row) {
		ProjectRecord record = row.record();
		UUID callId = row.callId();
		String locator = locator(record);
		Source source = new Source(companyId, callId, NtisProjectClient.SOURCE, NtisProjectClient.OPERATION);
		int year = row.year();
		LocalDate start = row.start();
		LocalDate end = validEnd(start, row.end());
		// 093·070에는 원천 총 기간 그대로(당해 기간으로 채우지 않음)
		LocalDate totalStart = date(record.totalStart());
		LocalDate totalEnd = validEnd(totalStart, date(record.totalEnd()));
		Map<String, Object> funds = new LinkedHashMap<>();
		funds.put("government", record.governmentFunds());
		funds.put("sbusiness", record.sbusinessFunds());
		funds.put("total", record.totalFunds());
		// 원천 행 키(연도별). 묶음 키(NtisSeries.KEY_PREFIX + 최소 번호)와 다르다
		String key = "NTIS:" + record.projectNumber() + "-" + year;
		UUID recordId = jdbc.queryForObject("""
			INSERT INTO ntis_project_records (id, api_call_id, project_number, project_year, secret_project_raw,
			    title_korean, title_english, manager_name, order_agency_name, research_agency_name, manage_agency_name,
			    ministry_name, perform_agent, business_registration_no, start_date, end_date, total_start_date,
			    total_end_date, funds_raw_json, currency, observation_version, observed_at, source_business_key,
			    record_locator, source_field_path, record_hash, goal_full, abstract_full, effect_full, keywords_json)
			VALUES (:id, :callId, :number, :year, :secret, :titleKorean, :titleEnglish, :manager, :orderAgency,
			        :researchAgency, :manageAgency, :ministry, :performAgent, :bizno, :start, :end, :totalStart,
			        :totalEnd, CAST(:funds AS jsonb), 'KRW', 1, :now, :key, :locator, '/', :hash, :goal, :abstractText,
			        :effect, CAST(:keywords AS jsonb))
			RETURNING id
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("callId", callId)
			.addValue("number", record.projectNumber()).addValue("year", year)
			.addValue("secret", record.secretProject()).addValue("titleKorean", record.titleKorean())
			.addValue("titleEnglish", record.titleEnglish()).addValue("manager", record.managerName())
			.addValue("orderAgency", record.orderAgency()).addValue("researchAgency", record.researchAgency())
			.addValue("manageAgency", record.manageAgency()).addValue("ministry", record.ministry())
			.addValue("performAgent", record.performAgent())
			.addValue("bizno", SourceRecords.digits(record.businessRegistrationNo())).addValue("start", sqlDate(start))
			.addValue("end", sqlDate(end)).addValue("totalStart", sqlDate(totalStart))
			.addValue("totalEnd", sqlDate(totalEnd)).addValue("funds", jsonMapper.writeValueAsString(funds))
			.addValue("now", Timestamp.from(records.now())).addValue("key", key).addValue("locator", locator)
			.addValue("hash", RequestHasher.sha256(jsonMapper.writeValueAsString(record)))
			.addValue("goal", record.goal()).addValue("abstractText", record.abstractText())
			.addValue("effect", record.effect()).addValue("keywords", keywordsJson(record)), UUID.class);
		LocalDate projectEnd = totalEnd != null ? totalEnd : end;
		String completion = projectEnd != null && !projectEnd.isBefore(records.today()) ? "IN_PROGRESS" : "UNKNOWN";
		UUID rndId = jdbc.queryForObject("""
			INSERT INTO company_rnd_projects (id, company_id, ntis_project_record_id, project_number, project_year,
			    company_role, project_title, verification_status, match_basis_json, start_date, end_date,
			    total_start_date, total_end_date, currency, completion_status, source_refs_json, observation_version)
			VALUES (:id, :companyId, :recordId, :number, :year, :role, :title, 'VERIFIED', CAST(:basis AS jsonb),
			        :start, :end, :totalStart, :totalEnd, 'KRW', :completion, CAST(:refs AS jsonb), 1)
			RETURNING id
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("companyId", companyId)
			.addValue("recordId", recordId).addValue("number", record.projectNumber()).addValue("year", year)
			.addValue("role", COMPANY_ROLE).addValue("title", record.titleKorean())
			.addValue("basis", jsonMapper.writeValueAsString(Map.of("businessNo", "MATCHED")))
			.addValue("start", sqlDate(start)).addValue("end", sqlDate(end))
			.addValue("totalStart", sqlDate(totalStart)).addValue("totalEnd", sqlDate(totalEnd))
			.addValue("completion", completion).addValue("refs", records.sourceRefs(source, locator, "/")),
			UUID.class);
		Map<String, Object> value = new LinkedHashMap<>();
		value.put("projectNumber", record.projectNumber());
		value.put("projectYear", year);
		value.put("periodStart", start == null ? null : start.toString());
		value.put("periodEnd", end == null ? null : end.toString());
		value.put("amount", row.amount());
		value.put("amountRaw", record.totalFunds());
		value.put("unit", "WON");
		records.observe(new Observation(source, YEAR_FIELD, Map.of("projectNumber", record.projectNumber()), value,
			null, null, start, "VERIFIED", ValueStatus.PRESENT, locator, "/"));
		return rndId;
	}

	/**
	 * 093 원천 값으로 만든 연구 정보. 끝의 잘림 표시("...")는 떼고 잘렸는지를 따로 둔다. 목표·요약·키워드가 모두 없으면 null.
	 */
	static ResearchDetails research(ProjectRecord record) {
		String goal = withoutEllipsis(record.goal());
		String summary = withoutEllipsis(record.abstractText());
		List<String> keywords = new ArrayList<>(keywords(record.keywordsKorean()));
		keywords.addAll(keywords(record.keywordsEnglish()));
		if (goal == null && summary == null && keywords.isEmpty()) {
			return null;
		}
		return new ResearchDetails(goal, truncated(record.goal()), summary, truncated(record.abstractText()), keywords);
	}

	private static boolean truncated(String text) {
		return text != null && (text.endsWith(ELLIPSIS) || text.endsWith("\u2026"));
	}

	private static String withoutEllipsis(String text) {
		if (text == null) {
			return null;
		}
		String body = text.endsWith(ELLIPSIS) ? text.substring(0, text.length() - ELLIPSIS.length())
			: text.endsWith("\u2026") ? text.substring(0, text.length() - 1) : text;
		body = body.strip();
		return body.isEmpty() ? null : body;
	}

	private static List<String> keywords(String raw) {
		return raw == null ? List.of() : Arrays.stream(raw.split(",")).map(String::strip)
			.filter(keyword -> !keyword.isEmpty()).toList();
	}

	// 093 keywords_json(원천 쉼표 구분 문자열 그대로). 둘 다 없으면 null
	private String keywordsJson(ProjectRecord record) {
		if (record.keywordsKorean() == null && record.keywordsEnglish() == null) {
			return null;
		}
		Map<String, Object> keywords = new LinkedHashMap<>();
		keywords.put("schema_version", 1);
		keywords.put("collection_state", "SUCCEEDED");
		keywords.put("korean", record.keywordsKorean());
		keywords.put("english", record.keywordsEnglish());
		return jsonMapper.writeValueAsString(keywords);
	}

	private static String locator(ProjectRecord record) {
		return "/RESULTSET/HIT/" + record.index();
	}

	// 기간이 뒤집힌 원천 값은 종료일을 모름으로 둔다(070·089 기간 CHECK)
	private static LocalDate validEnd(LocalDate start, LocalDate end) {
		return start != null && end != null && end.isBefore(start) ? null : end;
	}

	/**
	 * 당해 기간은 yyyyMMdd, 총 연구기간은 "2014-07-01 00:00:00.0"처럼 시각이 붙어 온다(2026-11-02 실호출). yyyy.MM.dd도 받는다.
	 */
	static LocalDate date(String raw) {
		if (raw == null) {
			return null;
		}
		LocalDate basic = SourceRecords.basicDate(raw);
		return basic != null ? basic : SourceRecords.parseIsoDate(raw.strip().replace('.', '-'));
	}

	static Integer year(String raw) {
		try {
			int year = raw == null ? 0 : Integer.parseInt(raw.strip());
			return year >= 1900 && year <= 2200 ? year : null;
		} catch (NumberFormatException e) {
			return null;
		}
	}

	private static Date sqlDate(LocalDate date) {
		return date == null ? null : Date.valueOf(date);
	}

}
