package a509.sai42.analysis.eligibility;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import a509.sai42.analysis.eligibility.StructuredEligibilityJudge.Basis;
import a509.sai42.analysis.eligibility.StructuredEligibilityJudge.CompanyIndustry;
import a509.sai42.analysis.eligibility.StructuredEligibilityJudge.CompanyRegion;
import a509.sai42.company.api.CompanyProfileSnapshot;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.api.ProfileItem;

/**
 * BE1 확정 프로필({@code findProfile}) 대표 항목 → 정형값 판정기 기업 쪽 입력. 값 형태:
 * <ul>
 *   <li>{@code industryCodes}: {@code [{code, name, isRepresentative, validUntil}]}(공공 나라장터) 또는 {@code [{code}]}(회원 입력)</li>
 *   <li>{@code headquartersRegion}: {@code {sidoCode, sidoName, sigunguCode, sigunguName, validFrom}}(회원 입력은 {@code sidoName} 필수)</li>
 *   <li>{@code branchRegions}: 범위 {@code {branchKey}}, 값은 본사 지역 형태 + {@code address}·{@code detail}. 값 없음(null)은 지점 없음</li>
 *   <li>{@code sanctionStatus}: {@code {sanctioned, records}}</li>
 * </ul>
 * 회원 입력({@code USER_SUPPLEMENT}·{@code COMPANY_DOCUMENT})과 공공 값을 나누고, 판정 근거 표시를 위해 쓴 항목의 {@code sourceType}을 남긴다.
 * 형식이 다른 원소는 버리되 버린 수를 남긴다(값을 지어내지 않는다).
 */
