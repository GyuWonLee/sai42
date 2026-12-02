package a509.sai42.company.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import a509.sai42.common.domain.DataBasis;
import a509.sai42.company.api.PerformanceRecord.AmountBasis;
import a509.sai42.company.api.PerformanceRecord.AmountScope;
import a509.sai42.company.api.PerformanceRecord.CompletionStatus;
import a509.sai42.company.api.PerformanceRecord.PartyRole;
import a509.sai42.company.api.PerformanceRecord.PerformanceType;
import a509.sai42.company.api.SourceCoverage.CollectionState;
import a509.sai42.company.api.SourceCoverage.DocumentStage;

class CompanyApiDtoTest {

	@Test
	void 연결된_회원은_CONNECTED이면서_MEMBER_또는_ADMIN이다() {
		UUID companyId = UUID.randomUUID();

		assertThat(new CurrentMembership(companyId, CompanyRole.ADMIN, ConnectionStatus.CONNECTED).isConnectedMember())
			.isTrue();
		assertThat(new CurrentMembership(companyId, CompanyRole.MEMBER, ConnectionStatus.CONNECTED).isConnectedMember())
			.isTrue();
		assertThat(new CurrentMembership(companyId, CompanyRole.ADMIN_CANDIDATE, ConnectionStatus.AFFILIATION_REQUIRED)
			.isConnectedMember()).isFalse();
		assertThat(new CurrentMembership(companyId, CompanyRole.NONE, ConnectionStatus.JOIN_APPROVAL_PENDING)
			.isConnectedMember()).isFalse();
	}

