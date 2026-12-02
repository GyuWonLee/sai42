package a509.sai42.company.api;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 기업 수행 이력 한 건(조달 계약·낙찰, R&amp;D 과제 등). 과제 단위로 묶은 값이다(연도별 행 중복 없음).
 *
 * <p>금액 소비 기준. SINGLE 문맥은 다른 기업 몫을 합산하지 않는다.
 * <ul>
 *   <li>{@link AmountScope#COMPANY_SHARE}: 확인된 기업 귀속 금액. 지분율을 다시 곱하지 않는다</li>
 *   <li>{@link AmountScope#TOTAL_CONTRACT}: 전체 계약 금액. 그대로 이 기업 실적 금액으로 쓰지 않는다</li>
 *   <li>{@link AmountScope#UNKNOWN}: 귀속 금액이 필요한 비교에는 쓰지 않는다(제목·기간 등 다른 정보는 사용 가능)</li>
 * </ul>
 * 원문에 적힌 귀속 금액({@link AmountBasis#SOURCE_STATED})이 지분율 계산값보다 우선한다. 지분율 계산은 검증된(VERIFIED) 지분율만 쓴다.
 * 원문 금액과 계산값의 차이는 원 미만을 버리기 전 값으로 비교하고, 1원을 넘게 다르면 `company` 모듈이 amountScope=UNKNOWN·
 * verificationStatus=UNVERIFIED로 내려 보낸다(산출은 프로필 자동 구축에서 구현).
 *
 * @param recordId           ERD 089 company_projects 등 원장 행 ID
 * @param agencyName         발주·전문기관 이름. 모르면 null
 * @param amount             금액(원 단위 정수, 원 미만 버림). 모르면 null. 의미는 amountScope로 판단한다
 * @param currency           금액 통화. amount가 있으면 KRW
 * @param sourceType         출처 유형. 예: G2B_CONTRACT, G2B_AWARD, NTIS_PROJECT, USER_SUPPLEMENT
 * @param verificationStatus 검증 상태. 예: PUBLIC_SOURCE_CONFIRMED, MEMBER_CONFIRMED, UNVERIFIED
 * @param partyRole          계약 참여 형태(ERD 069 party_role). 모르면 null. 이것만으로 amountScope를 추정하지 않는다
 * @param shareRate          지분율(0~100 %, ERD 069 share_rate). null은 미확정, 0은 확인된 0%
 * @param amountScope        amount가 전체 계약 금액인지 기업 귀속 금액인지(ERD 089 amount_scope)
 * @param amountBasis        amount를 만든 방식
 * @param amountSourceType   amount 산출에 쓴 원천 유형. 금액 근거가 있으면 필수
 * @param amountBasisAt      amount 산출 기준 시각. 금액 근거가 있으면 필수
 * @param evidenceIds        이 수행 이력의 근거(056 company_profile_revision_evidence ID, findEvidenceAvailability 입력과 같음). 없으면 빈 목록
 * @param linkStatus         NTIS 연속 과제 연결 상태. NTIS 외 실적은 null
 * @param completeness       금액 합산 완전성. NTIS 외 실적은 null
 * @param periodStatus       총 기간 기준 진행 상태(실제 완료 여부 아님). NTIS 외 실적은 null
 * @param amountComposition  금액 구성(연도별 원문 행·보류 사유). NTIS 외 실적은 null. amountBasis가 NONE이어도 있을 수 있다
 * @param contractDate       실제 계약 체결일(조달 계약 체결일, 회원 입력). 낙찰만 있으면 낙찰일로 대신하지 않고 null이다(010 계약 기준 판정)
 * @param completionStatus   수행 완료 상태(회원 입력·문서 확인 값만). 공공 출처는 수집 시점 추정이라 넣지 않고 null이다
 * @param completedDate      실제 완료일. completionStatus가 COMPLETED일 때만 있다. 계약기간 endDate로 채우지 않는다
 * @param research           NTIS 과제의 연구 목표·내용·키워드(과업 적합도 실적 설명용). NTIS 외 실적이나 값이 하나도 없으면 null
 * @param agencyKind         agencyName을 고른 원천 칸(NTIS 실적만). 조달·회원 실적은 null
 */
public record PerformanceRecord(
	UUID recordId,
	PerformanceType type,
	String title,
	String agencyName,
	Long amount,
	String currency,
	LocalDate startDate,
	LocalDate endDate,
	String sourceType,
	String verificationStatus,
	PartyRole partyRole,
	BigDecimal shareRate,
	AmountScope amountScope,
	AmountBasis amountBasis,
	String amountSourceType,
	Instant amountBasisAt,
	List<UUID> evidenceIds,
	LinkStatus linkStatus,
	Completeness completeness,
	PeriodStatus periodStatus,
	AmountComposition amountComposition,
	LocalDate contractDate,
	CompletionStatus completionStatus,
	LocalDate completedDate,
	ResearchDetails research,
	AgencyKind agencyKind
) {

	private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
	private static final int SHARE_RATE_SCALE = 6;

	public PerformanceRecord {
		Objects.requireNonNull(recordId, "recordId");
		Objects.requireNonNull(type, "type");
		Objects.requireNonNull(title, "title");
		Objects.requireNonNull(sourceType, "sourceType");
		Objects.requireNonNull(verificationStatus, "verificationStatus");
		Objects.requireNonNull(amountScope, "amountScope");
		Objects.requireNonNull(amountBasis, "amountBasis");
		if (amount != null && currency == null) {
			currency = "KRW";
		}
		if (amount != null && amount < 0) {
			throw new IllegalArgumentException("amount는 0 이상이어야 합니다.");
		}
		if (shareRate != null && !validShareRate(shareRate)) {
			throw new IllegalArgumentException("shareRate는 0~100(%), 소수 6자리까지입니다(ERD 069 numeric(12,6)).");
		}
		if (amountBasis == AmountBasis.NONE && amountScope != AmountScope.UNKNOWN) {
			throw new IllegalArgumentException("금액 근거가 없으면 amountScope는 UNKNOWN이어야 합니다.");
		}
		if (amountBasis != AmountBasis.NONE
			&& (amount == null || amountSourceType == null || amountSourceType.isBlank() || amountBasisAt == null)) {
			throw new IllegalArgumentException("금액 근거가 있으면 amount·amountSourceType·amountBasisAt이 필요합니다.");
		}
		if (amountBasis == AmountBasis.COMPUTED_FROM_SHARE
			&& (shareRate == null || amountScope != AmountScope.COMPANY_SHARE)) {
			throw new IllegalArgumentException("지분율 계산 금액은 지분율이 있고 amountScope가 COMPANY_SHARE여야 합니다.");
		}
		if (amountBasis == AmountBasis.SUM_OF_YEARLY_AMOUNTS
			&& (amountComposition == null || amountScope != AmountScope.TOTAL_CONTRACT)) {
			throw new IllegalArgumentException("연도별 합계 금액은 amountComposition이 있고 amountScope가 TOTAL_CONTRACT여야 합니다.");
		}
		if (completedDate != null && completionStatus != CompletionStatus.COMPLETED) {
			throw new IllegalArgumentException("완료일은 completionStatus가 COMPLETED일 때만 있습니다.");
		}
		evidenceIds = evidenceIds == null ? List.of() : List.copyOf(evidenceIds);
	}

	/**
	 * 연구 정보·기관 종류가 없는 형식(계약일·완료 정보까지).
	 */
	public PerformanceRecord(UUID recordId, PerformanceType type, String title, String agencyName, Long amount,
		String currency, LocalDate startDate, LocalDate endDate, String sourceType, String verificationStatus,
		PartyRole partyRole, BigDecimal shareRate, AmountScope amountScope, AmountBasis amountBasis,
		String amountSourceType, Instant amountBasisAt, List<UUID> evidenceIds, LinkStatus linkStatus,
		Completeness completeness, PeriodStatus periodStatus, AmountComposition amountComposition,
		LocalDate contractDate, CompletionStatus completionStatus, LocalDate completedDate) {
		this(recordId, type, title, agencyName, amount, currency, startDate, endDate, sourceType, verificationStatus,
			partyRole, shareRate, amountScope, amountBasis, amountSourceType, amountBasisAt, evidenceIds, linkStatus,
			completeness, periodStatus, amountComposition, contractDate, completionStatus, completedDate, null, null);
	}

	/**
	 * 계약일·완료 정보가 없는 형식(NTIS 연속 과제 필드까지).
	 */
	public PerformanceRecord(UUID recordId, PerformanceType type, String title, String agencyName, Long amount,
		String currency, LocalDate startDate, LocalDate endDate, String sourceType, String verificationStatus,
		PartyRole partyRole, BigDecimal shareRate, AmountScope amountScope, AmountBasis amountBasis,
		String amountSourceType, Instant amountBasisAt, List<UUID> evidenceIds, LinkStatus linkStatus,
		Completeness completeness, PeriodStatus periodStatus, AmountComposition amountComposition) {
		this(recordId, type, title, agencyName, amount, currency, startDate, endDate, sourceType, verificationStatus,
			partyRole, shareRate, amountScope, amountBasis, amountSourceType, amountBasisAt, evidenceIds, linkStatus,
			completeness, periodStatus, amountComposition, null, null, null);
	}

	/**
	 * 지분율로 쓸 수 있는 값인지(0~100 %, 소수 6자리까지, ERD 069 numeric(12,6)). 회원 입력 검사도 이 기준을 쓴다.
	 */
	public static boolean validShareRate(BigDecimal shareRate) {
		return shareRate.signum() >= 0 && shareRate.compareTo(HUNDRED) <= 0
			&& shareRate.stripTrailingZeros().scale() <= SHARE_RATE_SCALE;
	}

	/**
	 * 연속 과제 정보가 없는 형식(조달·회원 입력 실적).
	 */
	public PerformanceRecord(UUID recordId, PerformanceType type, String title, String agencyName, Long amount,
		String currency, LocalDate startDate, LocalDate endDate, String sourceType, String verificationStatus,
		PartyRole partyRole, BigDecimal shareRate, AmountScope amountScope, AmountBasis amountBasis,
		String amountSourceType, Instant amountBasisAt, List<UUID> evidenceIds) {
		this(recordId, type, title, agencyName, amount, currency, startDate, endDate, sourceType, verificationStatus,
			partyRole, shareRate, amountScope, amountBasis, amountSourceType, amountBasisAt, evidenceIds, null, null,
			null, null);
	}

	/**
	 * 근거만 바꾼 사본(확정 때 버전별 근거를 붙인다).
	 */
	public PerformanceRecord withEvidence(List<UUID> evidenceIds, AmountComposition amountComposition) {
		return new PerformanceRecord(recordId, type, title, agencyName, amount, currency, startDate, endDate, sourceType,
			verificationStatus, partyRole, shareRate, amountScope, amountBasis, amountSourceType, amountBasisAt,
			evidenceIds, linkStatus, completeness, periodStatus, amountComposition, contractDate, completionStatus,
			completedDate, research, agencyKind);
	}

	/**
	 * 금액 귀속 정보가 아직 없는 기존 형식. 금액은 비교에 쓰지 않도록 UNKNOWN·NONE으로 둔다.
	 */
	public PerformanceRecord(UUID recordId, PerformanceType type, String title, String agencyName, Long amount,
		String currency, LocalDate startDate, LocalDate endDate, String sourceType, String verificationStatus) {
		this(recordId, type, title, agencyName, amount, currency, startDate, endDate, sourceType, verificationStatus,
			null, null, AmountScope.UNKNOWN, AmountBasis.NONE, null, null, List.of());
	}

	public enum PerformanceType {
		PROCUREMENT_CONTRACT,
		PROCUREMENT_AWARD,
		RND_PROJECT,
		OTHER_PROJECT
	}

	/**
	 * 계약 참여 형태(ERD 069 d_company_contract_relations_party_role).
	 */
	public enum PartyRole {
		SOLE,
		JOINT_LEAD,
		JOINT_MEMBER,
		SUBCONTRACTOR
	}

	/**
	 * 금액 범위(ERD 089 d_company_projects_amount_scope).
	 */
	public enum AmountScope {
		TOTAL_CONTRACT,
		COMPANY_SHARE,
		UNKNOWN
	}

	public enum AmountBasis {
		// 원문에 이 기업 몫(또는 단독 계약 금액)이 적혀 있음
		SOURCE_STATED,
		// 전체 금액 × 검증된 지분율
		COMPUTED_FROM_SHARE,
		// 연도별 금액의 합(NTIS 연속 과제, 1개 연도도 같음). amountScope는 TOTAL_CONTRACT
		SUM_OF_YEARLY_AMOUNTS,
		// 산출 불가
		NONE
	}

	/**
	 * NTIS 연속 과제 연결 상태.
	 */
	public enum LinkStatus {
		// 연결 정보로 묶음(행마다 연결 집합이 같음)
		LINKED,
		// 연결 정보 없음, 같은 과제명·총 기간인 다른 행 없음
		SINGLE,
		// 연결 없이 과제명·총 기간이 같은 행이 여럿(묶지 않음)
		POSSIBLE_DUPLICATE,
		// 행마다 연결 집합이 다르거나 기존 묶음 과제 여럿과 겹침
		CONFLICT,
		// 연결 범위를 확인할 수 없음(연결 있는 행과 없는 행이 섞임)
		UNKNOWN
	}

	public enum Completeness {
		// 연결 집합 전체 수신 + 모든 행 금액 확인 + 총 기간 종료(진행 중이면 남은 연도가 있어 COMPLETE가 아니다)
		COMPLETE,
		// 일부 연도 미수신, 일부 행 금액 누락, 또는 총 기간이 끝나지 않음(확인된 부분 합계, 금액이 하나도 없으면 amount null)
		PARTIAL,
		// 보류(holdReasons 있음)
		UNKNOWN
	}

	/**
	 * 수행 완료 상태(010 완료 기준 판정). 모르면 null이다.
	 */
	public enum CompletionStatus {
		IN_PROGRESS,
		COMPLETED,
		STOPPED
	}

	/**
	 * agencyName을 고른 NTIS 원천 칸. 전문기관(OrderAgency)이 없으면 관리기관(ManageAgency), 그것도 없으면 부처(Ministry)다.
	 */
	public enum AgencyKind {
		ORDER_AGENCY,
		MANAGING_AGENCY,
		MINISTRY
	}

	/**
	 * NTIS 과제의 연구 정보(과제 검색 응답의 Goal·Abstract Full, Keyword). 원천은 약 200자에서 잘리고 끝에 "..."가 붙는데,
	 * 끝 표시는 떼고 잘렸는지를 따로 둔다.
	 *
	 * @param goal             연구 목표. 없으면 null
	 * @param goalTruncated    원천에서 연구 목표가 잘렸으면 true
	 * @param summary          연구 내용 요약. 없으면 null
	 * @param summaryTruncated 원천에서 요약이 잘렸으면 true
	 * @param keywords         키워드(국문 다음 영문, 원천 순서). 없으면 빈 목록
	 */
	public record ResearchDetails(String goal, boolean goalTruncated, String summary, boolean summaryTruncated,
		List<String> keywords) {

		public ResearchDetails {
			keywords = keywords == null ? List.of() : List.copyOf(keywords);
		}

		/** 확정 해시에 넣는 글(값이 같으면 같다). */
		public String hashText() {
			return goal + "\t" + goalTruncated + "\t" + summary + "\t" + summaryTruncated + "\t" + keywords;
		}
	}

	public enum PeriodStatus {
		// 총 종료일 경과
		PERIOD_ENDED,
		IN_PROGRESS,
		UNKNOWN
	}

	/**
	 * 금액 산출 보류 사유. 하나라도 있으면 amount null·amountBasis NONE이다.
	 */
	public enum HoldReason {
		// 금액 단위 미확인(정의만, 현재 NTIS TotalFunds는 원 단위 확인됨)
		UNIT_UNVERIFIED,
		// 기준년도 기간이 없는 행이 있음
		PERIOD_UNKNOWN,
		// 기준년도 기간이 겹치는 행이 있음
		PERIOD_OVERLAP,
		// 같은 과제번호가 다른 값으로 여러 번 옴
		OBSERVATION_CONFLICT,
		// 같은 기준년도에 다른 과제번호 행이 여럿(총계·세부 관계를 알 수 없어 합산 안 함)
		SAME_YEAR_MULTIPLE_ROWS,
		// 연결 상태가 LINKED가 아니라 합산 범위를 확인할 수 없음
		LINK_SCOPE_UNKNOWN
	}

	/**
	 * 금액 구성.
	 *
	 * @param linkedProjectNumbers  연결된 과제번호 전체(받지 못한 번호 포함)
	 * @param lines                 받은 연도별 행(기준년도·과제번호 순)
	 * @param missingProjectNumbers 연결됐지만 받지 못한 과제번호
	 * @param computedAt            산출 시각(수집 시각)
	 */
	public record AmountComposition(List<String> linkedProjectNumbers, List<AmountLine> lines,
									List<String> missingProjectNumbers, Completeness completeness, Instant computedAt,
									List<HoldReason> holdReasons) {

		public AmountComposition {
			linkedProjectNumbers = linkedProjectNumbers == null ? List.of() : List.copyOf(linkedProjectNumbers);
			lines = lines == null ? List.of() : List.copyOf(lines);
			missingProjectNumbers = missingProjectNumbers == null ? List.of() : List.copyOf(missingProjectNumbers);
			holdReasons = holdReasons == null ? List.of() : List.copyOf(holdReasons);
		}

		/**
		 * 프로필 해시에 넣는 값. 산출·수집 시각(computedAt·observedAt)과 근거 ID는 다시 수집하거나 확정할 때마다 바뀌어 넣지 않는다.
		 */
		public String hashText() {
			StringBuilder text = new StringBuilder().append(linkedProjectNumbers).append('\t')
				.append(missingProjectNumbers).append('\t').append(completeness).append('\t').append(holdReasons);
			lines.forEach(line -> text.append('\t').append(line.projectNumber()).append(',').append(line.projectYear())
				.append(',').append(line.periodStart()).append(',').append(line.periodEnd()).append(',')
				.append(line.amount()).append(',').append(line.currency()).append(',').append(line.unit()));
			return text.toString();
		}

		public AmountComposition withLines(List<AmountLine> lines) {
			return new AmountComposition(linkedProjectNumbers, lines, missingProjectNumbers, completeness, computedAt,
				holdReasons);
		}
	}

	/**
	 * 연도별 원문 행 1건.
	 *
	 * @param amount     그 기준년도 금액(원, TotalFunds). 없으면 null
	 * @param unit       금액 단위(WON)
	 * @param observedAt 그 행을 받은 시각
	 * @param evidenceId 그 행의 근거(056 ID). 확정 전에는 null
	 */
	public record AmountLine(String projectNumber, int projectYear, LocalDate periodStart, LocalDate periodEnd,
							 Long amount, String currency, String unit, Instant observedAt, UUID evidenceId) {

		public AmountLine withEvidenceId(UUID evidenceId) {
			return new AmountLine(projectNumber, projectYear, periodStart, periodEnd, amount, currency, unit, observedAt,
				evidenceId);
		}
	}
}
