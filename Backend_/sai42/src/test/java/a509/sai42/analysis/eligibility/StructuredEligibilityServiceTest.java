package a509.sai42.analysis.eligibility;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import a509.sai42.analysis.eligibility.StructuredEligibilityJudge.Basis;
import a509.sai42.analysis.input.NoticeStructuredLimitSource;
import a509.sai42.analysis.input.NoticeStructuredLimitSource.Status;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.company.api.CompanyProfileSnapshot;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.api.ProfileItem;

/** BE1 프로필 대표 항목 + BE2 정형값 포트(가짜) → 업종·지역·제재 판정 조립. */
class StructuredEligibilityServiceTest {

	final LocalDate today = LocalDate.of(2026, 11, 9);
	final UUID notice = UUID.randomUUID();
	final UUID source = UUID.randomUUID();

	@Test void 기준일_누락은_날짜의존_판정만_확인필요로_남기고_지역과_출처는_보존한다() {
		var port=mock(NoticeStructuredLimitSource.class);
		var license=new NoticeStructuredLimitSource.License(Status.COLLECTED,"c".repeat(64),List.of(new NoticeStructuredLimitSource.Group("1",false,List.of(new NoticeStructuredLimitSource.Item("1468","SUCCEEDED",false)))));
		var region=new NoticeStructuredLimitSource.Region(Status.COLLECTED,"d".repeat(64),List.of("서울특별시"));
		when(port.findStructuredLimits(notice)).thenReturn(limits(notice,license,region));
		var result=service(port).assess(notice,seoulPublicCompany(),null);
		assertThat(result.industry().reasonCode()).isEqualTo("INDUSTRY_REFERENCE_DATE_UNKNOWN");
		assertThat(result.region().status()).isEqualTo(JudgmentStatus.SATISFIED);
		assertThat(result.sanction().reasonCode()).isEqualTo("SANCTION_REFERENCE_DATE_UNKNOWN");
		assertThat(result.provenance().sourceVersionId()).isEqualTo(source);
		assertThat(result.provenance().licenseContentSha256()).isEqualTo("c".repeat(64));
		assertThat(StructuredFilterResults.rows(result)).extracting(StructuredFilterResults.Row::status).containsExactly(FilterResultJudge.Status.UNDETERMINED,FilterResultJudge.Status.PASSED,FilterResultJudge.Status.UNDETERMINED);
		when(port.findStructuredLimits(notice)).thenReturn(limits(notice,license,new NoticeStructuredLimitSource.Region(Status.COLLECTED,"d".repeat(64),List.of("제주특별자치도"))));
		assertThat(service(port).assess(notice,seoulPublicCompany(),null).region().status()).isEqualTo(JudgmentStatus.PARTICIPATION_RESTRICTED);
	}

	static ProfileItem item(String field, Map<String, Object> scope, Object value, String sourceType) {
		return new ProfileItem(UUID.randomUUID(), field, scope, value, sourceType, null,
			sourceType.startsWith("USER") || sourceType.startsWith("COMPANY") ? "UNVERIFIED" : "PUBLIC_SOURCE_CONFIRMED", List.of());
	}

	static Map<String, Object> industry(String code, String validUntil) {
		Map<String, Object> value = new LinkedHashMap<>();
		value.put("code", code);
		value.put("name", "업종");
		value.put("isRepresentative", true);
		value.put("validUntil", validUntil);
		return value;
	}

	static Map<String, Object> region(String sido) {
		Map<String, Object> value = new LinkedHashMap<>();
		value.put("sidoCode", null);
		value.put("sidoName", sido);
		value.put("sigunguCode", null);
		value.put("sigunguName", null);
		value.put("validFrom", null);
		return value;
	}

	CompanyProfileSnapshot profile(DataBasis basis, ProfileItem... items) {
		return new CompanyProfileSnapshot(UUID.randomUUID(), basis, UUID.randomUUID(), 3, "a".repeat(64),
			Instant.parse("2026-11-09T00:00:00Z"), List.of(items), List.of());
	}

