package a509.sai42.company.profile.collect;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import a509.sai42.collection.SyncJobService;
import a509.sai42.collection.SyncJobService.EnqueueCommand;
import a509.sai42.collection.SyncJobWorker;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.api.EvidenceAvailability;
import a509.sai42.company.api.PerformanceRecord;
import a509.sai42.integration.ntis.NtisProjectClient.ProjectRecord;
import a509.sai42.company.api.PerformanceRecord.ResearchDetails;
import a509.sai42.company.api.PerformanceRecord.AgencyKind;
import a509.sai42.company.api.PerformanceRecord.AmountBasis;
import a509.sai42.company.api.PerformanceRecord.AmountComposition;
import a509.sai42.company.api.PerformanceRecord.AmountLine;
import a509.sai42.company.api.PerformanceRecord.AmountScope;
import a509.sai42.company.api.PerformanceRecord.Completeness;
import a509.sai42.company.api.PerformanceRecord.HoldReason;
import a509.sai42.company.api.PerformanceRecord.LinkStatus;
import a509.sai42.company.api.PerformanceRecord.PerformanceType;
import a509.sai42.company.api.PerformanceRecord.PeriodStatus;
import a509.sai42.company.api.SourceCoverage;
import a509.sai42.company.api.SourceCoverage.CollectionState;
import a509.sai42.company.profile.DbCompanyProfileQueryService;
import a509.sai42.company.profile.ProfileFinalizer;
import a509.sai42.company.profile.ProfileFinalizer.FinalizedRevision;
import a509.sai42.integration.ntis.NtisProjectClient;
import a509.sai42.integration.support.ExternalLookupConfig.LookupRestClientFactory;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * NTIS 국가R&D 과제 수집. NTIS 키가 있어야 수집기가 켜지므로 이 클래스만 키를 넣는다.
 * 응답 XML은 실호출에서 확인한 태그 구조로 만들었다(연결 정보 PrePjtId·SeriesProject는 2026-11-04 실호출 형식).
 */
@IntegrationTest
@TestPropertySource(properties = "sai42.external-api.ntis-api-key=test-ntis-key")
class NtisProjectCollectorTest {

	private static final String NTIS_URL = "https://www.ntis.go.kr/rndopen/openApi/public_project";
	private static final RestClient.Builder BUILDER = RestClient.builder();
	private static final MockRestServiceServer SERVER =
		MockRestServiceServer.bindTo(BUILDER).ignoreExpectOrder(true).build();

	@TestConfiguration
	static class MockHttp {

		@Bean
		@Primary
		LookupRestClientFactory mockLookupRestClientFactory() {
			return LookupRestClientFactory.using(BUILDER);
		}
	}

	@Autowired
	SyncJobService jobs;

	@Autowired
	SyncJobWorker worker;

	@Autowired
	CompanyRepository companies;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate transactionTemplate;

	@Autowired
	ProfileFinalizer finalizer;

	@Autowired
	DbCompanyProfileQueryService profiles;

	@Autowired
	UserRepository users;

	private UUID companyId;
	private String brn;

