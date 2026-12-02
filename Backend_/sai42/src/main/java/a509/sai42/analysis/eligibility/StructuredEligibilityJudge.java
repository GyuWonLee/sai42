package a509.sai42.analysis.eligibility;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.region.Provinces;

/**
 * 정형값 서버 자격 판정(업종·지역·제재, 기능명세 6.2·BR-F04~F06).
 * 공고 쪽은 BE2 나라장터 정형값(면허 제한 그룹·허용 업종 코드 030, 참가 가능 지역 020 원문), 기업 쪽은 BE1 {@code findProfile} 대표 항목
 * ({@code industryCodes}, {@code headquartersRegion}·{@code branchRegions}, {@code sanctionStatus})을 받는다. 데이터 조회는 하지 않는다.
 * <ul>
 *   <li>결과가 null이면 해당 제한이 없는 공고(판정 대상 아님)다.</li>
 *   <li>"명확히 불일치"만 {@link JudgmentStatus#PARTICIPATION_RESTRICTED}다. 해석할 수 없거나 확인이 필요한 경우는 원문 확인·기업 정보 확인으로 둔다.</li>
 *   <li>{@code PUBLIC_ONLY}에서는 회원 입력 값을 쓰지 않는다.</li>
 * </ul>
 */
public final class StructuredEligibilityJudge {

	/** 판정 근거 출처. 회원 입력({@code USER_SUPPLEMENT}·{@code COMPANY_DOCUMENT} 구분은 표시용으로 호출자가 남긴다)과 공공 값을 나눈다. */
	public enum Basis { PUBLIC, USER_INPUT, NONE }