	CompanyProfileSnapshot seoulPublicCompany() {
		var branch = new LinkedHashMap<>(region("부산광역시"));
		branch.put("address", "부산광역시 해운대구");
		branch.put("detail", null);
		var list = new ArrayList<>();
		list.add(industry("1468", "2027-01-31"));
		list.add(Map.of("name", "코드 없음"));
		return profile(DataBasis.COMPANY_SHARED,
			item(ProfileFields.INDUSTRY_CODES, Map.of(), list, "G2B_VENDOR"),
			item(ProfileFields.HEADQUARTERS_REGION, Map.of(), region("서울특별시"), "FSC_CORP_OUTLINE"),
			item(ProfileFields.BRANCH_REGIONS, Map.of("branchKey", "G2B"), branch, "G2B_VENDOR"),
			item(ProfileFields.SANCTION_STATUS, Map.of(), Map.of("sanctioned", false, "records", List.of()), "G2B_SANCTION"));
	}

	@SuppressWarnings("unchecked")
	static StructuredEligibilityService service(NoticeStructuredLimitSource port) {
		ObjectProvider<NoticeStructuredLimitSource> provider = mock(ObjectProvider.class);
		when(provider.getIfAvailable()).thenReturn(port);
		return new StructuredEligibilityService(provider);
	}

	NoticeStructuredLimitSource.StructuredLimits limits(UUID version, NoticeStructuredLimitSource.License license,
		NoticeStructuredLimitSource.Region region) {
		return new NoticeStructuredLimitSource.StructuredLimits(version, source, license, region);
	}

	@Test
	void 프로필_대표_항목을_판정_입력으로_바꾸고_형식이_다른_원소는_버린_수만_센다() {
		var inputs = ProfileEligibilityInputs.from(seoulPublicCompany());
		assertThat(inputs.industries()).extracting(StructuredEligibilityJudge.CompanyIndustry::code).containsExactly("1468");
		assertThat(inputs.industries().getFirst().validUntil()).isEqualTo(LocalDate.of(2027, 1, 31));
		assertThat(inputs.regions()).containsExactly(
			new StructuredEligibilityJudge.CompanyRegion("서울특별시", true, Basis.PUBLIC),
			new StructuredEligibilityJudge.CompanyRegion("부산광역시", false, Basis.PUBLIC));
		assertThat(inputs.sanctioned()).isFalse();
		assertThat(inputs.skippedValues()).isEqualTo(1);
		assertThat(inputs.usedItems()).extracting(ProfileEligibilityInputs.UsedItem::field)
			.containsExactly(ProfileFields.INDUSTRY_CODES, ProfileFields.HEADQUARTERS_REGION, ProfileFields.BRANCH_REGIONS,
				ProfileFields.SANCTION_STATUS);

		// 회원 입력(문서 확인 값 포함)은 USER_INPUT, 읽을 수 없는 유효기간은 유효로 바꾸지 않고 버린다, 지점 값 없음은 지점 없음
		var member = ProfileEligibilityInputs.from(profile(DataBasis.COMPANY_SHARED,
			item(ProfileFields.INDUSTRY_CODES, Map.of(), List.of(Map.of("code", "1468"), industry("9999", "2027/01/31")), "COMPANY_DOCUMENT"),
			item(ProfileFields.HEADQUARTERS_REGION, Map.of(), Map.of("sidoName", "서울"), "USER_SUPPLEMENT"),
			item(ProfileFields.BRANCH_REGIONS, Map.of("branchKey", "G2B"), null, "G2B_VENDOR")));
		assertThat(member.industries()).containsExactly(new StructuredEligibilityJudge.CompanyIndustry("1468", null, Basis.USER_INPUT));
		assertThat(member.regions()).containsExactly(new StructuredEligibilityJudge.CompanyRegion("서울", true, Basis.USER_INPUT));
		assertThat(member.sanctioned()).isNull();
		assertThat(member.skippedValues()).isEqualTo(1);
		assertThat(member.usedItems()).extracting(ProfileEligibilityInputs.UsedItem::sourceType)
			.containsExactly("COMPANY_DOCUMENT", "USER_SUPPLEMENT");
	}

