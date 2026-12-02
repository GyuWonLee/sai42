package a509.sai42.company.profile;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.collection.SyncJobService;
import a509.sai42.collection.SyncJobService.EnqueueCommand;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.idempotency.RequestHasher;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.api.CompanyProfileSnapshot;
import a509.sai42.company.api.MissingField;
import a509.sai42.company.api.MissingField.Reason;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.api.ProfileItem;
import a509.sai42.company.api.ProfileItem.ResolutionStatus;
import a509.sai42.company.api.SourceCoverage;
import a509.sai42.company.api.SourceCoverage.CollectionState;
import a509.sai42.company.profile.ProfileFinalizer.FinalizedRevision;
import a509.sai42.company.profile.collect.SourceRecords;
import a509.sai42.company.profile.collect.SourceRecords.Observation;
import a509.sai42.company.profile.collect.SourceRecords.Source;
import a509.sai42.company.profile.collect.SourceRecords.ValueStatus;
import a509.sai42.integration.support.ApiCallRecorder;
import a509.sai42.integration.support.ApiCallRequest;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 프로필 확정(ERD 051~056). 관측(049)과 수집 작업(047)을 DB에 넣고 확정한 뒤 실제 조회 서비스로 확인한다.
 */
@IntegrationTest
class ProfileFinalizerTest {

	@Autowired
	ProfileFinalizer finalizer;

	@Autowired
	DbCompanyProfileQueryService profiles;

	@Autowired
	SourceRecords records;

	@Autowired
	SyncJobService syncJobs;

	@Autowired
	ApiCallRecorder apiCallRecorder;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	CompanyRepository companies;

	@Autowired
	UserRepository users;

	@Autowired
	TransactionTemplate transactionTemplate;

	private UUID companyId;
	private Source nts;
	private Source fsc;
	private Source g2b;

	@BeforeEach
	void setUp() {
		companyId = createCompany();
		nts = source("NTS", "nts-businessman", "status");
		fsc = source("FSC", "GetCorpBasicInfoService_V2", "getCorpOutline_V2");
		g2b = source("G2B", "UsrInfoService02", "getPrcrmntCorpBasicInfo02");
	}

	// 확정이 만든 모든 근거(056)는 해시에 넣은 문자열을 그대로 갖고, 그 sha256이 근거 해시다(`analysis` 모듈 재확인).
	// 이 클래스의 경로: 공공 관측·회원 입력·특허·직원 수(같은 관측을 여러 field가 씀)
	@AfterEach
	void 근거마다_해시에_넣은_문자열이_남는다() {
		List<Map<String, Object>> evidence = jdbc.queryForList("""
			SELECT re.canonical_text, re.evidence_hash
			FROM company_profile_revision_evidence re
			JOIN company_profile_revisions r ON r.id = re.company_profile_revision_id
			WHERE r.company_id = ?
			""", companyId);
		assertThat(evidence).allSatisfy(row -> assertThat(RequestHasher.sha256((String)row.get("canonical_text")))
			.isEqualTo(row.get("evidence_hash")));
	}

	@Test
	void 출처_우선순위로_대표값을_고르고_다른_공공_값은_충돌_입력으로_남긴다() {
		observe(fsc, ProfileFields.COMPANY_NAME, "주식회사 사이");
		observe(g2b, ProfileFields.COMPANY_NAME, "(주)사이");
		observe(fsc, ProfileFields.ESTABLISHED_DATE, "2019-03-15");
		observe(g2b, ProfileFields.ESTABLISHED_DATE, "2019-03-15");
		observe(fsc, ProfileFields.HEADQUARTERS_REGION, Map.of("sidoName", "서울특별시"));
		observe(g2b, ProfileFields.HEADQUARTERS_REGION, Map.of("sidoCode", "11", "sidoName", "서울특별시"));
		observe(nts, ProfileFields.BUSINESS_STATUS, "ACTIVE");

		FinalizedRevision revision = finalizer.finalizeProfile(companyId, "TEST").getFirst();
		CompanyProfileSnapshot profile = profiles.findProfile(companyId, DataBasis.PUBLIC_ONLY, revision.revisionId())
			.orElseThrow();

		ProfileItem name = profile.item(ProfileFields.COMPANY_NAME).orElseThrow();
		assertThat(name.value()).isEqualTo("주식회사 사이");
		assertThat(name.sourceType()).isEqualTo("FSC_CORP_OUTLINE");
		assertThat(name.verificationStatus()).isEqualTo("PUBLIC_SOURCE_CONFIRMED");
		assertThat(name.resolutionStatus()).isEqualTo(ResolutionStatus.RESOLVED);
		assertThat(name.evidenceIds()).hasSize(1);
		assertThat(roles(name.itemId())).containsExactly("PRIMARY", "CONFLICTING");
		assertThat(roles(profile.item(ProfileFields.ESTABLISHED_DATE).orElseThrow().itemId()))
			.containsExactly("PRIMARY", "SUPPORTING");
		// 본사 지역은 코드를 주는 나라장터가 먼저다
		assertThat(profile.item(ProfileFields.HEADQUARTERS_REGION).orElseThrow().sourceType()).isEqualTo("G2B_VENDOR");
		assertThat(profile.item(ProfileFields.BUSINESS_STATUS).orElseThrow().value()).isEqualTo("ACTIVE");
		assertThat(profile.profileFieldsVersion()).isEqualTo(ProfileFields.VERSION);
		assertThat(profile.items()).extracting(ProfileItem::field).containsExactly(ProfileFields.COMPANY_NAME,
			ProfileFields.BUSINESS_STATUS, ProfileFields.ESTABLISHED_DATE, ProfileFields.HEADQUARTERS_REGION);
		assertThat(method(name.itemId())).isEqualTo("SOURCE_PRIORITY");
		assertThat(method(profile.item(ProfileFields.BUSINESS_STATUS).orElseThrow().itemId()))
			.isEqualTo("SINGLE_SOURCE");
	}

