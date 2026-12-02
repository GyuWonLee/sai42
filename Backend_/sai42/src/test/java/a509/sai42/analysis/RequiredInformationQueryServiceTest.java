package a509.sai42.analysis;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import a509.sai42.analysis.api.AnalysisNoticeSource;
import a509.sai42.analysis.api.AnalysisNoticeSource.RuleTarget;
import a509.sai42.analysis.api.AnalysisNoticeSource.Target;
import a509.sai42.analysis.api.RequiredInformationResult;
import a509.sai42.analysis.eligibility.StructuredFilterResults;
import a509.sai42.analysis.repository.AnalysisQueryRepository;
import a509.sai42.analysis.repository.AnalysisQueryRepository.RequiredCondition;
import a509.sai42.analysis.service.RequiredInformationActionResolver;
import a509.sai42.analysis.service.RequiredInformationQueryServiceTestAccess;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.company.api.CompanyProfileQueryService;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.recommendation.api.NoticeCardSource;

/** §14 회사 단위 필요 정보(11-10, 11-12 다시 넣음): 묶음·집계·필터·미분류·정형 판정 연결·해석기 규칙. */
class RequiredInformationQueryServiceTest {

	static final String INFO = "COMPANY_INFO_REQUIRED";

	final Instant now = Instant.parse("2026-11-10T00:00:00Z");
	final UUID user = UUID.randomUUID(), company = UUID.randomUUID();
	final MembershipQueryService memberships = mock(MembershipQueryService.class);
	final AnalysisQueryRepository repository = mock(AnalysisQueryRepository.class);
	final AnalysisNoticeSource source = mock(AnalysisNoticeSource.class);
	final NoticeCardSource cardSource = mock(NoticeCardSource.class);
	final CompanyProfileQueryService profiles = mock(CompanyProfileQueryService.class);
	final Map<NoticeCardSource.Key, NoticeCardSource.Card> cards = new HashMap<>();
	final List<RequiredCondition> rows = new ArrayList<>();
	final Map<UUID, RuleTarget> targets = new HashMap<>();
	final Map<UUID, UUID> versions = new HashMap<>();
	final Map<UUID, String> summaries = new HashMap<>();

	@SuppressWarnings("unchecked")
	<T> ObjectProvider<T> provider(T value) {
		ObjectProvider<T> p = mock(ObjectProvider.class);
		when(p.getIfAvailable()).thenReturn(value);
		return p;
	}

	UUID notice(String title, String deadline, boolean cancelled) {
		UUID id = UUID.randomUUID(), version = UUID.randomUUID();
		cards.put(new NoticeCardSource.Key(id, version), new NoticeCardSource.Card(title, "기관", Set.of(),
			deadline == null ? null : new NoticeCardSource.Deadline("BID_CLOSE", Instant.parse(deadline)), true, cancelled));
		versions.put(id, version);
		return id;
	}

	UUID condition(UUID notice, UUID parent, String subject, List<Target> codes, String requirement, boolean mandatory, String reanalysis) {
		UUID rule = UUID.randomUUID();
		rows.add(new RequiredCondition(notice, versions.get(notice), UUID.randomUUID(), rule, null, null,
			summaries.getOrDefault(notice, INFO), reanalysis));
		targets.put(rule, new RuleTarget(rule, notice, parent, "ELIGIBILITY", subject, requirement, mandatory, "CONDITION", codes));
		return rule;
	}

	void filter(UUID notice, String code, String reason) {
		rows.add(new RequiredCondition(notice, versions.get(notice), UUID.randomUUID(), null, code, reason,
			summaries.getOrDefault(notice, INFO), null));
	}

	RequiredInformationResult run() {
		when(repository.requiredConditions(eq(company), anyCollection())).thenReturn(rows);
		when(source.ruleTargets(any())).thenAnswer(call -> {
			Map<UUID, UUID> asked = call.getArgument(0);
			Map<UUID, List<RuleTarget>> answer = new HashMap<>();
			targets.forEach((rule, t) -> { if (asked.containsKey(t.noticeId())) answer.computeIfAbsent(t.noticeId(), k -> new ArrayList<>()).add(t); });
			return answer;
		});
		when(cardSource.cards(any())).thenReturn(cards);
		when(profiles.findLatestProfileVersion(company, DataBasis.COMPANY_SHARED)).thenReturn(OptionalLong.of(7));
		return RequiredInformationQueryServiceTestAccess.create(memberships, repository, provider(source), provider(cardSource), profiles,
			Clock.fixed(now, ZoneOffset.UTC)).requiredInformation(user, company);
	}