	@Test
	void 프로필_버전은_1_이상이고_항목_키로_찾을_수_있다() {
		ProfileItem name = new ProfileItem(UUID.randomUUID(), ProfileFields.COMPANY_NAME, "사이42", "FSC_CORP_OUTLINE",
			null, "PUBLIC_SOURCE_CONFIRMED", null);
		CompanyProfileSnapshot snapshot = new CompanyProfileSnapshot(UUID.randomUUID(), DataBasis.PUBLIC_ONLY,
			UUID.randomUUID(), 3, "hash-3", Instant.now(), List.of(name), null);

		assertThat(snapshot.item(ProfileFields.COMPANY_NAME)).contains(name);
		assertThat(snapshot.item(ProfileFields.EMPLOYEE_COUNT)).isEmpty();
		assertThat(name.evidenceIds()).isEmpty();
		assertThatThrownBy(() -> new CompanyProfileSnapshot(UUID.randomUUID(), DataBasis.PUBLIC_ONLY,
			UUID.randomUUID(), 0, "hash-0", Instant.now(), List.of(), List.of()))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 항목_범위는_기본_빈_맵이고_같은_항목의_범위별_값을_모두_찾는다() {
		ProfileItem name = new ProfileItem(UUID.randomUUID(), ProfileFields.COMPANY_NAME, "사이42", "FSC_CORP_OUTLINE",
			null, "PUBLIC_SOURCE_CONFIRMED", null);
		Map<String, Object> scope = new HashMap<>();
		scope.put("fiscalYear", 2025);
		scope.put("consolidation", "OFS");
		ProfileItem revenue2025 = new ProfileItem(UUID.randomUUID(), ProfileFields.ANNUAL_REVENUE, scope,
			Map.of("amount", 4_100_000_000L), "COMPANY_DOCUMENT", null, "MEMBER_CONFIRMED", null);
		ProfileItem revenue2024 = new ProfileItem(UUID.randomUUID(), ProfileFields.ANNUAL_REVENUE,
			Map.of("fiscalYear", 2024, "consolidation", "OFS"), Map.of("amount", 3_200_000_000L), "COMPANY_DOCUMENT",
			null, "MEMBER_CONFIRMED", null);
		CompanyProfileSnapshot snapshot = new CompanyProfileSnapshot(UUID.randomUUID(), DataBasis.COMPANY_SHARED,
			UUID.randomUUID(), 2, "hash-2", Instant.now(), List.of(name, revenue2025, revenue2024), null);

		assertThat(name.scope()).isEmpty();
		assertThat(snapshot.items(ProfileFields.ANNUAL_REVENUE)).containsExactly(revenue2025, revenue2024);
		assertThat(snapshot.items(ProfileFields.EMPLOYEE_COUNT)).isEmpty();
		// item(field)는 범위 없는 항목만 준다. 범위 있는 값만 있으면 첫 범위 값으로 대신하지 않는다
		assertThat(snapshot.item(ProfileFields.ANNUAL_REVENUE)).isEmpty();
		assertThat(snapshot.item(ProfileFields.COMPANY_NAME)).contains(name);
		// 범위는 키 이름순으로 고정되고, 원본을 바꿔도 따라 바뀌지 않는다
		assertThat(revenue2025.scope().keySet()).containsExactly("consolidation", "fiscalYear");
		scope.put("fiscalYear", 1999);
		assertThat(revenue2025.scope()).containsEntry("fiscalYear", 2025);
		assertThatThrownBy(() -> revenue2025.scope().put("x", 1)).isInstanceOf(UnsupportedOperationException.class);
	}

	@Test
	void 프로필_해시는_필수다() {
		assertThatThrownBy(() -> new CompanyProfileSnapshot(UUID.randomUUID(), DataBasis.PUBLIC_ONLY,
			UUID.randomUUID(), 1, " ", Instant.now(), List.of(), List.of()))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 이전_생성자는_RESOLVED_항목과_사전_버전_없는_프로필이다() {
		ProfileItem item = new ProfileItem(UUID.randomUUID(), ProfileFields.COMPANY_NAME, "기업", "FSC_CORP_OUTLINE",
			null, "PUBLIC_SOURCE_CONFIRMED", List.of());
		CompanyProfileSnapshot profile = new CompanyProfileSnapshot(UUID.randomUUID(), DataBasis.PUBLIC_ONLY,
			UUID.randomUUID(), 1, "hash", Instant.now(), List.of(item), List.of());

		assertThat(item.resolutionStatus()).isEqualTo(ProfileItem.ResolutionStatus.RESOLVED);
		assertThat(profile.profileFieldsVersion()).isNull();
		assertThat(profile.missingFields()).isEmpty();
	}

	@Test
	void 값_없음_사유는_항목과_사유가_필수이고_출처는_빈_목록이_기본이다() {
		assertThat(new MissingField(ProfileFields.EMPLOYEE_COUNT, MissingField.Reason.NO_RECORD, null).sources())
			.isEmpty();
		assertThatThrownBy(() -> new MissingField(ProfileFields.EMPLOYEE_COUNT, null, List.of()))
			.isInstanceOf(NullPointerException.class);
	}

	@Test
	void 수집_상태는_ERD_d_collection_state와_같고_문서_단계는_기업_문서에만_쓴다() {
		assertThat(CollectionState.values()).extracting(Enum::name)
			.containsExactly("NOT_COLLECTED", "FAILED", "PARTIAL", "SUCCEEDED", "NOT_APPLICABLE");

		new SourceCoverage(SourceCoverage.COMPANY_DOCUMENT, CollectionState.PARTIAL, Instant.now(), "1건 실패",
			List.of("document:" + UUID.randomUUID()), DocumentStage.EXTRACTED, null);
		assertThatThrownBy(() -> new SourceCoverage("G2B_CONTRACT", CollectionState.SUCCEEDED, Instant.now(), null,
			null, DocumentStage.ADOPTED, null)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new SourceCoverage("G2B_CONTRACT", CollectionState.NOT_COLLECTED, Instant.now(),
			null, null, null, null)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 부분_완료만_미완료_하위_범위를_가지며_부분_완료면_필수다() {
		assertThatThrownBy(() -> new SourceCoverage("G2B_CONTRACT", CollectionState.PARTIAL, Instant.now(), "일부 실패",
			List.of(), null, null)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new SourceCoverage("G2B_CONTRACT", CollectionState.SUCCEEDED, Instant.now(), null,
			List.of("year:2024"), null, null)).isInstanceOf(IllegalArgumentException.class);
		assertThat(new SourceCoverage("G2B_CONTRACT", CollectionState.PARTIAL, Instant.now(), "2024년 조회 실패",
			List.of("year:2024"), null, null).incompleteScopes()).containsExactly("year:2024");
	}

	@Test
	void 미완료_범위는_연도_기간_문서_형식만_허용한다() {
		String documentScope = "document:" + UUID.randomUUID();
		assertThat(partial("year:2024", "period:2024-01-01/2024-01-31", "period:2024-02-01/2024-02-01",
			documentScope).incompleteScopes()).hasSize(4);

		for (String invalid : List.of("", " ", "2024", "year:", "year:24", "period:2024-02-01/2024-01-31",
			"period:2024-02-30/2024-03-01", "period:2024-01-01", "document:1",
			"document:" + UUID.randomUUID().toString().toUpperCase(), "page:3", "YEAR:2024")) {
			assertThatThrownBy(() -> partial(invalid)).as(invalid).isInstanceOf(IllegalArgumentException.class);
		}
		assertThatThrownBy(() -> partial("year:2024", "year:2024")).isInstanceOf(IllegalArgumentException.class);
	}

	private static SourceCoverage partial(String... scopes) {
		return new SourceCoverage("G2B_CONTRACT", CollectionState.PARTIAL, Instant.now(), "일부 조회 실패",
			List.of(scopes), null, null);
	}

	@Test
	void 원천_상태는_055_사전이고_조회_상태는_BLOCKED와_NOT_FOUND를_더한다() {
		assertThat(EvidenceAvailability.SourceStatus.values()).extracting(Enum::name)
			.containsExactly("AVAILABLE", "EXPIRED", "WITHDRAWN", "SOURCE_DELETED");
		assertThat(EvidenceAvailability.Status.values()).extracting(Enum::name)
			.containsExactly("AVAILABLE", "BLOCKED", "EXPIRED", "WITHDRAWN", "SOURCE_DELETED", "NOT_FOUND");
	}

	@Test
	void 조회_상태와_원천_상태의_조합을_검증한다() {
		UUID id = UUID.randomUUID();
		assertThat(new EvidenceAvailability(id, EvidenceAvailability.Status.AVAILABLE,
			EvidenceAvailability.SourceStatus.AVAILABLE, null).usable()).isTrue();
		assertThat(new EvidenceAvailability(id, EvidenceAvailability.Status.BLOCKED,
			EvidenceAvailability.SourceStatus.AVAILABLE, "문서 삭제").usable()).isFalse();
		assertThat(new EvidenceAvailability(id, EvidenceAvailability.Status.SOURCE_DELETED,
			EvidenceAvailability.SourceStatus.SOURCE_DELETED, "원천 삭제").usable()).isFalse();

		// AVAILABLE에 사유, BLOCKED에 사유 없음·원천 비AVAILABLE, NOT_FOUND에 원천 상태, 원천 상태 불일치
		assertThatThrownBy(() -> new EvidenceAvailability(id, EvidenceAvailability.Status.AVAILABLE,
			EvidenceAvailability.SourceStatus.AVAILABLE, "사유")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new EvidenceAvailability(id, EvidenceAvailability.Status.BLOCKED,
			EvidenceAvailability.SourceStatus.AVAILABLE, null)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new EvidenceAvailability(id, EvidenceAvailability.Status.BLOCKED,
			EvidenceAvailability.SourceStatus.EXPIRED, "만료")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new EvidenceAvailability(id, EvidenceAvailability.Status.NOT_FOUND,
			EvidenceAvailability.SourceStatus.AVAILABLE, null)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new EvidenceAvailability(id, EvidenceAvailability.Status.EXPIRED,
			EvidenceAvailability.SourceStatus.WITHDRAWN, "만료")).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 수행_이력_스냅샷은_출처가_중복되지_않는다() {
		Instant basisAt = Instant.parse("2026-10-27T00:00:00Z");
		SourceCoverage contract = new SourceCoverage("G2B_CONTRACT", CollectionState.SUCCEEDED, basisAt, null,
			null, null, null);

		PerformanceSnapshot snapshot = new PerformanceSnapshot(UUID.randomUUID(), DataBasis.COMPANY_SHARED,
			UUID.randomUUID(), 2, basisAt, null, List.of(contract));
		assertThat(snapshot.records()).isEmpty();
		assertThatThrownBy(() -> new PerformanceSnapshot(UUID.randomUUID(), DataBasis.COMPANY_SHARED,
			UUID.randomUUID(), 2, basisAt, List.of(), List.of(contract, contract)))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 고정_버전_스냅샷은_기준_시각_이후의_수집과_재시도를_담지_않는다() {
		Instant basisAt = Instant.parse("2026-10-27T00:00:00Z");
		SourceCoverage lateCollect = new SourceCoverage("G2B_CONTRACT", CollectionState.SUCCEEDED,
			basisAt.plusSeconds(1), null, null, null, null);
		SourceCoverage lateAttempt = new SourceCoverage("G2B_CONTRACT", CollectionState.SUCCEEDED, basisAt, null,
			null, null, new SourceCoverage.Attempt(basisAt.plusSeconds(60), CollectionState.FAILED, "재시도 실패"));

		for (SourceCoverage coverage : List.of(lateCollect, lateAttempt)) {
			assertThatThrownBy(() -> new PerformanceSnapshot(UUID.randomUUID(), DataBasis.COMPANY_SHARED,
				UUID.randomUUID(), 2, basisAt, List.of(), List.of(coverage)))
				.isInstanceOf(IllegalArgumentException.class);
		}
	}

	@Test
	void 수행_이력의_출처는_모두_수집_상태에_있어야_한다() {
		Instant basisAt = Instant.parse("2026-10-27T00:00:00Z");
		PerformanceRecord supplement = new PerformanceRecord(UUID.randomUUID(), PerformanceType.OTHER_PROJECT,
			"민간 챗봇", null, null, null, null, null, "USER_SUPPLEMENT", "MEMBER_CONFIRMED");
		SourceCoverage contractOnly = new SourceCoverage("G2B_CONTRACT", CollectionState.SUCCEEDED, basisAt, null,
			null, null, null);

		assertThatThrownBy(() -> new PerformanceSnapshot(UUID.randomUUID(), DataBasis.COMPANY_SHARED,
			UUID.randomUUID(), 2, basisAt, List.of(supplement), List.of(contractOnly)))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 금액이_있으면_통화는_기본_KRW다() {
		PerformanceRecord record = new PerformanceRecord(UUID.randomUUID(), PerformanceType.PROCUREMENT_CONTRACT,
			"데이터 구축 용역", "조달청", 120_000_000L, null, null, null, "G2B_CONTRACT", "PUBLIC_SOURCE_CONFIRMED");

		assertThat(record.currency()).isEqualTo("KRW");
	}

	@Test
	void 기존_형식으로_만든_수행_이력의_금액은_귀속_정보가_없어_비교에_쓰지_않는다() {
		PerformanceRecord record = new PerformanceRecord(UUID.randomUUID(), PerformanceType.PROCUREMENT_CONTRACT,
			"데이터 구축 용역", "조달청", 120_000_000L, null, null, null, "G2B_CONTRACT", "PUBLIC_SOURCE_CONFIRMED");

		assertThat(record.amountScope()).isEqualTo(AmountScope.UNKNOWN);
		assertThat(record.amountBasis()).isEqualTo(AmountBasis.NONE);
		assertThat(record.partyRole()).isNull();
		assertThat(record.shareRate()).isNull();
	}

	@Test
	void 공동수급_지분율_계산_금액은_기업_귀속_금액이다() {
		PerformanceRecord record = amountRecord(320_000_000L, PartyRole.JOINT_MEMBER, new BigDecimal("40"),
			AmountScope.COMPANY_SHARE, AmountBasis.COMPUTED_FROM_SHARE);

		assertThat(record.amountScope()).isEqualTo(AmountScope.COMPANY_SHARE);
		assertThat(record.shareRate()).isEqualByComparingTo("40");
	}

	@Test
	void 금액_귀속_정보의_모순_조합은_거절한다() {
		// 지분율 범위(0~100 %)
		assertThatThrownBy(() -> amountRecord(1L, PartyRole.JOINT_MEMBER, new BigDecimal("100.5"),
			AmountScope.COMPANY_SHARE, AmountBasis.SOURCE_STATED)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> amountRecord(1L, PartyRole.JOINT_MEMBER, new BigDecimal("-1"),
			AmountScope.COMPANY_SHARE, AmountBasis.SOURCE_STATED)).isInstanceOf(IllegalArgumentException.class);
		// 근거 없는 금액을 기업 몫으로 표시
		assertThatThrownBy(() -> amountRecord(1L, null, null, AmountScope.COMPANY_SHARE, AmountBasis.NONE))
			.isInstanceOf(IllegalArgumentException.class);
		// 근거가 있는데 금액 없음
		assertThatThrownBy(() -> amountRecord(null, null, null, AmountScope.TOTAL_CONTRACT, AmountBasis.SOURCE_STATED))
			.isInstanceOf(IllegalArgumentException.class);
		// 지분율 계산인데 지분율 없음·기업 몫이 아님
		assertThatThrownBy(() -> amountRecord(1L, PartyRole.JOINT_MEMBER, null, AmountScope.COMPANY_SHARE,
			AmountBasis.COMPUTED_FROM_SHARE)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> amountRecord(1L, PartyRole.JOINT_MEMBER, new BigDecimal("40"),
			AmountScope.TOTAL_CONTRACT, AmountBasis.COMPUTED_FROM_SHARE)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 지분율_0은_미확정과_다른_확인된_값이다() {
		PerformanceRecord record = amountRecord(800_000_000L, PartyRole.SUBCONTRACTOR, BigDecimal.ZERO,
			AmountScope.TOTAL_CONTRACT, AmountBasis.SOURCE_STATED);

		assertThat(record.shareRate()).isNotNull().isEqualByComparingTo("0");
	}

	@Test
	void 음수_금액과_소수_7자리_지분율과_근거_메타데이터_없는_금액은_거절한다() {
		assertThatThrownBy(() -> amountRecord(-1L, null, null, AmountScope.TOTAL_CONTRACT, AmountBasis.SOURCE_STATED))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> amountRecord(1L, PartyRole.JOINT_MEMBER, new BigDecimal("33.3333333"),
			AmountScope.TOTAL_CONTRACT, AmountBasis.SOURCE_STATED)).isInstanceOf(IllegalArgumentException.class);
		// 소수 6자리와 뒤쪽 0은 허용
		amountRecord(1L, PartyRole.JOINT_MEMBER, new BigDecimal("33.3333330"), AmountScope.TOTAL_CONTRACT,
			AmountBasis.SOURCE_STATED);
		assertThatThrownBy(() -> new PerformanceRecord(UUID.randomUUID(), PerformanceType.PROCUREMENT_CONTRACT,
			"데이터 구축 용역", "조달청", 1L, null, null, null, "G2B_CONTRACT", "PUBLIC_SOURCE_CONFIRMED", null, null,
			AmountScope.TOTAL_CONTRACT, AmountBasis.SOURCE_STATED, null, null, List.of()))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 수행_이력_근거는_056_ID_목록이고_기존_형식은_빈_목록이다() {
		UUID evidenceId = UUID.randomUUID();
		PerformanceRecord withEvidence = new PerformanceRecord(UUID.randomUUID(), PerformanceType.PROCUREMENT_CONTRACT,
			"데이터 구축 용역", "조달청", 1L, null, null, null, "G2B_CONTRACT", "PUBLIC_SOURCE_CONFIRMED", null, null,
			AmountScope.TOTAL_CONTRACT, AmountBasis.SOURCE_STATED, "G2B_CONTRACT", Instant.now(), List.of(evidenceId));
		PerformanceRecord legacy = new PerformanceRecord(UUID.randomUUID(), PerformanceType.PROCUREMENT_CONTRACT,
			"데이터 구축 용역", "조달청", 1L, null, null, null, "G2B_CONTRACT", "PUBLIC_SOURCE_CONFIRMED");

		assertThat(withEvidence.evidenceIds()).containsExactly(evidenceId);
		assertThat(legacy.evidenceIds()).isEmpty();
	}

	@Test
	void 계약일과_완료_정보는_기존_형식에서_비어_있고_완료일은_완료일_때만_있다() {
		PerformanceRecord legacy = amountRecord(1L, null, null, AmountScope.TOTAL_CONTRACT, AmountBasis.SOURCE_STATED);
		assertThat(legacy.contractDate()).isNull();
		assertThat(legacy.completionStatus()).isNull();
		assertThat(legacy.completedDate()).isNull();

		PerformanceRecord completed = completion(CompletionStatus.COMPLETED, LocalDate.of(2025, 12, 31));
		assertThat(completed.withEvidence(List.of(UUID.randomUUID()), null))
			.extracting(PerformanceRecord::contractDate, PerformanceRecord::completionStatus,
				PerformanceRecord::completedDate)
			.containsExactly(LocalDate.of(2025, 3, 2), CompletionStatus.COMPLETED, LocalDate.of(2025, 12, 31));
		completion(CompletionStatus.IN_PROGRESS, null);
		assertThatThrownBy(() -> completion(CompletionStatus.IN_PROGRESS, LocalDate.of(2025, 12, 31)))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> completion(null, LocalDate.of(2025, 12, 31)))
			.isInstanceOf(IllegalArgumentException.class);
	}

	private static PerformanceRecord completion(CompletionStatus status, LocalDate completedDate) {
		return new PerformanceRecord(UUID.randomUUID(), PerformanceType.OTHER_PROJECT, "구축 사업", "발주처", null, null,
			null, null, "USER_SUPPLEMENT", "MEMBER_CONFIRMED", null, null, AmountScope.UNKNOWN, AmountBasis.NONE, null,
			null, List.of(), null, null, null, null, LocalDate.of(2025, 3, 2), status, completedDate);
	}

	private static PerformanceRecord amountRecord(Long amount, PartyRole partyRole, BigDecimal shareRate,
		AmountScope scope, AmountBasis basis) {
		return new PerformanceRecord(UUID.randomUUID(), PerformanceType.PROCUREMENT_CONTRACT, "데이터 구축 용역", "조달청",
			amount, null, null, null, "G2B_CONTRACT", "PUBLIC_SOURCE_CONFIRMED", partyRole, shareRate, scope, basis,
			amount == null ? null : "G2B_CONTRACT", amount == null ? null : Instant.now(), List.of());
	}
}