	/** @param detail 표시용 근거 값(예: 미충족 제재의 기관·기간·사유·법령). 없으면 빈 맵 */
	public record Judgment(JudgmentStatus status, String reasonCode, Basis basis, java.util.Map<String, String> detail) {
		public Judgment {
			Objects.requireNonNull(status);
			Objects.requireNonNull(reasonCode);
			Objects.requireNonNull(basis);
			detail = detail == null ? java.util.Map.of() : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(detail));
		}
		public Judgment(JudgmentStatus status, String reasonCode, Basis basis) { this(status, reasonCode, basis, null); }
	}

	// ---- 업종(면허 제한) ----

	/**
	 * 나라장터 면허 제한 그룹. 그룹 안은 OR, 그룹끼리는 AND.
	 * @param groupNo 원천 그룹 번호. 없으면 BE2가 UNKNOWN 그룹 + review_required로 둔다(null로 전달)
	 */
	public record IndustryGroup(String groupNo, boolean reviewRequired, List<IndustryItem> items) {
		public IndustryGroup { items = List.copyOf(items); }
	}

	/**
	 * @param code                030 {@code industry_code}. 형식이 달라 코드 없이 원문만 남은 행은 null·parseFailed
	 * @param mainFieldRestricted 나라장터 주력 분야 제한이 함께 걸림(BE2 11-08). 코드가 맞아도 원문 확인
	 */
	public record IndustryItem(String code, boolean parseFailed, boolean mainFieldRestricted) {
		public IndustryItem(String code, boolean parseFailed) { this(code, parseFailed, false); }
	}

	/**
	 * BE2 포트 응답 그대로 판정한다: {@code EMPTY}는 판정 대상 아님(null), {@code NOT_COLLECTED}는 원문 확인,
	 * {@code COLLECTED}인데 그룹이 없으면 백필 전이라 원문 확인. 행이 없다고 제한 없음으로 보지 않는다.
	 */
	public Judgment industry(a509.sai42.analysis.input.NoticeStructuredLimitSource.License license, List<CompanyIndustry> company,
							 DataBasis basis, LocalDate referenceDate) {
		Objects.requireNonNull(license);
		switch (license.status()) {
			case EMPTY -> { return null; }
			case NOT_COLLECTED -> { return new Judgment(JudgmentStatus.SOURCE_REVIEW_REQUIRED, "LICENSE_LIMIT_NOT_COLLECTED", Basis.NONE); }
			case COLLECTED -> {
				if (license.groups().isEmpty())
					return new Judgment(JudgmentStatus.SOURCE_REVIEW_REQUIRED, "LICENSE_LIMIT_NOT_BACKFILLED", Basis.NONE);
			}
		}
		List<IndustryGroup> groups = license.groups().stream().map(g -> new IndustryGroup(g.groupNo(), g.reviewRequired(),
			g.items().stream().map(i -> new IndustryItem(i.industryCode(), !"SUCCEEDED".equals(i.parseStatus()), i.mainFieldRestricted()))
				.toList())).toList();
		return industry(groups, company, basis, referenceDate);
	}

	/** BE2 포트 응답 그대로 판정한다: {@code EMPTY}는 null, {@code NOT_COLLECTED}·{@code COLLECTED}+빈 목록은 원문 확인. */
	public Judgment region(a509.sai42.analysis.input.NoticeStructuredLimitSource.Region region, List<CompanyRegion> company, DataBasis basis) {
		Objects.requireNonNull(region);
		switch (region.status()) {
			case EMPTY -> { return null; }
			case NOT_COLLECTED -> { return new Judgment(JudgmentStatus.SOURCE_REVIEW_REQUIRED, "REGION_LIMIT_NOT_COLLECTED", Basis.NONE); }
			case COLLECTED -> {
				if (region.names().isEmpty())
					return new Judgment(JudgmentStatus.SOURCE_REVIEW_REQUIRED, "REGION_LIMIT_NOT_BACKFILLED", Basis.NONE);
			}
		}
		return region(region.names(), company, basis);
	}

	/** @param validUntil 공공(나라장터 업체 업종)만 있다. 회원 입력은 null */
	public record CompanyIndustry(String code, LocalDate validUntil, Basis source) {
		public CompanyIndustry {
			if (code == null || code.isBlank() || source == null || source == Basis.NONE) throw new IllegalArgumentException("Industry code and source required");
		}
	}

	private final EligibilityComposer composer = new EligibilityComposer();

	public Judgment industry(List<IndustryGroup> groups, List<CompanyIndustry> company, DataBasis basis, LocalDate referenceDate) {
		Objects.requireNonNull(basis);
		if (groups == null || groups.isEmpty()) return null;
		List<CompanyIndustry> usable = usable(company, basis, CompanyIndustry::source);
		List<Judgment> results = new ArrayList<>();
		for (IndustryGroup group : groups) results.add(industryGroup(group, usable, referenceDate));
		// 업종 제한 그룹은 그중 하나만 갖추면 된다. 공고 원문 "A 또는 B 업종 등록 업체"가 그룹 두 개로 온다.
		return anyOf(results);
	}

	private Judgment industryGroup(IndustryGroup group, List<CompanyIndustry> company, LocalDate referenceDate) {
		if (group.groupNo() == null || group.reviewRequired()) return new Judgment(JudgmentStatus.SOURCE_REVIEW_REQUIRED, "LICENSE_LIMIT_REVIEW_REQUIRED", Basis.NONE);
		if (group.items().isEmpty()) return new Judgment(JudgmentStatus.SOURCE_REVIEW_REQUIRED, "LICENSE_LIMIT_UNPARSED", Basis.NONE);
		Set<String> codes = group.items().stream().filter(i -> !i.parseFailed() && i.code() != null && !i.code().isBlank())
			.map(IndustryItem::code).collect(Collectors.toSet());
		boolean unparsed = group.items().stream().anyMatch(i -> i.parseFailed() || i.code() == null || i.code().isBlank());
		Set<String> mainFieldCodes = group.items().stream().filter(IndustryItem::mainFieldRestricted).map(IndustryItem::code)
			.filter(Objects::nonNull).collect(Collectors.toSet());
		List<CompanyIndustry> publicCodes = company.stream().filter(c -> c.source() == Basis.PUBLIC).toList();
		var publicMatch = publicCodes.stream()
			.filter(c -> codes.contains(c.code()) && (c.validUntil() == null || referenceDate != null && !c.validUntil().isBefore(referenceDate))).findFirst();
		// 회원 입력 업종은 코드 형식을 강제하지 않으므로 글자 그대로 같을 때만 일치(BE1 11-08)
		var memberMatch = company.stream().filter(c -> c.source() == Basis.USER_INPUT && codes.contains(c.code())).findFirst();
		// 주력 분야 제한이 함께 걸린 업종은 코드만으로 충족이라 하지 않는다(BE2 11-08, 과대 판정 방지)
		if ((publicMatch.isPresent() && mainFieldCodes.contains(publicMatch.get().code()))
			|| (publicMatch.isEmpty() && memberMatch.isPresent() && mainFieldCodes.contains(memberMatch.get().code())))
			return new Judgment(JudgmentStatus.SOURCE_REVIEW_REQUIRED, "MAIN_FIELD_REVIEW_REQUIRED", Basis.NONE);
		if (publicMatch.isPresent()) return new Judgment(JudgmentStatus.SATISFIED, "INDUSTRY_REGISTERED", Basis.PUBLIC);
		if (memberMatch.isPresent()) return new Judgment(JudgmentStatus.SATISFIED, "INDUSTRY_USER_INPUT", Basis.USER_INPUT);
		// A matching registration with an expiry needs the notice reference date. Preserve
		// uncertainty while retaining date-independent matches and confirmed code mismatches.
		if (referenceDate == null && publicCodes.stream().anyMatch(c -> codes.contains(c.code())))
			return new Judgment(JudgmentStatus.SOURCE_REVIEW_REQUIRED, "INDUSTRY_REFERENCE_DATE_UNKNOWN", Basis.NONE);
		if (publicCodes.stream().anyMatch(c -> codes.contains(c.code())))
			return new Judgment(JudgmentStatus.ACTION_REQUIRED, "INDUSTRY_REGISTRATION_EXPIRED", Basis.PUBLIC);
		if (unparsed) return new Judgment(JudgmentStatus.SOURCE_REVIEW_REQUIRED, "LICENSE_LIMIT_UNPARSED", Basis.NONE);
		if (company.isEmpty()) return new Judgment(JudgmentStatus.COMPANY_INFO_REQUIRED, "INDUSTRY_NOT_PROVIDED", Basis.NONE);
		if (publicCodes.isEmpty()) return new Judgment(JudgmentStatus.COMPANY_INFO_REQUIRED, "INDUSTRY_UNCONFIRMED", Basis.USER_INPUT);
		return new Judgment(JudgmentStatus.PARTICIPATION_RESTRICTED, "INDUSTRY_NOT_REGISTERED", Basis.PUBLIC);
	}

	// ---- 지역 ----

	/** @param sidoName 공공은 주소 첫 단어 또는 시·도 이름, 회원 입력은 자유 입력(BE1 정규화 티켓 전) */
	public record CompanyRegion(String sidoName, boolean headquarters, Basis source) {
		public CompanyRegion {
			if (source == null || source == Basis.NONE) throw new IllegalArgumentException("Region source required");
		}
	}

	// 시·도 해석은 공용 Provinces를 쓴다. 줄임말은 해석하지 않는다(`company` 모듈이 저장 때 정식 명칭으로 맞춘다)

	public Judgment region(List<String> noticeRegionNames, List<CompanyRegion> company, DataBasis basis) {
		Objects.requireNonNull(basis);
		if (noticeRegionNames == null || noticeRegionNames.isEmpty()) return null;
		List<String> allowed = noticeRegionNames.stream().map(StructuredEligibilityJudge::province).toList();
		boolean noticeUnresolved = allowed.contains(null);
		// 공고 이름이 시·도보다 길면(시·군·구가 붙음) 시·도까지만 맞아도 충족으로 보지 않는다(BE2 11-09: 하위 지역 과대 충족 방지).
		// 시·군·구 비교는 BE1 시·도 정규화 뒤에 한다.
		List<String> wholeProvinces = noticeRegionNames.stream()
			.filter(name -> province(name) != null && isProvinceOnly(name)).map(StructuredEligibilityJudge::province).toList();
		List<CompanyRegion> usable = usable(company, basis, CompanyRegion::source);
		List<CompanyRegion> headquarters = usable.stream().filter(CompanyRegion::headquarters).toList();
		for (CompanyRegion hq : headquarters)
			if (province(hq.sidoName()) != null && wholeProvinces.contains(province(hq.sidoName())))
				return new Judgment(JudgmentStatus.SATISFIED, "REGION_WITHIN_LIMIT", hq.source());
		if (headquarters.isEmpty()) return new Judgment(JudgmentStatus.COMPANY_INFO_REQUIRED, "REGION_NOT_PROVIDED", Basis.NONE);
		if (headquarters.stream().anyMatch(hq -> province(hq.sidoName()) != null && allowed.contains(province(hq.sidoName()))))
			return new Judgment(JudgmentStatus.SOURCE_REVIEW_REQUIRED, "REGION_SUBDIVISION_REVIEW", Basis.NONE);
		// 지점 소재를 참가 자격으로 인정하는지는 공고마다 다를 수 있어 원문 확인으로 둔다
		if (usable.stream().anyMatch(r -> !r.headquarters() && province(r.sidoName()) != null && allowed.contains(province(r.sidoName()))))
			return new Judgment(JudgmentStatus.SOURCE_REVIEW_REQUIRED, "BRANCH_REGION_REVIEW", Basis.NONE);
		// BE1 시·도 정규화 전에는 이름을 해석하지 못하면 불일치로 단정하지 않는다(BR-F05 "명확히 불일치"만 제외)
		if (noticeUnresolved || headquarters.stream().anyMatch(hq -> province(hq.sidoName()) == null))
			return new Judgment(JudgmentStatus.SOURCE_REVIEW_REQUIRED, "REGION_NAME_UNRESOLVED", Basis.NONE);
		// 시·도를 알 수 없는 지점(회원 입력 주소만 있음 등)이 있으면 지역 안 지점일 수 있어 제한으로 단정하지 않는다
		if (usable.stream().anyMatch(r -> !r.headquarters() && province(r.sidoName()) == null))
			return new Judgment(JudgmentStatus.SOURCE_REVIEW_REQUIRED, "BRANCH_REGION_UNRESOLVED", Basis.NONE);
		return new Judgment(JudgmentStatus.PARTICIPATION_RESTRICTED, "REGION_OUTSIDE_LIMIT", headquarters.getFirst().source());
	}

	/** 이름이 시·도 이름(옛 이름 포함) 그 자체인지. 뒤에 시·군·구가 붙으면 false. */
	static boolean isProvinceOnly(String name) {
		return Provinces.isProvinceName(name);
	}

	/** 원문 지역 이름 → 시·도 정식 명칭. 해석할 수 없으면 null. */
	static String province(String name) {
		return Provinces.canonicalOf(name).orElse(null);
	}

	// ---- 제재 ----

	/** 효력 있는 진행 상태. 제재정지는 효력 없음, 그 밖의 값은 모르는 값이다. */
	static final Set<String> SANCTION_IN_FORCE = Set.of("제재", "제재정정", "재개");
	static final String SANCTION_SUSPENDED = "제재정지";

	/**
	 * 부정당 제재(BE1 판정 제안 수용, BE3 정리 11-11). 수집 시점의 고정 프로필 이력을 자격 기준일(등록 마감, 없으면 입찰 마감)에 맞춰 본다.
	 * <ul>
	 *   <li>제재 이력 없음(조회 결과 미수집·형식 오류) → 회사 정보 필요 {@code SANCTION_UNKNOWN}</li>
	 *   <li>기준일을 모름 → 원문 확인 {@code SANCTION_REFERENCE_DATE_UNKNOWN}</li>
	 *   <li>효력 있는 제재({@code 제재}·{@code 제재정정}·{@code 재개})의 {@code from}~{@code until} 안에 기준일 → 참가 제한 {@code SANCTIONED_AT_DEADLINE}.
	 *       날짜가 없으면 그쪽 기간 제한 없음. 미충족 이유 표시용으로 기관·기간·진행·사유({@code reason})·근거 법령({@code lawName})을 남긴다</li>
	 *   <li>참가 제한이 아닌데 모르는 진행 상태·읽지 못한 원소가 있음 → 원문 확인 {@code SANCTION_RECORD_UNREADABLE}</li>
	 *   <li>그 밖(0건 포함) → 충족 {@code NOT_SANCTIONED_AT_DEADLINE}</li>
	 * </ul>
	 * 결과는 "프로필 수집 시점까지의 제재" 기준이다(수집 뒤 새 제재는 고정 프로필에 없다). {@code effective}·{@code sanctioned}는 쓰지 않는다.
	 */
	public Judgment sanction(ProfileEligibilityInputs.SanctionStatus status, LocalDate referenceDate) {
		if (status == null) return new Judgment(JudgmentStatus.COMPANY_INFO_REQUIRED, "SANCTION_UNKNOWN", Basis.NONE);
		if (referenceDate == null) return new Judgment(JudgmentStatus.SOURCE_REVIEW_REQUIRED, "SANCTION_REFERENCE_DATE_UNKNOWN", Basis.PUBLIC);
		boolean unknown = status.unreadable() > 0;
		for (var record : status.records()) {
			if (SANCTION_SUSPENDED.equals(record.progress())) continue;
			// 진행 상태가 없거나 모르는 값이면 판정 불가(Set.of는 null 조회에서 NPE)
			if (record.progress() == null || !SANCTION_IN_FORCE.contains(record.progress())) { unknown = true; continue; }
			boolean started = record.from() == null || !referenceDate.isBefore(record.from());
			boolean notEnded = record.until() == null || !referenceDate.isAfter(record.until());
			if (started && notEnded) {
				var detail = new java.util.LinkedHashMap<String, String>();
				detail.put("agency", record.agency());
				detail.put("from", record.from() == null ? null : record.from().toString());
				detail.put("until", record.until() == null ? null : record.until().toString());
				detail.put("progress", record.progress());
				detail.put("reason", record.reason());
				detail.put("lawName", record.lawName());
				detail.put("referenceDate", referenceDate.toString());
				return new Judgment(JudgmentStatus.PARTICIPATION_RESTRICTED, "SANCTIONED_AT_DEADLINE", Basis.PUBLIC, detail);
			}
		}
		if (unknown) return new Judgment(JudgmentStatus.SOURCE_REVIEW_REQUIRED, "SANCTION_RECORD_UNREADABLE", Basis.PUBLIC);
		return new Judgment(JudgmentStatus.SATISFIED, "NOT_SANCTIONED_AT_DEADLINE", Basis.PUBLIC);
	}

	// ---- 공통 ----

	private static <T> List<T> usable(List<T> values, DataBasis basis, java.util.function.Function<T, Basis> source) {
		if (values == null) return List.of();
		return values.stream().filter(v -> basis != DataBasis.PUBLIC_ONLY || source.apply(v) == Basis.PUBLIC).toList();
	}

	/** 그룹끼리 OR: 가장 좋은 판정(EligibilityComposer OR 순서)을 대표로 쓴다. 충족이면 공공 근거를 우선 표시한다. */
	private Judgment anyOf(List<Judgment> results) {
		JudgmentStatus status = composer.combine(EligibilityComposer.Operator.OR, results.stream().map(Judgment::status).toList());
		if (status == JudgmentStatus.SATISFIED)
			return results.stream().filter(r -> r.status() == JudgmentStatus.SATISFIED)
				.min(Comparator.comparingInt((Judgment r) -> r.basis() == Basis.PUBLIC ? 0 : 1)).orElseThrow();
		return results.stream().filter(r -> r.status() == status).min(Comparator.comparing(Judgment::reasonCode)).orElseThrow();
	}
}