	@Test
	void 같은_인증을_기다리는_공고를_묶고_마지막_부족_조건인_공고만_판정_가능으로_센다() {
		UUID parent = UUID.randomUUID();
		UUID a = notice("음성봇 전환", "2026-11-13T09:00:00Z", false);
		UUID b = notice("보안 점검", "2026-11-20T09:00:00Z", false);
		var isms = List.of(new Target("ISMS_P", "ISMS-P"));
		condition(a, parent, "CERTIFICATION", isms, "ISMS-P 인증 보유", true, null);
		condition(b, b, "CERTIFICATION", isms, "정보보호 관리체계(ISMS-P) 인증 보유", true, "QUEUED");
		condition(b, b, "PERFORMANCE", List.of(), "최근 3년 유사 실적", true, "QUEUED");

		var result = run();
		verify(memberships).requireConnectedMember(user, company);
		verify(repository).requiredConditions(company, Set.of(StructuredFilterResults.INDUSTRY, StructuredFilterResults.REGION));
		assertEquals(7L, result.profileVersion());
		var cert = result.items().stream().filter(i -> i.key().equals("CERTIFICATION:ISMS_P")).findFirst().orElseThrow();
		assertEquals("certifications", cert.requestedField());
		assertEquals("CERTIFICATE", cert.documentType());
		assertEquals(List.of(new Target("ISMS_P", "ISMS-P")), cert.targets());
		assertEquals(2, cert.noticeCount());
		assertEquals(1, cert.resolvesNoticeCount(), "공고 b는 실적도 부족하다");
		assertEquals(List.of(a, b), cert.notices().stream().map(n -> n.noticeId()).toList(), "마감 가까운 순");
		assertEquals(parent, cert.notices().getFirst().parentNoticeId());
		assertEquals("QUEUED", cert.notices().get(1).reanalysis());
		assertEquals("ISMS-P 인증 보유", cert.requirement(), "마감이 가장 가까운 공고의 원문");
		assertEquals("PERFORMANCE", result.items().get(1).key(), "판정 가능 공고 수가 많은 항목이 앞");
	}

	@Test
	void 취소와_마감_지난_공고는_빼고_대상을_모르는_조건은_미분류로_둔다() {
		UUID cancelled = notice("취소", "2026-12-01T00:00:00Z", true);
		UUID closed = notice("마감", "2026-11-01T00:00:00Z", false);
		UUID open = notice("진행", null, false);
		condition(cancelled, cancelled, "PERFORMANCE", List.of(), "실적", true, null);
		condition(closed, closed, "PERFORMANCE", List.of(), "실적", true, null);
		condition(open, open, "OTHER", List.of(), "기타 조건", true, null);
		condition(open, open, "SANCTION", List.of(), "부정당 제재 없음", false, null);

		var result = run();
		assertTrue(result.items().isEmpty());
		assertEquals(1, result.unclassified().size(), "선택으로 확인된 조건뿐인 묶음은 싣지 않는다");
		var other = result.unclassified().getFirst();
		assertEquals("기타 조건", other.requirement());
		assertEquals(1, other.noticeCount());
		assertEquals(other.noticeCount(), other.notices().size(), "noticeCount와 notices는 같은 기준");
	}

	@Test
	void 미분류의_필수인지_모르는_조건은_noticeCount와_notices에_함께_들어간다() {
		UUID n = notice("공고", "2026-11-30T00:00:00Z", false);
		rows.add(new RequiredCondition(n, versions.get(n), UUID.randomUUID(), UUID.randomUUID(), null, null, INFO, null));
		var result = run(); // 규칙 대상 없음 → 필수인지 모름
		assertEquals(1, result.unclassified().size());
		var u = result.unclassified().getFirst();
		assertEquals(1, u.noticeCount(), "대상을 몰라 필수인지 모르는 조건도 센다");
		assertEquals(List.of(n), u.notices().stream().map(r -> r.noticeId()).toList());
	}

	@Test
	void BE2_포트가_비어_있으면_010_조건은_미분류고_정형_판정_부족은_그대로_묶는다() {
		UUID n = notice("공고", "2026-11-30T00:00:00Z", false);
		rows.add(new RequiredCondition(n, versions.get(n), UUID.randomUUID(), UUID.randomUUID(), null, null, INFO, null));
		filter(n, StructuredFilterResults.REGION, "REGION_NOT_PROVIDED");
		when(repository.requiredConditions(eq(company), anyCollection())).thenReturn(rows);
		when(source.ruleTargets(any())).thenReturn(Map.of());
		when(cardSource.cards(any())).thenReturn(cards);
		when(profiles.findLatestProfileVersion(company, DataBasis.COMPANY_SHARED)).thenReturn(OptionalLong.empty());
		var result = RequiredInformationQueryServiceTestAccess.create(memberships, repository, provider(source), provider(cardSource),
			profiles, Clock.fixed(now, ZoneOffset.UTC)).requiredInformation(user, company);
		assertNull(result.profileVersion());
		assertEquals(1, result.unclassified().size());
		assertNull(result.unclassified().getFirst().requirement());
		var region = result.items().getFirst();
		assertEquals("REGION", region.key());
		assertEquals("headquartersRegion", region.requestedField());
		assertEquals(1, region.noticeCount(), "정형 제한은 참가 자격이라 필수다");
		assertEquals(0, region.resolvesNoticeCount(), "대상을 모르는 010 조건이 남아 있으면 마지막 부족 조건으로 세지 않는다");
		assertNull(region.notices().getFirst().parentNoticeId(), "포트 값이 없으면 부모 공고를 모른다");
	}