public record ProfileEligibilityInputs(List<CompanyIndustry> industries, List<CompanyRegion> regions, Boolean sanctioned,
									   List<UsedItem> usedItems, int skippedValues, SanctionStatus sanction) {

	/**
	 * 고정 프로필의 제재 이력({@code sanctionStatus.records}, BE1 11-11). 판정은 {@code from}·{@code until}·{@code progress}로
	 * 마감일 기준으로 한다({@code effective}·{@code sanctioned}는 수집일 기준 계산값이라 쓰지 않음).
	 * @param unreadable 날짜 형식이 맞지 않아 읽지 못한 원소 수(지어내지 않고 판정 불가 근거로 남김)
	 */
	public record SanctionStatus(List<SanctionRecord> records, int unreadable) {
		public SanctionStatus { records = List.copyOf(records); }
	}

	/** 제재 한 건. 날짜가 없으면 그쪽 기간 제한이 없다(BE1 수집기와 같은 해석). {@code reason}·{@code lawName}은 옛 수집분에 없을 수 있다. */
	public record SanctionRecord(String agency, LocalDate from, LocalDate until, String progress, String reason, String lawName) {}

	/** 제재 이력 칸 이전 형식(기존 호출). */
	public ProfileEligibilityInputs(List<CompanyIndustry> industries, List<CompanyRegion> regions, Boolean sanctioned,
									List<UsedItem> usedItems, int skippedValues) {
		this(industries, regions, sanctioned, usedItems, skippedValues, null);
	}

	/** 회원이 넣거나 확인한 값의 출처 유형(BE1 11-08). 나머지는 공공 수집 값이다. */
	static final Set<String> MEMBER_SOURCES = Set.of("USER_SUPPLEMENT", "COMPANY_DOCUMENT");

	/** 판정에 쓴 프로필 항목(근거 표시용). */
	public record UsedItem(String field, UUID itemId, String sourceType, Basis basis) {}

	public ProfileEligibilityInputs {
		industries = List.copyOf(industries);
		regions = List.copyOf(regions);
		usedItems = List.copyOf(usedItems);
	}

	public static ProfileEligibilityInputs from(CompanyProfileSnapshot profile) {
		Objects.requireNonNull(profile);
		List<CompanyIndustry> industries = new ArrayList<>();
		List<CompanyRegion> regions = new ArrayList<>();
		List<UsedItem> used = new ArrayList<>();
		int[] skipped = {0};

		profile.item(ProfileFields.INDUSTRY_CODES).ifPresent(item -> {
			Basis basis = basis(item);
			int before = industries.size();
			if (item.value() instanceof List<?> list) {
				for (Object element : list) {
					String code = element instanceof Map<?, ?> map ? text(map.get("code")) : null;
					Object validUntil = code == null ? null : ((Map<?, ?>) element).get("validUntil");
					if (code == null || !dateReadable(validUntil)) { skipped[0]++; continue; }
					industries.add(new CompanyIndustry(code, date(validUntil), basis));
				}
			} else if (item.value() != null) skipped[0]++;
			if (industries.size() > before) used.add(new UsedItem(item.field(), item.itemId(), item.sourceType(), basis));
		});

		profile.item(ProfileFields.HEADQUARTERS_REGION).ifPresent(item -> {
			if (region(item, true, regions, skipped)) used.add(new UsedItem(item.field(), item.itemId(), item.sourceType(), basis(item)));
		});
		for (ProfileItem item : profile.items(ProfileFields.BRANCH_REGIONS)) {
			if (item.value() == null) continue; // 지점 없음(관측상 값 없음)
			if (region(item, false, regions, skipped)) used.add(new UsedItem(item.field(), item.itemId(), item.sourceType(), basis(item)));
		}

		Boolean sanctioned = null;
		SanctionStatus sanctionStatus = null;
		var sanction = profile.item(ProfileFields.SANCTION_STATUS);
		if (sanction.isPresent()) {
			if (sanction.get().value() instanceof Map<?, ?> map && map.get("sanctioned") instanceof Boolean flag) {
				sanctioned = flag;
				sanctionStatus = sanctionStatus(map.get("records"));
				used.add(new UsedItem(sanction.get().field(), sanction.get().itemId(), sanction.get().sourceType(), basis(sanction.get())));
			} else skipped[0]++;
		}
		return new ProfileEligibilityInputs(industries, regions, sanctioned, used, skipped[0], sanctionStatus);
	}

	/**
	 * 지점은 버리지 않는다: BE1 회원 보완의 {@code branchRegions}는 {@code address}만 필수라 {@code sidoName}이
	 * 없을 수 있다. 그때는 주소 원문을 넘겨 판정기가 "시·도 이름 + 공백" 규칙으로 해석하게 하고, 주소도 없으면 이름 없는 지점으로 넘겨
	 * 판정기가 제한으로 단정하지 않고 원문 확인({@code BRANCH_REGION_UNRESOLVED})으로 두게 한다.
	 */
	private static boolean region(ProfileItem item, boolean headquarters, List<CompanyRegion> regions, int[] skipped) {
		Map<?, ?> map = item.value() instanceof Map<?, ?> m ? m : null;
		String sido = map == null ? null : text(map.get("sidoName"));
		if (sido == null && !headquarters && map != null) sido = text(map.get("address"));
		if (sido == null && headquarters) { skipped[0]++; return false; }
		if (sido == null) skipped[0]++; // 이름 없는 지점: 수는 남기되 판정에는 넘긴다
		regions.add(new CompanyRegion(sido, headquarters, basis(item)));
		return true;
	}

	/** {@code records} 원소를 읽는다. 목록이 아니면 null(판정 불가), 날짜를 못 읽는 원소는 버리고 수를 센다. */
	private static SanctionStatus sanctionStatus(Object value) {
		if (!(value instanceof List<?> list)) return null;
		List<SanctionRecord> records = new ArrayList<>();
		int unreadable = 0;
		for (Object element : list) {
			if (!(element instanceof Map<?, ?> map) || !dateReadable(map.get("from")) || !dateReadable(map.get("until"))) {
				unreadable++;
				continue;
			}
			records.add(new SanctionRecord(text(map.get("agency")), date(map.get("from")), date(map.get("until")), text(map.get("progress")),
				text(map.get("reason")), text(map.get("lawName"))));
		}
		return new SanctionStatus(records, unreadable);
	}

	static Basis basis(ProfileItem item) {
		return MEMBER_SOURCES.contains(item.sourceType()) ? Basis.USER_INPUT : Basis.PUBLIC;
	}

	private static String text(Object value) {
		return value instanceof String s && !s.isBlank() ? s.strip() : null;
	}

	/** 유효기간 없음(null·빈 값)은 원천에 기간이 없는 등록이다(판정기는 유효로 본다). */
	private static LocalDate date(Object value) {
		return value instanceof String s && !s.isBlank() ? LocalDate.parse(s.strip()) : null;
	}

	/** 형식이 맞지 않는 유효기간을 기간 없음(유효)으로 바꾸면 과대 충족이라, 그런 원소는 버리고 버린 수에 센다. */
	private static boolean dateReadable(Object value) {
		if (value == null || value instanceof String s && s.isBlank()) return true;
		if (!(value instanceof String s)) return false;
		try { LocalDate.parse(s.strip()); return true; } catch (DateTimeParseException ex) { return false; }
	}
}