	@Test
	void 항목_사전_v3_기본_정보도_대표값과_값_없음_사유를_만든다() {
		job("FSC", "CORP_OUTLINE", "SUCCEEDED", null);
		job("NTS", "BUSINESS_STATUS", "SUCCEEDED", null);
		observe(fsc, ProfileFields.REPRESENTATIVE_NAME, "김대표");
		observe(fsc, ProfileFields.CORPORATE_REGISTRATION_NO, "1311110257038");
		observe(fsc, ProfileFields.HEADQUARTERS_ADDRESS, Map.of("address", "경기도 성남시 분당구 판교로 1"));
		observe(nts, ProfileFields.TAX_TYPE, Map.of("code", "01", "name", "부가가치세 일반과세자"));
		records.observe(Observation.verified(fsc, ProfileFields.HOMEPAGE_URL, null, null, null, "/items/0",
			"/enpHmpgUrl"));

		FinalizedRevision revision = finalizer.finalizeProfile(companyId, "TEST").getFirst();
		CompanyProfileSnapshot profile = profiles.findProfile(companyId, DataBasis.PUBLIC_ONLY, revision.revisionId())
			.orElseThrow();

		assertThat(profile.profileFieldsVersion()).isEqualTo("2026-11-05.v6");
		assertThat(profile.item(ProfileFields.REPRESENTATIVE_NAME).orElseThrow().sourceType())
			.isEqualTo("FSC_CORP_OUTLINE");
		assertThat(profile.item(ProfileFields.CORPORATE_REGISTRATION_NO).orElseThrow().value())
			.isEqualTo("1311110257038");
		assertThat(profile.item(ProfileFields.TAX_TYPE).orElseThrow().sourceType()).isEqualTo("NTS_BUSINESS_STATUS");
		Map<String, MissingField> missing = profile.missingFields().stream()
			.collect(java.util.stream.Collectors.toMap(MissingField::field, field -> field));
		assertThat(missing.get(ProfileFields.HOMEPAGE_URL).reason()).isEqualTo(Reason.SOURCE_NOT_PROVIDED);
		assertThat(missing.get(ProfileFields.LISTING_STATUS).reason()).isEqualTo(Reason.NO_RECORD);
		// 직접 입력 전용 재무 키는 공공 값 없음 사유를 만들지 않는다
		assertThat(missing).doesNotContainKeys(ProfileFields.OPERATING_INCOME, ProfileFields.NET_INCOME);
	}

	@Test
	void 금융위에_자료가_없으면_대표자_홈페이지는_나라장터_값을_쓴다() {
		observe(g2b, ProfileFields.REPRESENTATIVE_NAME, "김대표");
		observe(g2b, ProfileFields.HOMEPAGE_URL, "plainbit.co.kr");
		observe(fsc, ProfileFields.ENGLISH_NAME, "PLAINBIT Inc.");
		observe(g2b, ProfileFields.ENGLISH_NAME, "PLAINBIT");

		finalizer.finalizeProfile(companyId, "TEST");
		CompanyProfileSnapshot profile = profiles.findLatestProfile(companyId, DataBasis.PUBLIC_ONLY).orElseThrow();

		assertThat(profile.item(ProfileFields.REPRESENTATIVE_NAME).orElseThrow().sourceType()).isEqualTo("G2B_VENDOR");
		assertThat(profile.item(ProfileFields.HOMEPAGE_URL).orElseThrow().value()).isEqualTo("plainbit.co.kr");
		// 둘 다 있으면 금융위가 먼저다
		assertThat(profile.item(ProfileFields.ENGLISH_NAME).orElseThrow().value()).isEqualTo("PLAINBIT Inc.");
	}

	@Test
	void 출처별_최신_관측만_후보로_쓴다() {
		observe(fsc, ProfileFields.COMPANY_NAME, "옛 이름");
		jdbc.update("UPDATE source_observations SET observed_at = observed_at - interval '1 day' WHERE company_id = ?",
			companyId);
		observe(source("FSC", "GetCorpBasicInfoService_V2", "getCorpOutline_V2"), ProfileFields.COMPANY_NAME, "새 이름");

		finalizer.finalizeProfile(companyId, "TEST");

		ProfileItem name = profiles.findLatestProfile(companyId, DataBasis.PUBLIC_ONLY).orElseThrow()
			.item(ProfileFields.COMPANY_NAME).orElseThrow();
		assertThat(name.value()).isEqualTo("새 이름");
		assertThat(roles(name.itemId())).containsExactly("PRIMARY");
	}