	@Test
	void 업종_정형_판정과_같은_공고의_010_업종_조건은_한_항목으로_한_번만_센다() {
		UUID unit = notice("신청 단위", "2026-11-15T00:00:00Z", false);
		UUID parent = UUID.randomUUID();
		condition(unit, parent, "INDUSTRY_LICENSE", List.of(), "소프트웨어사업자(1468) 등록", true, null);
		filter(unit, StructuredFilterResults.INDUSTRY, "INDUSTRY_NOT_PROVIDED");
		filter(unit, StructuredFilterResults.REGION, "REGION_SUBDIVISION_REVIEW"); // 원문 확인 사유는 빠진다
		UUID other = notice("지역 원문 확인", "2026-11-16T00:00:00Z", false);
		summaries.put(other, "SOURCE_REVIEW_REQUIRED");
		filter(other, StructuredFilterResults.INDUSTRY, "INDUSTRY_UNCONFIRMED");

		var result = run();
		assertEquals(1, result.items().size());
		assertTrue(result.unclassified().isEmpty());
		var industry = result.items().getFirst();
		assertEquals("INDUSTRY_LICENSE", industry.key());
		assertEquals("industryCodes", industry.requestedField());
		assertNull(industry.documentType());
		assertTrue(industry.targets().isEmpty());
		assertEquals(2, industry.noticeCount());
		assertEquals(1, industry.resolvesNoticeCount(), "자격 요약이 원문 확인 필요인 공고는 정보를 채워도 판정되지 않는다");
		assertEquals("소프트웨어사업자(1468) 등록", industry.requirement());
		assertEquals(List.of(unit, other), industry.notices().stream().map(n -> n.noticeId()).toList());
		assertEquals(parent, industry.notices().getFirst().parentNoticeId());
		assertTrue(industry.notices().get(1).mandatory());
	}

	@Test
	void 규모는_대상_등급별로_나누고_문서_종류가_없다() {
		UUID a = notice("소기업 제한", "2026-11-20T00:00:00Z", false);
		UUID b = notice("중소기업 제한", "2026-11-21T00:00:00Z", false);
		condition(a, a, "COMPANY_SIZE", List.of(new Target("SMALL", "소기업")), "소기업", true, null);
		condition(b, b, "COMPANY_SIZE", List.of(new Target("SMALL_MEDIUM", "중소기업")), "중소기업", true, null);

		var result = run();
		assertEquals(List.of("COMPANY_SIZE:SMALL", "COMPANY_SIZE:SMALL_MEDIUM"), result.items().stream().map(i -> i.key()).toList());
		assertEquals("companySize", result.items().getFirst().requestedField());
		assertNull(result.items().getFirst().documentType());
		assertEquals(1, result.items().getFirst().resolvesNoticeCount());
	}

	@Test
	void 해석기는_대상_코드를_정렬해_키를_만들고_매출은_문서_종류가_없다() {
		var or = RequiredInformationActionResolver.bySubject("CERTIFICATION",
			List.of(new Target("ISMS_P", "b"), new Target("ISMS", "a"), new Target("ISMS_P", "b"))).orElseThrow();
		assertEquals("CERTIFICATION:ISMS|ISMS_P", or.key());
		assertEquals("certifications", or.requestedField());
		assertEquals("CERTIFICATE", or.documentType());
		var sme = RequiredInformationActionResolver.bySubject("CERTIFICATION", List.of(new Target("SME_CONFIRMATION", "중소기업 확인서")))
			.orElseThrow();
		assertEquals("CERTIFICATION:SME_CONFIRMATION", sme.key(), "확인서도 인증 코드로 묶는다");
		assertEquals("CERTIFICATION", RequiredInformationActionResolver.bySubject("CERTIFICATION", List.of()).orElseThrow().key());
		assertEquals("INDUSTRY_LICENSE", RequiredInformationActionResolver.bySubject("INDUSTRY_LICENSE",
			List.of(new Target("1468", "소프트웨어사업자"))).orElseThrow().key(), "업종 면허는 정형 판정과 같은 키");
		assertTrue(RequiredInformationActionResolver.bySubject("OTHER", List.of()).isEmpty());
		assertTrue(RequiredInformationActionResolver.bySubject("SANCTION", List.of()).isEmpty());
		assertTrue(RequiredInformationActionResolver.bySubject(null, List.of()).isEmpty());
		assertTrue(RequiredInformationActionResolver.byStructuredFilter(StructuredFilterResults.SANCTION, "SANCTION_UNKNOWN").isEmpty());
		assertTrue(RequiredInformationActionResolver.byStructuredFilter(StructuredFilterResults.INDUSTRY, "LICENSE_LIMIT_UNPARSED").isEmpty());
		var revenue = RequiredInformationActionResolver.byCategory("ANNUAL_REVENUE").orElseThrow().suggestedAction();
		assertTrue(revenue.containsKey("documentType"));
		assertNull(revenue.get("documentType"));
	}
}
