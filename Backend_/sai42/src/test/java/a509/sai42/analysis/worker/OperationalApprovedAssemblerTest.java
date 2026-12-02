package a509.sai42.analysis.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource.CandidateMapping;
import a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource.CitationSpan;
import a509.sai42.analysis.llm.api.AllowedEvidence;
import a509.sai42.analysis.llm.api.ClassificationInput.OfficialCriterion;
import a509.sai42.analysis.llm.api.DocumentExtractionResponse;
import a509.sai42.analysis.llm.api.EvidenceDomain;
import a509.sai42.analysis.llm.api.OfficialScoringPolicy;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.api.ProfileItem;

/**
 * 운영 추출 승인 조립기의 정해진 규칙(설계안 11-12, AI 확인 11-12): 빈 카탈로그 v1, PRICE = 정량·정성 최저점 없음,
 * 자격 규칙 근거 = 추출 인용 span 참조(2단계 조립기와 같은 식), 고정 프로필 인증·규모 읽기.
 */
class OperationalApprovedAssemblerTest {

	@Test
	void 계층형_공식배점은_부모_방식을_보존하고_채점정책은_잎만_포함한다() {
		UUID parent = UUID.randomUUID(), quality = UUID.randomUUID(), price = UUID.randomUUID();
		var methods = Map.of(parent, "QUALITATIVE", quality, "QUALITATIVE", price, "PRICE");
		var official = List.of(
			new OfficialCriterion(parent, null, "기술 평가", new BigDecimal("90"), "점", "QUALITATIVE", List.of()),
			new OfficialCriterion(quality, parent, "수행 계획", new BigDecimal("90"), "점", "QUALITATIVE", List.of()),
			new OfficialCriterion(price, null, "가격", new BigDecimal("10"), "점", "PRICE", List.of()));
		var policy = policy(methods, Map.of("parent", parent, "quality", quality, "price", price),
			criterion("parent", null, "90"), criterion("quality", "parent", "90"), criterion("price", null, "10"));
		policy.validate(official);
		assertThat(policy.criteria()).containsOnlyKeys(quality, price);
		assertThat(methods).containsEntry(parent, "QUALITATIVE");
	}

	@Test
	void 무배점_중간부모를_건너뛰어도_배점있는_조상은_정책에서_제외한다() {
		UUID parent = UUID.randomUUID(), middle = UUID.randomUUID(), leaf = UUID.randomUUID();
		var methods = Map.of(parent, "QUALITATIVE", leaf, "QUANTITATIVE");
		var policy = policy(methods, Map.of("parent", parent, "middle", middle, "leaf", leaf),
			criterion("parent", null, "100"), criterion("middle", "parent", null), criterion("leaf", "middle", "100"));
		policy.validate(List.of(
			new OfficialCriterion(parent, null, "부모", new BigDecimal("100"), "점", "QUALITATIVE", List.of()),
			new OfficialCriterion(leaf, parent, "잎", new BigDecimal("100"), "점", "QUANTITATIVE", List.of())));
		assertThat(policy.criteria()).containsOnlyKeys(leaf);
	}

	@Test
	void 배점없는_자식만_있는_부모는_자기_배점의_잎으로_남는다() {
		UUID parent = UUID.randomUUID(), child = UUID.randomUUID();
		var policy = policy(Map.of(parent, "QUALITATIVE"), Map.of("parent", parent, "child", child),
			criterion("parent", null, "100"), criterion("child", "parent", null));
		assertThat(policy.criteria()).containsOnlyKeys(parent);
		policy.validate(List.of(new OfficialCriterion(parent, null, "부모", new BigDecimal("100"), "점", "QUALITATIVE", List.of())));
	}

	@Test
	void 잎의_방식누락과_100점아닌_합계는_계속_거절한다() {
		UUID parent = UUID.randomUUID(), leaf = UUID.randomUUID();
		var mapping = Map.of("parent", parent, "leaf", leaf);
		var missing = policy(Map.of(parent, "QUALITATIVE"), mapping, criterion("parent", null, "100"), criterion("leaf", "parent", "100"));
		var official = List.of(new OfficialCriterion(leaf, null, "잎", new BigDecimal("100"), "점", null, List.of()));
		assertThatThrownBy(() -> missing.validate(official)).hasMessageContaining("OFFICIAL_CRITERIA_UNCLASSIFIED");
		var wrongTotal = policy(Map.of(leaf, "QUALITATIVE"), Map.of("leaf", leaf), criterion("leaf", null, "90"));
		assertThatThrownBy(() -> wrongTotal.validate(List.of(new OfficialCriterion(leaf, null, "잎", new BigDecimal("90"), "점", "QUALITATIVE", List.of()))))
			.hasMessageContaining("OFFICIAL_POINTS_NOT_100");
	}