	@Test
	void 값_없음_사유는_출처_미제공_자료_없음_수집_실패_미수집으로_나눈다() {
		job("NTS", "BUSINESS_STATUS", "SUCCEEDED", null);
		job("FSC", "CORP_OUTLINE", "SUCCEEDED", null);
		job("G2B", "VENDOR", "SUCCEEDED", null);
		job("G2B", "SANCTION", "FAILED", "LOOKUP_FAILED");
		observe(nts, ProfileFields.BUSINESS_STATUS, "ACTIVE");
		observe(fsc, ProfileFields.COMPANY_NAME, "주식회사 사이");
		records.observe(Observation.verified(fsc, ProfileFields.COMPANY_SIZE, null, "", null, "/items/0",
			"/smenpYn"));

		FinalizedRevision revision = finalizer.finalizeProfile(companyId, "TEST").getFirst();
		CompanyProfileSnapshot profile = profiles.findProfile(companyId, DataBasis.PUBLIC_ONLY, revision.revisionId())
			.orElseThrow();

		Map<String, MissingField> missing = profile.missingFields().stream()
			.collect(java.util.stream.Collectors.toMap(MissingField::field, field -> field));
		assertThat(missing.get(ProfileFields.COMPANY_SIZE))
			.isEqualTo(new MissingField(ProfileFields.COMPANY_SIZE, Reason.SOURCE_NOT_PROVIDED,
				List.of("FSC_CORP_OUTLINE")));
		assertThat(missing.get(ProfileFields.EMPLOYEE_COUNT).reason()).isEqualTo(Reason.NO_RECORD);
		assertThat(missing.get(ProfileFields.SANCTION_STATUS))
			.isEqualTo(new MissingField(ProfileFields.SANCTION_STATUS, Reason.COLLECTION_FAILED,
				List.of("G2B_SANCTION")));
		assertThat(missing.get(ProfileFields.NPS_SUBSCRIBER_COUNT).reason()).isEqualTo(Reason.NOT_COLLECTED);
		assertThat(missing).doesNotContainKeys(ProfileFields.COMPANY_NAME, ProfileFields.BUSINESS_STATUS,
			ProfileFields.ANNUAL_REVENUE);
		assertThat(profile.missingInformation()).contains(ProfileFields.COMPANY_SIZE, ProfileFields.EMPLOYEE_COUNT,
			ProfileFields.SANCTION_STATUS, ProfileFields.NPS_SUBSCRIBER_COUNT);
		assertThat(profile.item(ProfileFields.COMPANY_SIZE)).isEmpty();

		Map<String, SourceCoverage> coverage = coverage(revision);
		assertThat(coverage.get("NTS_BUSINESS_STATUS").state()).isEqualTo(CollectionState.SUCCEEDED);
		assertThat(coverage.get("NTS_BUSINESS_STATUS").collectedAt()).isNotNull();
		assertThat(coverage.get("G2B_SANCTION").state()).isEqualTo(CollectionState.FAILED);
		assertThat(coverage.get("G2B_SANCTION").reason()).isEqualTo("LOOKUP_FAILED");
		assertThat(coverage.get("NPS_WORKPLACE").state()).isEqualTo(CollectionState.NOT_COLLECTED);
		assertThat(coverage.keySet()).noneMatch(source -> source.startsWith("DART"));
	}

	@Test
	void 성공_뒤_최종_실패는_최근_시도로_남기고_진행_중이면_미수집이다() {
		UUID succeeded = job("NTS", "BUSINESS_STATUS", "SUCCEEDED", null);
		// 연달아 만들면 두 작업의 시각이 같아질 수 있다. 실패가 늦어야 최근 시도로 남으므로 성공을 1분 앞으로 둔다
		jdbc.update("""
			UPDATE external_api_sync_jobs
			SET requested_at = requested_at - interval '1 minute', started_at = started_at - interval '1 minute',
			    completed_at = completed_at - interval '1 minute'
			WHERE id = ?
			""", succeeded);
		job("NTS", "BUSINESS_STATUS", "FAILED", "LOOKUP_FAILED");
		job("FSC", "CORP_OUTLINE", "QUEUED", null);

		Map<String, SourceCoverage> coverage = coverage(finalizer.finalizeProfile(companyId, "TEST").getFirst());

		SourceCoverage nts = coverage.get("NTS_BUSINESS_STATUS");
		assertThat(nts.state()).isEqualTo(CollectionState.SUCCEEDED);
		assertThat(nts.latestAttempt().state()).isEqualTo(CollectionState.FAILED);
		assertThat(nts.latestAttempt().reason()).isEqualTo("LOOKUP_FAILED");
		assertThat(coverage.get("FSC_CORP_OUTLINE").state()).isEqualTo(CollectionState.NOT_COLLECTED);
		assertThat(coverage.get("FSC_CORP_OUTLINE").reason()).isEqualTo(ProfileFinalizer.IN_PROGRESS);
	}

	@Test
	void 기간_수집이_중간까지_받고_실패하면_받지_못한_기간을_PARTIAL로_남긴다() {
		UUID jobId = job("G2B", "AWARD", "FAILED", "LOOKUP_FAILED");
		jdbc.update("""
			UPDATE external_api_sync_jobs SET checkpoint_json = '{"schema_version":1,"periodFrom":"2023-10-01",
			    "periodTo":"2026-10-31","nextFrom":"2025-01-01"}'::jsonb WHERE id = ?
			""", jobId);

		SourceCoverage award = coverage(finalizer.finalizeProfile(companyId, "TEST").getFirst()).get("G2B_AWARD");

		assertThat(award.state()).isEqualTo(CollectionState.PARTIAL);
		assertThat(award.incompleteScopes()).containsExactly("period:2025-01-01/2026-10-31");
		assertThat(award.reason()).isEqualTo("LOOKUP_FAILED");
	}