	@BeforeEach
	void setUp() {
		SERVER.reset();
		// 요청·시작 시각은 앱 시계라 DB now()보다 조금 앞설 수 있다
		jdbc.update("UPDATE external_api_sync_jobs SET job_status = 'CANCELLED', "
			+ "completed_at = GREATEST(now(), requested_at, started_at), "
			+ "lease_owner = NULL, lease_token = NULL, lease_expires_at = NULL "
			+ "WHERE job_type = 'COMPANY' AND job_status IN ('QUEUED', 'PROCESSING')");
		brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		transactionTemplate.executeWithoutResult(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, "테스트"));
		companyId = companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
	}

	@Test
	void 연속_과제_연도_행을_한_건으로_묶고_연구비를_연도별로_합산한다() {
		// 끝난 2개 연도 과제 + 다른 기관 과제 + 최근 3년 밖 과제. 총 연구기간은 실제 응답처럼 시각이 붙은 형식
		ntis(response(series("1711000001", "1711000002", "300000000", "200000000"),
			hit("1711000009", "2025", "다른 기관 과제", "111-11-11111", "20250101", "20251231", null, null, "1"),
			hit("1711000003", "2019", "오래된 과제", hyphenated(brn), "2019-01-01", "2020-12-31", null, null,
				"50000000")));
		UUID jobId = enqueue();

		worker.runOnce();

		assertThat(jdbc.queryForObject("SELECT job_status FROM external_api_sync_jobs WHERE id = ?", String.class,
			jobId)).isEqualTo("SUCCEEDED");
		// 행마다 093·070, 묶음은 089 1건과 행마다 090 출처
		assertThat(jdbc.queryForList("SELECT project_number FROM company_rnd_projects WHERE company_id = ?",
			String.class, companyId)).containsExactlyInAnyOrder("1711000001", "1711000002");
		Map<String, Object> rnd = jdbc.queryForMap("""
			SELECT * FROM company_rnd_projects WHERE company_id = ? AND project_number = '1711000001'
			""", companyId);
		assertThat(rnd).containsEntry("project_year", 2024).containsEntry("company_role", "RESEARCH_AGENCY")
			.containsEntry("verification_status", "VERIFIED")
			.containsEntry("total_start_date", java.sql.Date.valueOf("2024-04-01"))
			.containsEntry("total_end_date", java.sql.Date.valueOf("2025-12-31"));
		assertThat(jdbc.queryForMap("SELECT * FROM ntis_project_records WHERE id = ?", rnd.get("ntis_project_record_id")))
			.containsEntry("business_registration_no", brn).containsEntry("research_agency_name", "주식회사 사이42")
			.containsEntry("order_agency_name", "정보통신기획평가원");
		Map<String, Object> project = jdbc.queryForMap("SELECT * FROM company_projects WHERE company_id = ?",
			companyId);
		assertThat(project).containsEntry("project_kind", "RND").containsEntry("amount_scope", "TOTAL_CONTRACT");
		assertThat((BigDecimal) project.get("total_amount")).isEqualByComparingTo("500000000");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM company_project_sources WHERE company_project_id = ?",
			Long.class, project.get("id"))).isEqualTo(2);

		finalizer.finalizeProfile(companyId, "TEST");
		List<PerformanceRecord> records = profiles.findPerformanceRecords(companyId, DataBasis.PUBLIC_ONLY);
		assertThat(records).hasSize(1);
		PerformanceRecord performance = records.getFirst();
		assertThat(performance.recordId()).isEqualTo(project.get("id"));
		assertThat(performance.type()).isEqualTo(PerformanceType.RND_PROJECT);
		assertThat(performance.sourceType()).isEqualTo("NTIS_PROJECT");
		assertThat(performance.amountSourceType()).isEqualTo("NTIS_PROJECT");
		assertThat(performance.amountScope()).isEqualTo(AmountScope.TOTAL_CONTRACT);
		assertThat(performance.amountBasis()).isEqualTo(AmountBasis.SUM_OF_YEARLY_AMOUNTS);
		assertThat(performance.amount()).isEqualTo(500_000_000L);
		assertThat(performance.linkStatus()).isEqualTo(LinkStatus.LINKED);
		assertThat(performance.completeness()).isEqualTo(Completeness.COMPLETE);
		assertThat(performance.periodStatus()).isEqualTo(PeriodStatus.PERIOD_ENDED);
		assertThat(performance.partyRole()).isNull();
		assertThat(performance.agencyName()).isEqualTo("정보통신기획평가원");
		assertThat(performance.startDate()).isEqualTo(LocalDate.parse("2024-04-01"));
		assertThat(performance.endDate()).isEqualTo(LocalDate.parse("2025-12-31"));
		// 금액 구성 행마다 근거가 있고, 기록의 근거는 그 행 근거 전체다
		AmountComposition composition = performance.amountComposition();
		assertThat(composition.linkedProjectNumbers()).containsExactly("1711000001", "1711000002");
		assertThat(composition.lines()).extracting(AmountLine::projectNumber, AmountLine::projectYear,
			AmountLine::amount).containsExactly(tuple("1711000001", 2024, 300_000_000L),
			tuple("1711000002", 2025, 200_000_000L));
		assertThat(composition.lines()).allSatisfy(line -> {
			assertThat(line.unit()).isEqualTo("WON");
			assertThat(line.evidenceId()).isNotNull();
		});
		assertThat(performance.evidenceIds())
			.containsExactlyElementsOf(composition.lines().stream().map(AmountLine::evidenceId).toList());
		SourceCoverage coverage = profiles.findPerformanceSnapshot(companyId, DataBasis.PUBLIC_ONLY,
				profiles.findLatestProfile(companyId, DataBasis.PUBLIC_ONLY).orElseThrow().revisionId()).orElseThrow()
			.sourceCoverage().stream().filter(source -> source.source().equals("NTIS_PROJECT")).findFirst()
			.orElseThrow();
		assertThat(coverage.state()).isEqualTo(CollectionState.SUCCEEDED);
	}

	@Test
	void 연결_정보_없는_단독_과제는_원문_행은_남기고_금액을_보류한다() {
		ntis(response(hit("1711000001", "2025", "단독 과제", hyphenated(brn), "20250101", "20250630",
			"2025-01-01 00:00:00.0", "2025-06-30 00:00:00.0", "40000000")));
		enqueue();
		worker.runOnce();

		finalizer.finalizeProfile(companyId, "TEST");
		PerformanceRecord performance = profiles.findPerformanceRecords(companyId, DataBasis.PUBLIC_ONLY).getFirst();
		assertThat(performance.linkStatus()).isEqualTo(LinkStatus.SINGLE);
		assertThat(performance.amount()).isNull();
		assertThat(performance.amountBasis()).isEqualTo(AmountBasis.NONE);
		assertThat(performance.amountScope()).isEqualTo(AmountScope.UNKNOWN);
		assertThat(performance.completeness()).isEqualTo(Completeness.UNKNOWN);
		assertThat(performance.amountComposition().holdReasons()).containsExactly(HoldReason.LINK_SCOPE_UNKNOWN);
		assertThat(performance.amountComposition().lines()).extracting(AmountLine::amount)
			.containsExactly(40_000_000L);
		assertThat(performance.evidenceIds()).hasSize(1);
	}

	@Test
	void 연구_목표_요약_기대효과_키워드는_원문_그대로_093에_남기고_없으면_비운다() {
		String described = hit("1711000001", "2025", "설명 있는 과제", hyphenated(brn), "20250101", "20251231",
			null, null, "1").replace("</HIT>", """
			<Goal><Full><![CDATA[문서 검색 정확도를 높인다...]]></Full><Teaser>AB01</Teaser></Goal>
			<Abstract><Full><![CDATA[검색 모델을 개발한다]]></Full><Teaser><![CDATA[검색]]></Teaser></Abstract>
			<Effect><Full><![CDATA[업무 시간을 줄인다]]></Full></Effect>
			<Keyword><Korean>문서 검색, 인공지능</Korean><English>document search, AI</English></Keyword></HIT>""");
		ntis(response(described, hit("1711000009", "2025", "설명 없는 과제", hyphenated(brn), "20250101",
			"20251231", null, null, "1")));
		enqueue();
		worker.runOnce();

		assertThat(jdbc.queryForMap("""
			SELECT goal_full, abstract_full, effect_full, keywords_json::text AS keywords
			FROM ntis_project_records WHERE project_number = '1711000001' AND business_registration_no = ?
			ORDER BY observed_at DESC LIMIT 1
			""", brn)).containsEntry("goal_full", "문서 검색 정확도를 높인다...")
			.containsEntry("abstract_full", "검색 모델을 개발한다").containsEntry("effect_full", "업무 시간을 줄인다")
			.containsEntry("keywords", "{\"korean\": \"문서 검색, 인공지능\", \"english\": \"document search, AI\", "
				+ "\"schema_version\": 1, \"collection_state\": \"SUCCEEDED\"}");
		assertThat(jdbc.queryForMap("""
			SELECT goal_full, abstract_full, effect_full, keywords_json
			FROM ntis_project_records WHERE project_number = '1711000009' AND business_registration_no = ?
			ORDER BY observed_at DESC LIMIT 1
			""", brn)).containsEntry("goal_full", null).containsEntry("abstract_full", null)
			.containsEntry("effect_full", null).containsEntry("keywords_json", null);

		// 확정 실적: 잘림 표시("...")는 떼고 따로, 키워드는 국문 다음 영문, 기대 효과는 넣지 않는다
		finalizer.finalizeProfile(companyId, "TEST");
		Map<String, PerformanceRecord> byTitle = new HashMap<>();
		profiles.findPerformanceRecords(companyId, DataBasis.PUBLIC_ONLY).forEach(r -> byTitle.put(r.title(), r));
		PerformanceRecord described2 = byTitle.get("설명 있는 과제");
		assertThat(described2.research()).isEqualTo(new ResearchDetails("문서 검색 정확도를 높인다", true,
			"검색 모델을 개발한다", false, List.of("문서 검색", "인공지능", "document search", "AI")));
		assertThat(described2.agencyKind()).isEqualTo(AgencyKind.ORDER_AGENCY);
		assertThat(described2.agencyName()).isEqualTo("정보통신기획평가원");
		PerformanceRecord bare = byTitle.get("설명 없는 과제");
		assertThat(bare.research()).isNull();
		assertThat(bare.agencyKind()).isEqualTo(AgencyKind.ORDER_AGENCY);
	}

	@Test
	void 연구_정보는_잘림_표시를_떼고_키워드를_나누며_값이_하나도_없으면_비운다() {
		assertThat(NtisProjectCollector.research(project("목표…", " 요약 ", "가, ,나", null)))
			.isEqualTo(new ResearchDetails("목표", true, "요약", false, List.of("가", "나")));
		assertThat(NtisProjectCollector.research(project("...", null, null, "x"))).isEqualTo(
			new ResearchDetails(null, true, null, false, List.of("x")));
		assertThat(NtisProjectCollector.research(project(null, null, " , ", null))).isNull();
	}

	@Test
	void 다시_수집하면_같은_내부_ID와_해시이고_최근_성공_수집에_없는_과제는_새_확정에서만_빠진다() {
		// 연구 정보가 있어도 같은 값이면 해시가 같다(30일 정기 갱신마다 재분석이 쌓이지 않음)
		String keep = series("1711000001", "1711000002", "300000000", "200000000").replace("</HIT>",
			"<Goal><Full><![CDATA[목표...]]></Full></Goal><Keyword><Korean>검색</Korean></Keyword></HIT>");
		ntis(response(keep, hit("1711000005", "2025", "사라질 과제", hyphenated(brn), "20250101", "20250630",
			null, null, "1")));
		ntis(response(keep));
		ntis(response(keep));
		enqueue();
		worker.runOnce();
		FinalizedRevision first = finalizer.finalizeProfile(companyId, "TEST").getFirst();
		UUID projectId = projectIdsByNumber().get("1711000001");

		// 두 번째 수집: 사라질 과제가 없다 → 새 확정에서 빠지고 이전 확정본은 그대로
		enqueue();
		worker.runOnce();
		FinalizedRevision second = finalizer.finalizeProfile(companyId, "TEST").getFirst();
		assertThat(recordIds(first)).hasSize(2).contains(projectId);
		assertThat(recordIds(second)).containsExactly(projectId);

		// 세 번째 수집: 값이 같으면 해시도 같다(수집 시각·근거 ID는 해시에 넣지 않음)
		enqueue();
		worker.runOnce();
		FinalizedRevision third = finalizer.finalizeProfile(companyId, "TEST").getFirst();
		assertThat(third.profileHash()).isEqualTo(second.profileHash());
		assertThat(recordIds(third)).containsExactly(projectId);
	}

	@Test
	void 쪽_상한으로_실패한_수집은_이전_성공_자료를_대체하지_않는다() {
		// 응답은 미리 순서대로 등록한다(요청 뒤에는 더 등록할 수 없음)
		ntis(response(series("1711000001", "1711000002", "300000000", "200000000")));
		for (int page = 1; page <= NtisProjectCollector.MAX_PAGES; page++) {
			ntis("""
				<?xml version='1.0' encoding='UTF-8' ?>
				<RESULT><TOTALHITS>%d</TOTALHITS><RESULTSET>%s</RESULTSET></RESULT>
				""".formatted(NtisProjectClient.ROWS * NtisProjectCollector.MAX_PAGES + 1,
				hit("18110000" + String.format("%02d", page), "2025", "과제 " + page, hyphenated(brn), "20250401",
					"20251231", null, null, "1000")));
		}
		enqueue();
		worker.runOnce();
		UUID failed = enqueue();
		worker.runOnce();

		assertThat(jdbc.queryForObject("SELECT job_status FROM external_api_sync_jobs WHERE id = ?", String.class,
			failed)).isEqualTo("FAILED");
		finalizer.finalizeProfile(companyId, "TEST");
		assertThat(profiles.findPerformanceRecords(companyId, DataBasis.PUBLIC_ONLY))
			.extracting(PerformanceRecord::amount).containsExactly(500_000_000L);
		// 수집 상태는 최근 시도(실패)를 따로 보여 준다
		SourceCoverage coverage = profiles.findPerformanceSnapshot(companyId, DataBasis.PUBLIC_ONLY,
				profiles.findLatestProfile(companyId, DataBasis.PUBLIC_ONLY).orElseThrow().revisionId()).orElseThrow()
			.sourceCoverage().stream().filter(source -> source.source().equals("NTIS_PROJECT")).findFirst()
			.orElseThrow();
		assertThat(coverage.latestAttempt()).isNotNull();
	}

	@Test
	void 이전_묶음과_번호가_겹치면_그_내부_ID를_다시_쓰고_여러_묶음과_겹치면_CONFLICT다() {
		// 1차: 두 번째 해만 받음(앞 해 번호는 연결로만 앎) → 키는 가장 작은 연결 번호
		ntis(response(hit("1711000002", "2025", "과제", hyphenated(brn), "20250101", "20251231",
				"2024-01-01 00:00:00.0", "2025-12-31 00:00:00.0", "200000000", "1711000001", "before=1711000001"),
			hit("1711000007", "2025", "다른 과제", hyphenated(brn), "20250101", "20251231",
				"2025-01-01 00:00:00.0", "2026-12-31 00:00:00.0", "100", null, "after=1711000008")));
		// 2차: 두 묶음을 잇는 행이 오면 이전 묶음 둘과 겹쳐 CONFLICT, 금액 보류
		ntis(response(hit("1711000002", "2025", "과제", hyphenated(brn), "20250101", "20251231",
				"2024-01-01 00:00:00.0", "2025-12-31 00:00:00.0", "200000000", "1711000001",
				"before=1711000001after=1711000007"),
			hit("1711000007", "2026", "다른 과제", hyphenated(brn), "20260101", "20261231",
				"2024-01-01 00:00:00.0", "2026-12-31 00:00:00.0", "100", "1711000002",
				"before=1711000001,1711000002")));
		enqueue();
		worker.runOnce();
		Map<String, UUID> before = projectIdsByNumber();
		enqueue();
		worker.runOnce();
		finalizer.finalizeProfile(companyId, "TEST");

		PerformanceRecord merged = profiles.findPerformanceRecords(companyId, DataBasis.PUBLIC_ONLY).getFirst();
		assertThat(merged.linkStatus()).isEqualTo(LinkStatus.CONFLICT);
		assertThat(merged.amount()).isNull();
		assertThat(merged.amountComposition().holdReasons()).contains(HoldReason.LINK_SCOPE_UNKNOWN);
		assertThat(before.values()).doesNotContain(merged.recordId());
	}

	@Test
	void 회원이_지운_묶음은_다시_묶여_내부_ID가_바뀌어도_과제번호로_계속_빠진다() {
		ntis(response(hit("1711000002", "2025", "과제", hyphenated(brn), "20250101", "20251231",
				"2024-01-01 00:00:00.0", "2025-12-31 00:00:00.0", "200000000", "1711000001", "before=1711000001"),
			hit("1711000007", "2025", "다른 과제", hyphenated(brn), "20250101", "20251231",
				"2025-01-01 00:00:00.0", "2026-12-31 00:00:00.0", "100", null, "after=1711000008")));
		// 2차: 두 묶음을 잇는 행이 와서 CONFLICT 새 내부 ID가 된다
		ntis(response(hit("1711000002", "2025", "과제", hyphenated(brn), "20250101", "20251231",
				"2024-01-01 00:00:00.0", "2025-12-31 00:00:00.0", "200000000", "1711000001",
				"before=1711000001after=1711000007"),
			hit("1711000007", "2026", "다른 과제", hyphenated(brn), "20260101", "20261231",
				"2024-01-01 00:00:00.0", "2026-12-31 00:00:00.0", "100", "1711000002",
				"before=1711000001,1711000002")));
		enqueue();
		worker.runOnce();
		UUID removed = projectIdsByNumber().get("1711000002");
		FinalizedRevision first = finalizer.finalizeProfile(companyId, "TEST").getFirst();
		List<UUID> removedEvidence = profiles.findPerformanceSnapshot(companyId, DataBasis.PUBLIC_ONLY,
				first.revisionId()).orElseThrow().records().stream()
			.filter(record -> record.recordId().equals(removed)).findFirst().orElseThrow().evidenceIds();
		UUID member = users.save(User.signUp("user-" + UUID.randomUUID() + "@sai42.co.kr", "회원", "{bcrypt}not-used",
			Instant.now())).getId();
		jdbc.update("""
			INSERT INTO company_profile_exclusions (id, company_id, target_type, target_key, excluded_by_user_id,
			    excluded_at)
			VALUES (?, ?, 'PERFORMANCE_RECORD', ?, ?, now())
			""", IdGenerator.newId(), companyId, removed.toString(), member);

		enqueue();
		worker.runOnce();
		finalizer.finalizeProfile(companyId, "TEST");

		// 지운 과제번호(1711000002)가 든 새 묶음은 내부 ID가 달라도 빠진다
		assertThat(profiles.findPerformanceRecords(companyId, DataBasis.PUBLIC_ONLY)).isEmpty();
		// 이전 확정본의 연도 행 근거는 현재 사용 금지(BLOCKED)
		assertThat(profiles.findEvidenceAvailability(companyId, DataBasis.PUBLIC_ONLY, first.revisionId(),
			removedEvidence)).isNotEmpty().allSatisfy(availability ->
			assertThat(availability.status()).isEqualTo(EvidenceAvailability.Status.BLOCKED));
	}

	@Test
	void 이전_묶음이_둘로_나뉘면_둘_다_이전_ID를_쓰지_않고_CONFLICT로_남는다() {
		// 1차: 두 해가 이어진 한 묶음
		ntis(response(series("1711000001", "1711000002", "300000000", "200000000")));
		// 2차: 같은 두 행이 연결 없이 따로 온다 → 이전 묶음 하나를 두 묶음이 나눠 가짐
		ntis(response(hit("1711000001", "2024", "AI 기반 문서 검색", hyphenated(brn), "20240401", "20241231",
				"2024-04-01 00:00:00.0", "2025-12-31 00:00:00.0", "300000000"),
			hit("1711000002", "2025", "AI 기반 문서 검색 2단계", hyphenated(brn), "20250101", "20251231",
				"2025-01-01 00:00:00.0", "2025-12-31 00:00:00.0", "200000000")));
		enqueue();
		worker.runOnce();
		UUID before = projectIdsByNumber().get("1711000001");
		enqueue();
		worker.runOnce();
		finalizer.finalizeProfile(companyId, "TEST");

		List<PerformanceRecord> records = profiles.findPerformanceRecords(companyId, DataBasis.PUBLIC_ONLY);
		assertThat(records).hasSize(2).allSatisfy(record -> {
			assertThat(record.linkStatus()).isEqualTo(LinkStatus.CONFLICT);
			assertThat(record.amount()).isNull();
			assertThat(record.recordId()).isNotEqualTo(before);
		});
		assertThat(records).extracting(PerformanceRecord::recordId).doesNotHaveDuplicates();
	}

	@Test
	void 이전_묶음과_번호가_하나만_겹치면_최소_번호가_바뀌어도_같은_내부_ID다() {
		ntis(response(hit("1711000002", "2025", "과제", hyphenated(brn), "20250101", "20251231",
			"2025-01-01 00:00:00.0", "2026-12-31 00:00:00.0", "200000000", null, "after=1711000003")));
		// 2차: 앞 연도 번호가 새로 연결돼 가장 작은 번호가 바뀐다
		ntis(response(hit("1711000002", "2025", "과제", hyphenated(brn), "20250101", "20251231",
			"2024-01-01 00:00:00.0", "2026-12-31 00:00:00.0", "200000000", "1711000001",
			"before=1711000001after=1711000003")));
		enqueue();
		worker.runOnce();
		UUID first = projectIdsByNumber().get("1711000002");
		enqueue();
		worker.runOnce();
		finalizer.finalizeProfile(companyId, "TEST");

		assertThat(profiles.findPerformanceRecords(companyId, DataBasis.PUBLIC_ONLY))
			.extracting(PerformanceRecord::recordId).containsExactly(first);
	}

	@Test
	void 허용_IP_오류는_0건이_아니라_원천_오류로_재시도_대기다() {
		ntis("<?xml version='1.0' encoding='UTF-8' ?>\n<error>접근 허용 IP가 아닙니다.</error>");
		UUID jobId = enqueue();

		worker.runOnce();

		assertThat(jdbc.queryForMap("SELECT job_status, error_code FROM external_api_sync_jobs WHERE id = ?", jobId))
			.containsEntry("job_status", "QUEUED").containsEntry("error_code", "LOOKUP_FAILED");
		assertThat(jdbc.queryForObject("SELECT api_result_code FROM api_call WHERE external_api_sync_job_id = ?",
			String.class, jobId)).isEqualTo("ERROR");
	}

	@Test
	void 쪽_상한에_걸리면_받은_과제는_넣되_작업은_완료로_두지_않는다() {
		String recentEnd = LocalDate.now().plusMonths(6).toString().replace("-", "");
		for (int page = 1; page <= NtisProjectCollector.MAX_PAGES; page++) {
			ntis("""
				<?xml version='1.0' encoding='UTF-8' ?>
				<RESULT><TOTALHITS>%d</TOTALHITS><RESULTSET>%s</RESULTSET></RESULT>
				""".formatted(NtisProjectClient.ROWS * NtisProjectCollector.MAX_PAGES + 1,
				hit("17110000" + String.format("%02d", page), "2025", "과제 " + page, hyphenated(brn), "20250401",
					recentEnd, null, null, "1000")));
		}
		UUID jobId = enqueue();

		worker.runOnce();

		assertThat(jdbc.queryForMap("SELECT job_status, error_code, collection_complete FROM external_api_sync_jobs "
			+ "WHERE id = ?", jobId)).containsEntry("job_status", "FAILED")
			.containsEntry("error_code", SourceRecords.PAGE_LIMIT_EXCEEDED).containsEntry("collection_complete", false);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM company_rnd_projects WHERE company_id = ?", Long.class,
			companyId)).isEqualTo(NtisProjectCollector.MAX_PAGES);
		SERVER.verify();
	}

	@Test
	void 과제_날짜는_세_가지_형식과_시각이_붙은_형식을_받는다() {
		assertThat(NtisProjectCollector.date("20240301")).isEqualTo(LocalDate.parse("2024-03-01"));
		assertThat(NtisProjectCollector.date("2024-03-01 00:00:00.0")).isEqualTo(LocalDate.parse("2024-03-01"));
		assertThat(NtisProjectCollector.date("2024-03-01")).isEqualTo(LocalDate.parse("2024-03-01"));
		assertThat(NtisProjectCollector.date("2024.03.01")).isEqualTo(LocalDate.parse("2024-03-01"));
		assertThat(NtisProjectCollector.date("모름")).isNull();
	}

	private List<UUID> recordIds(FinalizedRevision revision) {
		return profiles.findPerformanceSnapshot(companyId, DataBasis.PUBLIC_ONLY, revision.revisionId()).orElseThrow()
			.records().stream().map(PerformanceRecord::recordId).toList();
	}

	// 070 과제번호 → 090으로 연결된 089 과제
	private Map<String, UUID> projectIdsByNumber() {
		Map<String, UUID> ids = new HashMap<>();
		jdbc.queryForList("""
			SELECT r.project_number, s.company_project_id FROM company_project_sources s
			JOIN company_rnd_projects r ON r.id = s.company_rnd_project_id WHERE r.company_id = ?
			""", companyId).forEach(row -> ids.put((String) row.get("project_number"),
			(UUID) row.get("company_project_id")));
		return ids;
	}

	// 끝난 2개 연도 연속 과제(2024·2025, 총 기간 2024-04-01~2025-12-31)
	private String series(String first, String second, String firstFunds, String secondFunds) {
		return hit(first, "2024", "AI 기반 문서 검색", hyphenated(brn), "20240401", "20241231",
			"2024-04-01 00:00:00.0", "2025-12-31 00:00:00.0", firstFunds, null, "after=" + second)
			+ hit(second, "2025", "AI 기반 문서 검색", hyphenated(brn), "20250101", "20251231",
			"2024-04-01 00:00:00.0", "2025-12-31 00:00:00.0", secondFunds, first, "before=" + first);
	}

	private static String response(String... hits) {
		return """
			<?xml version='1.0' encoding='UTF-8' ?>
			<RESULT><TOTALHITS>%d</TOTALHITS><RESULTSET>%s</RESULTSET></RESULT>
			""".formatted(String.join("", hits).split("<HIT>").length - 1, String.join("", hits));
	}

	private static String hyphenated(String brn) {
		return brn.substring(0, 3) + "-" + brn.substring(3, 5) + "-" + brn.substring(5);
	}

	private static String hit(String number, String year, String title, String corporateNo, String start, String end,
		String totalStart, String totalEnd, String totalFunds) {
		return hit(number, year, title, corporateNo, start, end, totalStart, totalEnd, totalFunds, null, null);
	}

	private static String hit(String number, String year, String title, String corporateNo, String start, String end,
		String totalStart, String totalEnd, String totalFunds, String prePjtId, String seriesProject) {
		return """
			<HIT><ProjectNumber>%s</ProjectNumber><SecretProject/>
			<ProjectTitle><Korean><![CDATA[%s]]></Korean><English><![CDATA[title]]></English></ProjectTitle>
			<OrderAgency><Name><![CDATA[정보통신기획평가원]]></Name></OrderAgency>
			<ResearchAgency><Name><![CDATA[주식회사 사이42]]></Name></ResearchAgency>
			<Ministry><Name><![CDATA[과학기술정보통신부]]></Name></Ministry>
			<ProjectYear>%s</ProjectYear>
			<ProjectPeriod><Start>%s</Start><End>%s</End><TotalStart>%s</TotalStart><TotalEnd>%s</TotalEnd></ProjectPeriod>
			<PerformAgent>중소기업</PerformAgent>
			<GovernmentFunds>200000000</GovernmentFunds><SbusinessFunds>0</SbusinessFunds>
			<TotalFunds>%s</TotalFunds><CorporateRegistrationNumber>%s</CorporateRegistrationNumber>%s%s</HIT>
			""".formatted(number, title, year, start, end, totalStart == null ? "" : totalStart,
			totalEnd == null ? "" : totalEnd, totalFunds, corporateNo,
			prePjtId == null ? "" : "<PrePjtId>" + prePjtId + "</PrePjtId>",
			seriesProject == null ? "" : "<SeriesProject>" + seriesProject + "</SeriesProject>");
	}

	private static ProjectRecord project(String goal, String abstractText, String korean, String english) {
		return new ProjectRecord(0, "1711000001", "2025", null, "과제", null, null, null, null, null, null, null, null,
			null, null, null, null, null, null, null, null, List.of(), List.of(), goal, abstractText, null, korean,
			english);
	}

	private void ntis(String body) {
		SERVER.expect(requestTo(startsWith(NTIS_URL))).andRespond(withSuccess(body, MediaType.TEXT_XML));
	}

	private UUID enqueue() {
		return jobs.enqueue(new EnqueueCommand(companyId, "NTIS", "PROJECT", Map.of("bizno", brn), Map.of(),
			"test:" + UUID.randomUUID())).jobId();
	}
}