	/** BE1 11-11: 제재 이력 records를 읽고, 날짜를 못 읽는 원소는 지어내지 않고 수만 센다. 자격 기준일은 등록 마감(없으면 입찰 마감)의 한국 날짜. */
	@Test
	void 제재_이력을_읽고_마감일_기준으로_판정한다() {
		java.util.Map<String, Object> inForce = new java.util.HashMap<>(Map.of("agency", "조달청", "from", "2026-11-01", "until", "2027-04-30",
			"progress", "제재", "effective", false, "reason", "입찰 담합", "lawName", "국가계약법"));
		java.util.Map<String, Object> broken = new java.util.HashMap<>(Map.of("from", "2026/11/01", "progress", "제재"));
		var inputs = ProfileEligibilityInputs.from(profile(DataBasis.PUBLIC_ONLY,
			item(ProfileFields.SANCTION_STATUS, Map.of(), Map.of("sanctioned", false, "records", List.of(inForce, broken)), "G2B_SANCTION")));
		assertThat(inputs.sanction().records()).containsExactly(new ProfileEligibilityInputs.SanctionRecord("조달청", LocalDate.of(2026, 11, 1),
			LocalDate.of(2027, 4, 30), "제재", "입찰 담합", "국가계약법"));
		assertThat(inputs.sanction().unreadable()).isEqualTo(1);
		// 수집일 기준 effective·sanctioned(false)가 아니라 마감일 기준으로 본다
		var reference = StructuredEligibilityService.referenceDate(new a509.sai42.analysis.input.NoticeFixedInputSource.NoticeDates(null, null,
			java.time.Instant.parse("2026-11-19T15:30:00Z"), java.time.Instant.parse("2026-11-25T01:00:00Z")));
		assertThat(reference).as("등록 마감의 한국 날짜").isEqualTo(LocalDate.of(2026, 11, 20));
		assertThat(new StructuredEligibilityJudge().sanction(inputs.sanction(), reference).status()).isEqualTo(JudgmentStatus.PARTICIPATION_RESTRICTED);
		assertThat(StructuredEligibilityService.referenceDate(a509.sai42.analysis.input.NoticeFixedInputSource.NoticeDates.UNKNOWN)).isNull();
		// records가 없는 값은 판정 불가
		var noRecords = ProfileEligibilityInputs.from(profile(DataBasis.PUBLIC_ONLY,
			item(ProfileFields.SANCTION_STATUS, Map.of(), Map.of("sanctioned", false), "G2B_SANCTION")));
		assertThat(noRecords.sanction()).isNull();
	}

	@Test
	void 포트_값과_프로필로_업종_지역_제재를_판정하고_출처_해시를_남긴다() {
		var port = mock(NoticeStructuredLimitSource.class);
		var license = new NoticeStructuredLimitSource.License(Status.COLLECTED, "c".repeat(64), List.of(
			new NoticeStructuredLimitSource.Group("1", false, List.of(new NoticeStructuredLimitSource.Item("1468", "SUCCEEDED", false)))));
		var region = new NoticeStructuredLimitSource.Region(Status.COLLECTED, "d".repeat(64), List.of("서울특별시"));
		when(port.findStructuredLimits(notice)).thenReturn(limits(notice, license, region));

		var result = service(port).assess(notice, seoulPublicCompany(), today);
		assertThat(result.industry().status()).isEqualTo(JudgmentStatus.SATISFIED);
		assertThat(result.region().status()).isEqualTo(JudgmentStatus.SATISFIED);
		assertThat(result.sanction().reasonCode()).isEqualTo("NOT_SANCTIONED_AT_DEADLINE");
		assertThat(result.provenance().sourceVersionId()).isEqualTo(source);
		assertThat(result.provenance().licenseContentSha256()).isEqualTo("c".repeat(64));
		assertThat(result.provenance().regionContentSha256()).isEqualTo("d".repeat(64));

		// 제한 없음(EMPTY)은 판정 대상 아님, 공개 범위에서는 회원 입력을 쓰지 않는다
		var empty = new NoticeStructuredLimitSource.License(Status.EMPTY, "e".repeat(64), List.of());
		var noRegion = new NoticeStructuredLimitSource.Region(Status.EMPTY, "f".repeat(64), List.of());
		when(port.findStructuredLimits(notice)).thenReturn(limits(notice, empty, noRegion));
		var none = service(port).assess(notice, seoulPublicCompany(), today);
		assertThat(none.industry()).isNull();
		assertThat(none.region()).isNull();
	}