	@Test
	void 낙찰_수집_완료는_대표_낙찰자_한계를_사유로_남기고_첫_달도_못_받았으면_FAILED다() {
		job("G2B", "AWARD", "SUCCEEDED", null);
		UUID failed = job("NTS", "BUSINESS_STATUS", "FAILED", "LOOKUP_FAILED");
		jdbc.update("""
			UPDATE external_api_sync_jobs SET checkpoint_json = '{"schema_version":1,"periodFrom":"2023-10-01",
			    "periodTo":"2026-10-31","nextFrom":"2023-10-01"}'::jsonb WHERE id = ?
			""", failed);

		Map<String, SourceCoverage> coverage = coverage(finalizer.finalizeProfile(companyId, "TEST").getFirst());

		assertThat(coverage.get("G2B_AWARD").reason()).isEqualTo(ProfileFinalizer.WINNER_ONLY);
		assertThat(coverage.get("NTS_BUSINESS_STATUS").state()).isEqualTo(CollectionState.FAILED);
	}

	@Test
	void 연결_회원이_있어야_COMPANY_SHARED를_만들고_버전_번호는_기업_전체에서_증가한다() {
		observe(fsc, ProfileFields.COMPANY_NAME, "주식회사 사이");

		List<FinalizedRevision> first = finalizer.finalizeProfile(companyId, "TEST");
		connectMember();
		List<FinalizedRevision> second = finalizer.finalizeProfile(companyId, "TEST");

		assertThat(first).extracting(FinalizedRevision::dataBasis).containsExactly(DataBasis.PUBLIC_ONLY);
		assertThat(first.getFirst().revisionNo()).isEqualTo(1);
		assertThat(second).extracting(FinalizedRevision::dataBasis)
			.containsExactly(DataBasis.PUBLIC_ONLY, DataBasis.COMPANY_SHARED);
		assertThat(second).extracting(FinalizedRevision::revisionNo).containsExactly(2L, 3L);
		// 내용이 같으면 같은 해시(버전 번호·시각은 넣지 않음), 근거 범위가 다르면 다른 해시
		assertThat(second.getFirst().profileHash()).isEqualTo(first.getFirst().profileHash());
		assertThat(second.get(1).profileHash()).isNotEqualTo(second.getFirst().profileHash());
		assertThat(profiles.findLatestProfileVersion(companyId, DataBasis.COMPANY_SHARED)).hasValue(3);
		assertThat(profiles.findLatestProfile(companyId, DataBasis.COMPANY_SHARED).orElseThrow()
			.item(ProfileFields.COMPANY_NAME).orElseThrow().value()).isEqualTo("주식회사 사이");
	}