	@Test
	void 순환하거나_부모가_누락된_계층을_통과시키지_않는다() {
		UUID id = UUID.randomUUID();
		assertThatThrownBy(() -> policy(Map.of(id, "QUALITATIVE"), Map.of("leaf", id), criterion("leaf", "missing", "100")))
			.hasMessageContaining("OFFICIAL_CRITERIA_PARENT_MISSING");
		assertThatThrownBy(() -> policy(Map.of(id, "QUALITATIVE"), Map.of("leaf", id),
			criterion("leaf", "a", "100"), criterion("a", "b", null), criterion("b", "a", null)))
			.hasMessageContaining("OFFICIAL_CRITERIA_CYCLE");
	}

	private static DocumentExtractionResponse.Candidate criterion(String id, String parent, String points) {
		return new DocumentExtractionResponse.Candidate(id, parent, DocumentExtractionResponse.Kind.OFFICIAL_QUALITATIVE,
			id, "공식 항목", points == null ? null : new BigDecimal(points), "점", "원문 방식", List.of());
	}

	private static OfficialScoringPolicy policy(Map<UUID, String> methods, Map<String, UUID> ids, DocumentExtractionResponse.Candidate... candidates) {
		var mapping = mock(CandidateMapping.class);
		when(mapping.candidateIds()).thenReturn(ids);
		return OperationalApprovedAssembler.scoringPolicy(methods,
			new DocumentExtractionResponse(UUID.randomUUID(), "a".repeat(64), List.of(), List.of(candidates), List.of()), mapping);
	}

	@Test
	void 기준_카탈로그_v1은_빈_카탈로그이고_없는_버전은_거절한다() {
		var catalog = new ClasspathCriteriaCatalog();
		assertThat(catalog.catalog("criteria-catalog-v1")).isEmpty();
		assertThatThrownBy(() -> catalog.catalog("criteria-catalog-v9")).isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> catalog.catalog("../secret")).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 가격_잎은_정량이고_정성_최저점은_없다() {
		UUID q = UUID.randomUUID(), l = UUID.randomUUID(), p = UUID.randomUUID();
		var policy = OperationalApprovedAssembler.scoringPolicy(Map.of(q, "QUANTITATIVE", l, "QUALITATIVE", p, "PRICE"));
		assertThat(policy.criteria().get(q).kind()).isEqualTo(OfficialScoringPolicy.Kind.QUANTITATIVE);
		assertThat(policy.criteria().get(p).kind()).as("PRICE는 정량(방식 코드는 보존, 가격 점수는 만들지 않음)").isEqualTo(OfficialScoringPolicy.Kind.QUANTITATIVE);
		assertThat(policy.criteria().get(l).kind()).isEqualTo(OfficialScoringPolicy.Kind.QUALITATIVE);
		assertThat(policy.criteria().values()).allSatisfy(c -> assertThat(c.minimumScore()).isNull());
	}

	@Test
	void 자격_규칙_근거는_추출_인용_span으로_만들고_2단계_조립기와_같은_참조다() {
		UUID document = UUID.randomUUID(), span = UUID.randomUUID(), other = UUID.randomUUID();
		var citation = new DocumentExtractionResponse.Citation(document, 3, "L10-L12", "최근 3년 유사 실적 1건 이상");
		var candidate = mock(DocumentExtractionResponse.Candidate.class);
		when(candidate.candidateId()).thenReturn("c1");
		when(candidate.citations()).thenReturn(List.of(citation));
		var response = mock(DocumentExtractionResponse.class);
		when(response.candidates()).thenReturn(List.of(candidate));
		var mapping = mock(CandidateMapping.class);
		when(mapping.citationSpans()).thenReturn(Map.of("c1", List.of(new CitationSpan(document, 3, "L10-L12", span, 0),
			new CitationSpan(UUID.randomUUID(), 3, "L10-L12", other, 1))));

		var refs = OperationalApprovedAssembler.spanRefs(response, mapping);
		// ExtractedCriteriaAssembler와 같은 식: NOTICE·span ID·"p{쪽}:{위치}"·인용 문장 해시
		assertThat(refs).containsOnlyKeys(span);
		assertThat(refs.get(span)).containsExactly(AllowedEvidence.ref(EvidenceDomain.NOTICE, span, "p3:L10-L12", "최근 3년 유사 실적 1건 이상"));
	}