	/** 회원 보완 지점은 address만 필수라 sidoName이 없을 수 있다. 본사가 지역 밖이어도 제한으로 단정하지 않는다. */
	@Test
	void 시도_이름_없는_회원_지점은_주소로_해석하고_해석_못하면_제한이_아니라_원문_확인이다() {
		var port = mock(NoticeStructuredLimitSource.class);
		var noLicense = new NoticeStructuredLimitSource.License(Status.EMPTY, null, List.of());
		var busanOnly = new NoticeStructuredLimitSource.Region(Status.COLLECTED, "d".repeat(64), List.of("부산광역시"));
		when(port.findStructuredLimits(notice)).thenReturn(limits(notice, noLicense, busanOnly));
		var seoulHq = item(ProfileFields.HEADQUARTERS_REGION, Map.of(), region("서울특별시"), "FSC_CORP_OUTLINE");

		// 주소가 "시·도 이름 + 공백"으로 시작하면 그 시·도 지점 → 지점만 지역 안이라 원문 확인
		var addressOnly = profile(DataBasis.COMPANY_SHARED, seoulHq,
			item(ProfileFields.BRANCH_REGIONS, Map.of("branchKey", "M1"), Map.of("address", "부산광역시 해운대구 센텀로 1"), "USER_SUPPLEMENT"));
		assertThat(ProfileEligibilityInputs.from(addressOnly).skippedValues()).isZero();
		assertThat(service(port).assess(notice, addressOnly, today).region().reasonCode()).isEqualTo("BRANCH_REGION_REVIEW");

		// 주소로도 시·도를 알 수 없거나 주소가 없으면 제한이 아니라 BRANCH_REGION_UNRESOLVED
		var vague = profile(DataBasis.COMPANY_SHARED, seoulHq,
			item(ProfileFields.BRANCH_REGIONS, Map.of("branchKey", "M2"), Map.of("address", "해운대 센텀로 1"), "USER_SUPPLEMENT"));
		assertThat(service(port).assess(notice, vague, today).region().reasonCode()).isEqualTo("BRANCH_REGION_UNRESOLVED");
		var empty = profile(DataBasis.COMPANY_SHARED, seoulHq,
			item(ProfileFields.BRANCH_REGIONS, Map.of("branchKey", "M3"), Map.of("detail", "3층"), "USER_SUPPLEMENT"));
		assertThat(ProfileEligibilityInputs.from(empty).skippedValues()).isEqualTo(1);
		assertThat(service(port).assess(notice, empty, today).region().reasonCode()).isEqualTo("BRANCH_REGION_UNRESOLVED");

		// 지점이 없으면 지금처럼 명확한 불일치, 공개 범위에서는 회원 지점을 쓰지 않는다
		assertThat(service(port).assess(notice, profile(DataBasis.COMPANY_SHARED, seoulHq), today).region().status())
			.isEqualTo(JudgmentStatus.PARTICIPATION_RESTRICTED);
		var publicOnly = profile(DataBasis.PUBLIC_ONLY, seoulHq,
			item(ProfileFields.BRANCH_REGIONS, Map.of("branchKey", "M2"), Map.of("address", "해운대 센텀로 1"), "USER_SUPPLEMENT"));
		assertThat(service(port).assess(notice, publicOnly, today).region().status()).isEqualTo(JudgmentStatus.PARTICIPATION_RESTRICTED);
	}

	@Test
	void BE2_구현이_없으면_원문_확인이고_다른_버전_응답과_빈_응답은_거절한다() {
		var unavailable = service(null).assess(notice, seoulPublicCompany(), today);
		assertThat(unavailable.industry().reasonCode()).isEqualTo(StructuredEligibilityService.SOURCE_UNAVAILABLE);
		assertThat(unavailable.region().status()).isEqualTo(JudgmentStatus.SOURCE_REVIEW_REQUIRED);
		assertThat(unavailable.sanction().status()).isEqualTo(JudgmentStatus.SATISFIED);
		assertThat(unavailable.provenance()).isNull();

		var port = mock(NoticeStructuredLimitSource.class);
		var empty = new NoticeStructuredLimitSource.License(Status.EMPTY, null, List.of());
		var noRegion = new NoticeStructuredLimitSource.Region(Status.EMPTY, null, List.of());
		when(port.findStructuredLimits(notice)).thenReturn(limits(UUID.randomUUID(), empty, noRegion));
		assertThatThrownBy(() -> service(port).assess(notice, seoulPublicCompany(), today)).isInstanceOf(IllegalStateException.class);
		when(port.findStructuredLimits(notice)).thenReturn(null);
		assertThatThrownBy(() -> service(port).assess(notice, seoulPublicCompany(), today)).isInstanceOf(IllegalStateException.class);
		when(port.findStructuredLimits(notice)).thenThrow(new IllegalStateException("BE2 unavailable"));
		assertThatThrownBy(() -> service(port).assess(notice, seoulPublicCompany(), today)).hasMessage("BE2 unavailable");
	}
}