	@Test
	void 확정한_버전은_다시_조회해도_같고_새_관측은_다음_버전에만_들어간다() {
		observe(fsc, ProfileFields.COMPANY_NAME, "주식회사 사이");
		observe(fsc, ProfileFields.ESTABLISHED_DATE, "2019-03-15");
		FinalizedRevision first = finalizer.finalizeProfile(companyId, "TEST").getFirst();
		CompanyProfileSnapshot before = profiles.findProfile(companyId, DataBasis.PUBLIC_ONLY, first.revisionId())
			.orElseThrow();

		jdbc.update("UPDATE source_observations SET observed_at = observed_at - interval '1 day' WHERE company_id = ?",
			companyId);
		observe(source("FSC", "GetCorpBasicInfoService_V2", "getCorpOutline_V2"), ProfileFields.COMPANY_NAME,
			"주식회사 사이42");
		FinalizedRevision second = finalizer.finalizeProfile(companyId, "TEST").getFirst();

		assertThat(profiles.findProfile(companyId, DataBasis.PUBLIC_ONLY, first.revisionId())).hasValue(before);
		assertThat(profiles.findLatestProfile(companyId, DataBasis.PUBLIC_ONLY).orElseThrow()
			.item(ProfileFields.COMPANY_NAME).orElseThrow().value()).isEqualTo("주식회사 사이42");
		assertThat(second.profileHash()).isNotEqualTo(first.profileHash());
		// 같은 관측의 근거(055)는 재사용하고 버전마다 056만 새로 만든다
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM company_evidence e
			JOIN source_observations o ON o.id = e.source_observation_id
			WHERE e.company_id = ? AND o.field_code = ?
			""", Long.class, companyId, ProfileFields.ESTABLISHED_DATE)).isEqualTo(1);
		assertThat(profiles.findLatestProfile(companyId, DataBasis.PUBLIC_ONLY).orElseThrow()
			.item(ProfileFields.ESTABLISHED_DATE).orElseThrow().evidenceIds())
			.doesNotContainAnyElementsOf(before.item(ProfileFields.ESTABLISHED_DATE).orElseThrow().evidenceIds());
	}

	@Test
	void 범위가_있는_관측은_범위별로_대표값을_만든다() {
		for (int year : List.of(2024, 2025)) {
			records.observe(new Observation(fsc, ProfileFields.ANNUAL_REVENUE,
				Map.of("fiscalYear", year, "consolidation", "OFS"), Map.of("amount", year * 1000L), null, "KRW",
				LocalDate.of(year, 12, 31), "VERIFIED", ValueStatus.PRESENT, "/items/" + year, "/revenue"));
		}

		finalizer.finalizeProfile(companyId, "TEST");

		CompanyProfileSnapshot profile = profiles.findLatestProfile(companyId, DataBasis.PUBLIC_ONLY).orElseThrow();
		assertThat(profile.items(ProfileFields.ANNUAL_REVENUE)).extracting(item -> item.scope().get("fiscalYear"))
			.containsExactlyInAnyOrder(2024, 2025);
		assertThat(profile.item(ProfileFields.ANNUAL_REVENUE)).isEmpty();
		// 054 scope_key는 049 scope_key와 같다(fn_scope_key)
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM company_profile_revision_values rv
			JOIN resolved_profile_values v ON v.id = rv.resolved_profile_value_id
			JOIN source_observations o ON o.company_id = v.company_id AND o.field_code = v.field_code
			     AND o.scope_key = rv.scope_key
			WHERE v.company_id = ? AND v.field_code = ?
			""", Long.class, companyId, ProfileFields.ANNUAL_REVENUE)).isEqualTo(2);
	}

	// 회원 보완값(050)

	@Test
	void 회원_입력값은_연결_회원용에만_들어가고_공공_값이_없으면_대표값이다() {
		UUID author = connectMember();
		UUID supplement = supplement(author, ProfileFields.ANNUAL_REVENUE,
			"{\"fiscalYear\": 2025, \"consolidation\": \"OFS\"}", "{\"amount\": 100000000, \"currency\": \"KRW\"}",
			null);

		finalizer.finalizeProfile(companyId, "TEST");

		assertThat(profiles.findLatestProfile(companyId, DataBasis.PUBLIC_ONLY).orElseThrow()
			.items(ProfileFields.ANNUAL_REVENUE)).isEmpty();
		ProfileItem revenue = profiles.findLatestProfile(companyId, DataBasis.COMPANY_SHARED).orElseThrow()
			.items(ProfileFields.ANNUAL_REVENUE).getFirst();
		assertThat(revenue.sourceType()).isEqualTo(ProfileSourceTypes.USER_SUPPLEMENT);
		assertThat(revenue.resolutionStatus()).isEqualTo(ResolutionStatus.RESOLVED);
		assertThat(method(revenue.itemId())).isEqualTo("USER_SUPPLEMENT");
		assertThat(revenue.evidenceIds()).hasSize(1);
		// 052·055는 관측이 아니라 보완값을 가리킨다
		assertThat(jdbc.queryForObject("""
			SELECT user_supplement_id FROM resolved_profile_value_sources
			WHERE resolved_profile_value_id = ? AND input_role = 'PRIMARY'
			""", UUID.class, revenue.itemId())).isEqualTo(supplement);
		// evidenceIds는 버전 근거(056) ID다
		assertThat(jdbc.queryForObject("""
			SELECT e.user_supplement_id FROM company_profile_revision_evidence re
			JOIN company_evidence e ON e.id = re.company_evidence_id WHERE re.id = ?
			""", UUID.class, revenue.evidenceIds().getFirst())).isEqualTo(supplement);
	}

	@Test
	void 회원_입력값이_공공_값과_같으면_공공_값이_대표이고_회원_값은_뒷받침이다() {
		UUID author = connectMember();
		observe(g2b, ProfileFields.HOMEPAGE_URL, "https://sai42.co.kr");
		supplement(author, ProfileFields.HOMEPAGE_URL, "{}", "\"https://sai42.co.kr\"", null);

		finalizer.finalizeProfile(companyId, "TEST");

		ProfileItem homepage = sharedItem(ProfileFields.HOMEPAGE_URL);
		assertThat(homepage.sourceType()).isEqualTo("G2B_VENDOR");
		assertThat(homepage.resolutionStatus()).isEqualTo(ResolutionStatus.RESOLVED);
		assertThat(roles(homepage.itemId())).containsExactly("PRIMARY", "SUPPORTING");
	}

	@Test
	void 판정_직결_항목은_회원이_다르게_입력해도_공공_값이_대표이고_충돌이다() {
		UUID author = connectMember();
		observe(fsc, ProfileFields.COMPANY_NAME, "주식회사 사이");
		supplement(author, ProfileFields.COMPANY_NAME, "{}", "\"사이42\"", latestObservation(ProfileFields.COMPANY_NAME));

		finalizer.finalizeProfile(companyId, "TEST");

		ProfileItem name = sharedItem(ProfileFields.COMPANY_NAME);
		assertThat(name.value()).isEqualTo("주식회사 사이");
		assertThat(name.resolutionStatus()).isEqualTo(ResolutionStatus.CONFLICT);
		assertThat(roles(name.itemId())).containsExactly("PRIMARY", "CONFLICTING");
		assertThat(conflictCode(name.itemId())).isEqualTo(ProfileFinalizer.PUBLIC_REQUIRED);
		// 충돌 값은 근거로 쓰지 않는다
		assertThat(name.evidenceIds()).isEmpty();
	}

	@Test
	void 회원이_확인한_다른_값은_대표값이고_그_뒤_공공_값이_바뀌면_회원_값을_유지한_채_충돌이다() {
		UUID author = connectMember();
		observe(g2b, ProfileFields.HOMEPAGE_URL, "https://old.sai42.co.kr");
		supplement(author, ProfileFields.HOMEPAGE_URL, "{}", "\"https://sai42.co.kr\"",
			latestObservation(ProfileFields.HOMEPAGE_URL));

		finalizer.finalizeProfile(companyId, "TEST");
		ProfileItem confirmed = sharedItem(ProfileFields.HOMEPAGE_URL);
		assertThat(confirmed.sourceType()).isEqualTo(ProfileSourceTypes.USER_SUPPLEMENT);
		assertThat(confirmed.resolutionStatus()).isEqualTo(ResolutionStatus.RESOLVED);
		assertThat(method(confirmed.itemId())).isEqualTo("MANUAL_REVIEW");
		assertThat(conflictCode(confirmed.itemId())).isNull();
		assertThat(roles(confirmed.itemId())).containsExactly("PRIMARY", "CONFLICTING");

		// 같은 값으로 다시 수집하면 관측 ID가 바뀌어도 확인한 상태 그대로다
		jdbc.update("UPDATE source_observations SET observed_at = observed_at - interval '1 day' WHERE company_id = ?",
			companyId);
		observe(source("G2B", "UsrInfoService02", "getPrcrmntCorpBasicInfo02"), ProfileFields.HOMEPAGE_URL,
			"https://old.sai42.co.kr");
		finalizer.finalizeProfile(companyId, "TEST");
		assertThat(sharedItem(ProfileFields.HOMEPAGE_URL).resolutionStatus()).isEqualTo(ResolutionStatus.RESOLVED);

		jdbc.update("UPDATE source_observations SET observed_at = observed_at - interval '1 day' WHERE company_id = ?",
			companyId);
		observe(source("G2B", "UsrInfoService02", "getPrcrmntCorpBasicInfo02"), ProfileFields.HOMEPAGE_URL,
			"https://new.sai42.co.kr");
		finalizer.finalizeProfile(companyId, "TEST");
		ProfileItem changed = sharedItem(ProfileFields.HOMEPAGE_URL);
		assertThat(changed.value()).isEqualTo("https://sai42.co.kr");
		assertThat(changed.resolutionStatus()).isEqualTo(ResolutionStatus.CONFLICT);
		assertThat(conflictCode(changed.itemId())).isEqualTo(ProfileFinalizer.PUBLIC_CHANGED_AFTER_CONFIRM);
		// 공개 프로필은 공공 값만
		assertThat(profiles.findLatestProfile(companyId, DataBasis.PUBLIC_ONLY).orElseThrow()
			.item(ProfileFields.HOMEPAGE_URL).orElseThrow().value()).isEqualTo("https://new.sai42.co.kr");
	}

	// 직원 수(항목 사전 v6): 회원·국민연금·나라장터 중 그 숫자가 처음 나온 날이 가장 늦은 값

	@Test
	void 직원_수는_출처별로_그_숫자가_처음_나온_날이_가장_늦은_값이다() {
		UUID author = connectMember();
		// 나라장터: 33명이 8/1에 처음. 11/1에 다른 항목만 바뀌어 변경일이 새로워져도 33명이 처음 나온 날은 8/1
		employeeObservation(33, "2026-08-01");
		employeeObservation(33, "2026-11-01");
		// 국민연금: 8·9월 자료 30명 → 30명이 처음 나온 달(8월)의 말일
		npsMonth("2026-08", 30L);
		npsMonth("2026-09", 30L);
		// 회원: 10/15에 35명
		UUID member = supplement(author, ProfileFields.EMPLOYEE_COUNT, "{}",
			"{\"basis\": \"SELF_REPORTED\", \"count\": 35}", null);
		jdbc.update("UPDATE user_supplements SET submitted_at = '2026-10-15T03:00:00Z' WHERE id = ?", member);

		finalizer.finalizeProfile(companyId, "TEST");

		ProfileItem shared = sharedItem(ProfileFields.EMPLOYEE_COUNT);
		assertThat(shared.value()).isEqualTo(Map.of("basis", "SELF_REPORTED", "count", 35));
		assertThat(shared.effectiveDate()).isEqualTo(LocalDate.of(2026, 10, 15));
		assertThat(method(shared.itemId())).isEqualTo("LATEST_OBSERVATION");
		assertThat(roles(shared.itemId())).containsExactly("PRIMARY", "CONFLICTING", "CONFLICTING");
		// 공개 프로필은 회원 값 없이 국민연금(8/31) > 나라장터(8/1)
		ProfileItem published = profiles.findLatestProfile(companyId, DataBasis.PUBLIC_ONLY).orElseThrow()
			.item(ProfileFields.EMPLOYEE_COUNT).orElseThrow();
		assertThat(published.value()).isEqualTo(Map.of("basis", "NPS_SUBSCRIBER", "count", 30));
		assertThat(published.sourceType()).isEqualTo("NPS_WORKPLACE");
		assertThat(published.effectiveDate()).isEqualTo(LocalDate.of(2026, 8, 31));

		// 국민연금 10월 자료에서 32명으로 바뀌면 바뀐 첫날(10/31)이 회원 입력(10/15)보다 늦어 국민연금
		npsMonth("2026-10", 32L);
		finalizer.finalizeProfile(companyId, "TEST");
		ProfileItem changed = sharedItem(ProfileFields.EMPLOYEE_COUNT);
		assertThat(changed.value()).isEqualTo(Map.of("basis", "NPS_SUBSCRIBER", "count", 32));
		assertThat(changed.effectiveDate()).isEqualTo(LocalDate.of(2026, 10, 31));

		// 국민연금 가장 최근 월에 값이 없으면(사업장 탈퇴 등) 국민연금은 비교에서 빠진다
		npsMonth("2026-11", null);
		finalizer.finalizeProfile(companyId, "TEST");
		assertThat(sharedItem(ProfileFields.EMPLOYEE_COUNT).value())
			.isEqualTo(Map.of("basis", "SELF_REPORTED", "count", 35));
	}

	// 나라장터 변경일은 업체 정보 아무 항목의 변경일이라, 숫자가 바뀐 것을 본 적이 있을 때만 비교에 쓴다

	@Test
	void 나라장터_첫_관측은_변경일이_늦어도_국민연금보다_뒤다() {
		employeeObservation(65, "2026-10-26");
		npsMonth("2026-09", 51L);

		finalizer.finalizeProfile(companyId, "TEST");

		ProfileItem published = profiles.findLatestProfile(companyId, DataBasis.PUBLIC_ONLY).orElseThrow()
			.item(ProfileFields.EMPLOYEE_COUNT).orElseThrow();
		assertThat(published.value()).isEqualTo(Map.of("basis", "NPS_SUBSCRIBER", "count", 51));
		assertThat(published.effectiveDate()).isEqualTo(LocalDate.of(2026, 9, 30));
		assertThat(roles(published.itemId())).containsExactly("PRIMARY", "CONFLICTING");
	}

	@Test
	void 나라장터만_있으면_첫_관측이어도_나라장터_값이다() {
		employeeObservation(65, "2026-10-26");

		finalizer.finalizeProfile(companyId, "TEST");

		ProfileItem published = profiles.findLatestProfile(companyId, DataBasis.PUBLIC_ONLY).orElseThrow()
			.item(ProfileFields.EMPLOYEE_COUNT).orElseThrow();
		assertThat(published.value()).isEqualTo(Map.of("basis", "G2B_REGISTERED", "count", 65));
		assertThat(published.effectiveDate()).isEqualTo(LocalDate.of(2026, 10, 26));
	}

	@Test
	void 나라장터_숫자가_바뀐_것을_보면_그_변경일로_비교한다() {
		employeeObservation(60, "2026-08-01");
		employeeObservation(65, "2026-10-26");
		npsMonth("2026-09", 51L);

		finalizer.finalizeProfile(companyId, "TEST");

		// 65명이 10-26에 처음 나왔다는 근거가 있어 국민연금(9/30)보다 늦다
		ProfileItem published = profiles.findLatestProfile(companyId, DataBasis.PUBLIC_ONLY).orElseThrow()
			.item(ProfileFields.EMPLOYEE_COUNT).orElseThrow();
		assertThat(published.value()).isEqualTo(Map.of("basis", "G2B_REGISTERED", "count", 65));
		assertThat(published.effectiveDate()).isEqualTo(LocalDate.of(2026, 10, 26));
	}

	@Test
	void 최신_버전이_삭제된_항목은_대표값에서_빠진다() {
		UUID author = connectMember();
		UUID item = UUID.randomUUID();
		supplementVersion(author, item, 1, "ACTIVE", "\"2019-03-15\"");
		supplementVersion(author, item, 2, "DELETED", "\"2019-03-15\"");

		finalizer.finalizeProfile(companyId, "TEST");

		assertThat(profiles.findLatestProfile(companyId, DataBasis.COMPANY_SHARED).orElseThrow()
			.item(ProfileFields.ESTABLISHED_DATE)).isEmpty();
	}

	@Test
	void 회원이_입력한_특허는_KIPRIS_수집과_관계없이_연결_회원용에_남는다() {
		UUID author = connectMember();
		supplement(author, ProfileFields.PATENTS, "{\"itemKey\": \"member-patent-1\"}",
			"{\"title\": \"회원 입력 특허\", \"applicationNo\": \"10-2020-0000001\"}", null);
		// KIPRIS 성공 수집이 있어도(특허 0건) 회원 입력 특허는 보완값 경로라 빠지지 않는다
		jdbc.update("""
			UPDATE external_api_sync_jobs SET job_status = 'CANCELLED', completed_at = now()
			WHERE job_status IN ('QUEUED', 'PROCESSING') AND company_source_connection_id IN (
			    SELECT id FROM company_source_connections WHERE company_id = ?)
			""", companyId);

		finalizer.finalizeProfile(companyId, "TEST");

		assertThat(profiles.findLatestProfile(companyId, DataBasis.COMPANY_SHARED).orElseThrow()
			.items(ProfileFields.PATENTS)).singleElement()
			.satisfies(item -> assertThat(item.sourceType()).isEqualTo(ProfileSourceTypes.USER_SUPPLEMENT));
		assertThat(profiles.findLatestProfile(companyId, DataBasis.PUBLIC_ONLY).orElseThrow()
			.items(ProfileFields.PATENTS)).isEmpty();
	}

	// fixtures

	private UUID supplement(UUID author, String field, String scopeJson, String valueJson, UUID acknowledged) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO user_supplements (id, company_id, author_user_id, field_code, value_json, scope_json,
			    supplement_type, verification_status, submitted_at, item_id, item_version, item_status,
			    conflict_acknowledged_observation_id)
			VALUES (?, ?, ?, ?, ?::jsonb, ?::jsonb, 'DIRECT_INPUT', 'UNVERIFIED', now(), ?, 1, 'ACTIVE', ?)
			""", id, companyId, author, field, valueJson, scopeJson, UUID.randomUUID(), acknowledged);
		return id;
	}

	private void supplementVersion(UUID author, UUID item, int version, String status, String valueJson) {
		jdbc.update("""
			INSERT INTO user_supplements (id, company_id, author_user_id, field_code, value_json, scope_json,
			    supplement_type, verification_status, submitted_at, item_id, item_version, item_status)
			VALUES (?, ?, ?, ?, ?::jsonb, '{}'::jsonb, 'DIRECT_INPUT', 'UNVERIFIED', now(), ?, ?, ?)
			""", IdGenerator.newId(), companyId, author, ProfileFields.ESTABLISHED_DATE, valueJson, item, version,
			status);
	}

	private UUID latestObservation(String field) {
		return jdbc.queryForObject("""
			SELECT id FROM source_observations WHERE company_id = ? AND field_code = ?
			ORDER BY observed_at DESC, id DESC LIMIT 1
			""", UUID.class, companyId, field);
	}

	private ProfileItem sharedItem(String field) {
		return profiles.findLatestProfile(companyId, DataBasis.COMPANY_SHARED).orElseThrow().item(field)
			.orElseThrow();
	}

	private String conflictCode(UUID valueId) {
		return jdbc.queryForObject("SELECT conflict_code FROM resolved_profile_values WHERE id = ?", String.class,
			valueId);
	}

	private Source source(String sourceSystem, String serviceName, String operation) {
		UUID callId = apiCallRecorder.start(ApiCallRequest.of(sourceSystem, serviceName, operation, Map.of(),
			Map.of()));
		return new Source(companyId, callId, sourceSystem, operation);
	}

	private void observe(Source source, String field, Object value) {
		records.observe(Observation.verified(source, field, value, null, LocalDate.parse("2026-10-30"), "/items/0",
			"/" + field));
	}

	// 나라장터 업체 정보 관측(호출마다 새 관측). basisDate는 업체 정보 변경일(chgDt)
	private void employeeObservation(long count, String changedAt) {
		records.observe(Observation.verified(source("G2B", "UsrInfoService02", "getPrcrmntCorpBasicInfo02"),
			ProfileFields.EMPLOYEE_COUNT, Map.of("count", count, "basis", "G2B_REGISTERED"), null,
			LocalDate.parse(changedAt), "/items/0", "/emplyeNum"));
	}

	// 국민연금 자료 월 가입자 수. count가 null이면 그 달 값 없음
	private void npsMonth(String month, Long count) {
		records.observe(new Observation(source("NPS", "NpsBplcInfoInqireServiceV2", "getDetailInfoSearchV2"),
			ProfileFields.NPS_SUBSCRIBER_COUNT, Map.of("month", month), count, null, null,
			LocalDate.parse(month + "-01"), "VERIFIED", count == null ? ValueStatus.NOT_PROVIDED : ValueStatus.PRESENT,
			"/items/0", "/jnngpCnt"));
	}

	private UUID job(String sourceSystem, String domain, String status, String errorCode) {
		UUID jobId = syncJobs.enqueue(new EnqueueCommand(companyId, sourceSystem, domain, Map.of(), Map.of(),
			"test:" + UUID.randomUUID())).jobId();
		if ("QUEUED".equals(status)) {
			return jobId;
		}
		// 등록 순서대로 끝난 것처럼 완료 시각을 등록 시각으로 둔다(확정 시각보다 앞)
		jdbc.update("""
			UPDATE external_api_sync_jobs
			SET job_status = ?, attempt_count = 1, started_at = requested_at,
			    completed_at = requested_at, error_code = ?,
			    collection_complete = (CAST(? AS text) = 'SUCCEEDED'),
			    completion_evidence_json = CASE WHEN CAST(? AS text) = 'SUCCEEDED' THEN '{"schema_version":1}'::jsonb END
			WHERE id = ?
			""", status, errorCode, status, status, jobId);
		return jobId;
	}

	private UUID connectMember() {
		UUID userId = users.save(User.signUp("member-" + UUID.randomUUID() + "@sai42.co.kr", "회원",
			"{bcrypt}not-used", Instant.now())).getId();
		jdbc.update("""
			INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, joined_at)
			VALUES (?, ?, ?, 'MEMBER', 'CONNECTED', now())
			""", IdGenerator.newId(), userId, companyId);
		return userId;
	}

	private List<String> roles(UUID valueId) {
		return jdbc.queryForList("""
			SELECT input_role FROM resolved_profile_value_sources WHERE resolved_profile_value_id = ?
			ORDER BY source_order
			""", String.class, valueId);
	}

	private String method(UUID valueId) {
		return jdbc.queryForObject("SELECT resolution_method FROM resolved_profile_values WHERE id = ?", String.class,
			valueId);
	}

	private Map<String, SourceCoverage> coverage(FinalizedRevision revision) {
		return profiles.findPerformanceSnapshot(companyId, revision.dataBasis(), revision.revisionId()).orElseThrow()
			.sourceCoverage().stream()
			.collect(java.util.stream.Collectors.toMap(SourceCoverage::source, source -> source));
	}

	private UUID createCompany() {
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		transactionTemplate.executeWithoutResult(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, "테스트"));
		return companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
	}
}