	/** 11-13: 인증·규모·모든 항목의 056 근거를 판정기 입력으로 넘겨 충족 판정의 근거로 쓴다(추출·분류 없는 계획). */
	@Test
	void 인증_규모_항목의_근거_ID를_판정기_입력으로_넘긴다() {
		UUID certEvidence = UUID.randomUUID(), sizeEvidence = UUID.randomUUID(), industryItem = UUID.randomUUID(), industryEvidence = UUID.randomUUID();
		var cert = new ProfileItem(UUID.randomUUID(), ProfileFields.CERTIFICATIONS, Map.of("certType", "VENTURE"),
			Map.of("issueDate", "2024-03-01", "validUntil", "2027-02-28"), "COMPANY_DOCUMENT", null, "VERIFIED", List.of(certEvidence));
		var size = new ProfileItem(UUID.randomUUID(), ProfileFields.COMPANY_SIZE, Map.of(), "SMALL", "FSC_CORP_OUTLINE", null, "VERIFIED", List.of(sizeEvidence));
		var industry = new ProfileItem(industryItem, ProfileFields.INDUSTRY_CODES, Map.of(), List.of(), "G2B_VENDOR", null, "VERIFIED", List.of(industryEvidence));
		var bare = new ProfileItem(UUID.randomUUID(), ProfileFields.COMPANY_NAME, Map.of(), "회사", "FSC_CORP_OUTLINE", null, "VERIFIED", List.of());
		var items = List.of(cert, size, industry, bare);
		assertThat(OperationalApprovedAssembler.certifications(items).getFirst().evidenceIds()).containsExactly(certEvidence);
		assertThat(OperationalApprovedAssembler.companySizeEvidence(items)).containsExactly(sizeEvidence);
		assertThat(OperationalApprovedAssembler.itemEvidence(items)).as("근거 없는 항목은 지도에 없다")
			.containsOnlyKeys(cert.itemId(), size.itemId(), industryItem).containsEntry(industryItem, List.of(industryEvidence));
	}

	@Test
	void 고정_프로필의_인증과_규모를_판정기_입력으로_읽고_모르는_날짜는_비운다() {
		var cert = new ProfileItem(UUID.randomUUID(), ProfileFields.CERTIFICATIONS, Map.of("certType", "ISO_9001", "certNo", "A-1"),
			Map.of("validFrom", "2025-01-01", "validUntil", "not-a-date", "noExpiry", true), "USER_SUPPLEMENT", null, "UNVERIFIED", List.of());
		var document = new ProfileItem(UUID.randomUUID(), ProfileFields.CERTIFICATIONS, Map.of("certType", "VENTURE"),
			Map.of("issueDate", "2024-03-01", "validUntil", "2027-02-28"), "COMPANY_DOCUMENT", null, "VERIFIED", List.of());
		var noType = new ProfileItem(UUID.randomUUID(), ProfileFields.CERTIFICATIONS, Map.of(), Map.of(), "FSC_CORP_OUTLINE", null, "VERIFIED", List.of());
		// BE1 고정 프로필에 실제로 나오는 출처 값: 회원 보완·회사 문서는 회원 입력, FSC 기업 개요는 공공
		var size = new ProfileItem(UUID.randomUUID(), ProfileFields.COMPANY_SIZE, Map.of(), "SMALL_MEDIUM", "FSC_CORP_OUTLINE", null, "VERIFIED", List.of());
		var memberSize = new ProfileItem(UUID.randomUUID(), ProfileFields.COMPANY_SIZE, Map.of(), "SMALL", "USER_SUPPLEMENT", null, "MEMBER_CONFIRMED", List.of());
		var certifications = OperationalApprovedAssembler.certifications(List.of(cert, document, noType, size));
		assertThat(certifications).hasSize(2);
		assertThat(certifications.get(1)).satisfies(c -> {
			assertThat(c.code()).isEqualTo("VENTURE");
			assertThat(c.validUntil()).isEqualTo(LocalDate.parse("2027-02-28"));
			assertThat(c.noExpiry()).as("noExpiry는 무기한일 때만 저장된다 — 칸이 없으면 false").isFalse();
			assertThat(c.memberInput()).as("회사 제출 문서는 회원 입력").isTrue();
		});
		assertThat(certifications.getFirst()).satisfies(c -> {
			assertThat(c.code()).isEqualTo("ISO_9001");
			assertThat(c.validFrom()).isEqualTo(LocalDate.parse("2025-01-01"));
			assertThat(c.validUntil()).as("형식이 틀린 날짜는 null(판정기가 판정 불가로 처리)").isNull();
			assertThat(c.noExpiry()).isTrue();
			assertThat(c.memberInput()).isTrue();
		});
		assertThat(OperationalApprovedAssembler.companySize(List.of(cert, size))).isEqualTo("SMALL_MEDIUM");
		assertThat(OperationalApprovedAssembler.sizeMemberInput(List.of(size))).isFalse();
		assertThat(OperationalApprovedAssembler.sizeMemberInput(List.of(memberSize))).as("회원 보완 규모").isTrue();
		assertThat(OperationalApprovedAssembler.companySize(List.of(cert))).isNull();
	}
}
