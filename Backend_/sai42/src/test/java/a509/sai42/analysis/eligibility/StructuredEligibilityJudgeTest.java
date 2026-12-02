package a509.sai42.analysis.eligibility;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.Test;

import a509.sai42.analysis.eligibility.StructuredEligibilityJudge.Basis;
import a509.sai42.analysis.eligibility.StructuredEligibilityJudge.CompanyIndustry;
import a509.sai42.analysis.eligibility.StructuredEligibilityJudge.CompanyRegion;
import a509.sai42.analysis.eligibility.StructuredEligibilityJudge.IndustryGroup;
import a509.sai42.analysis.eligibility.StructuredEligibilityJudge.IndustryItem;
import a509.sai42.common.domain.DataBasis;

/** BE2·BE1 11-08 합의 기준의 업종·지역·제재 정형값 판정. */
class StructuredEligibilityJudgeTest {

	final StructuredEligibilityJudge judge = new StructuredEligibilityJudge();
	final LocalDate today = LocalDate.parse("2026-11-08");

	@Test void 기준일이_없으면_만료_비교만_확인필요이고_확정된_업종_불일치는_유지한다() {
		var dated=List.of(new CompanyIndustry("1468",LocalDate.parse("2027-01-01"),Basis.PUBLIC));
		assertThat(judge.industry(List.of(group("1","1468")),dated,DataBasis.COMPANY_SHARED,null).reasonCode()).isEqualTo("INDUSTRY_REFERENCE_DATE_UNKNOWN");
		assertThat(judge.industry(List.of(group("1","9999")),dated,DataBasis.COMPANY_SHARED,null).status()).isEqualTo(JudgmentStatus.PARTICIPATION_RESTRICTED);
		assertThat(judge.industry(List.of(group("1","1468")),List.of(new CompanyIndustry("1468",null,Basis.PUBLIC)),DataBasis.COMPANY_SHARED,null).status()).isEqualTo(JudgmentStatus.SATISFIED);
		assertThat(judge.industry(List.of(group("1","1468")),dated,DataBasis.COMPANY_SHARED,today).status()).isEqualTo(JudgmentStatus.SATISFIED);
	}

	static IndustryGroup group(String no, String... codes) {
		return new IndustryGroup(no, false, java.util.Arrays.stream(codes).map(c -> new IndustryItem(c, false)).toList());
	}

	@Test
	void 업종은_그룹_안과_그룹끼리_모두_OR이고_유효한_공공_등록이면_충족이다() {
		var company = List.of(new CompanyIndustry("1468", null, Basis.PUBLIC), new CompanyIndustry("6146", LocalDate.parse("2027-01-01"), Basis.PUBLIC));
		var ok = judge.industry(List.of(group("1", "1468", "1426"), group("2", "6146")), company, DataBasis.COMPANY_SHARED, today);
		assertThat(ok.status()).isEqualTo(JudgmentStatus.SATISFIED);
		assertThat(ok.basis()).isEqualTo(Basis.PUBLIC);
		// 공고 원문 "1468 또는 1426"이 그룹 두 개로 온다. 한 그룹만 갖춰도 충족이다.
		var either = judge.industry(List.of(group("1", "1468"), group("2", "1426")), List.of(new CompanyIndustry("1468", null, Basis.PUBLIC)), DataBasis.COMPANY_SHARED, today);
		assertThat(either.status()).isEqualTo(JudgmentStatus.SATISFIED);
		assertThat(either.reasonCode()).isEqualTo("INDUSTRY_REGISTERED");
		// 어느 그룹의 업종도 등록돼 있지 않으면 명확한 불일치(공공 값 있음)
		var restricted = judge.industry(List.of(group("1", "1426"), group("2", "9999")), company, DataBasis.COMPANY_SHARED, today);
		assertThat(restricted.status()).isEqualTo(JudgmentStatus.PARTICIPATION_RESTRICTED);
		assertThat(restricted.reasonCode()).isEqualTo("INDUSTRY_NOT_REGISTERED");
		// 제한이 없으면 판정 대상이 아니다
		assertThat(judge.industry(List.of(), company, DataBasis.COMPANY_SHARED, today)).isNull();
	}

	@Test
	void 만료된_공공_등록은_조치_필요이고_원문_해석_실패와_검토_그룹은_원문_확인이다() {
		var expired = List.of(new CompanyIndustry("1468", LocalDate.parse("2026-10-31"), Basis.PUBLIC));
		assertThat(judge.industry(List.of(group("1", "1468")), expired, DataBasis.COMPANY_SHARED, today).reasonCode())
			.isEqualTo("INDUSTRY_REGISTRATION_EXPIRED");
		var unparsed = new IndustryGroup("1", false, List.of(new IndustryItem(null, true)));
		assertThat(judge.industry(List.of(unparsed), List.of(new CompanyIndustry("1468", null, Basis.PUBLIC)), DataBasis.COMPANY_SHARED, today).status())
			.isEqualTo(JudgmentStatus.SOURCE_REVIEW_REQUIRED);
		var unknownGroup = new IndustryGroup(null, true, List.of(new IndustryItem("1468", false)));
		assertThat(judge.industry(List.of(unknownGroup), List.of(new CompanyIndustry("1468", null, Basis.PUBLIC)), DataBasis.COMPANY_SHARED, today).reasonCode())
			.isEqualTo("LICENSE_LIMIT_REVIEW_REQUIRED");
	}

	@Test
	void 회원_입력_업종은_글자_그대로_같을_때만_충족이고_공개_범위에서는_쓰지_않는다() {
		var member = List.of(new CompanyIndustry("1468", null, Basis.USER_INPUT));
		var shared = judge.industry(List.of(group("1", "1468")), member, DataBasis.COMPANY_SHARED, today);
		assertThat(shared.status()).isEqualTo(JudgmentStatus.SATISFIED);
		assertThat(shared.basis()).isEqualTo(Basis.USER_INPUT);
		var differentText = List.of(new CompanyIndustry("소프트웨어사업자", null, Basis.USER_INPUT));
		assertThat(judge.industry(List.of(group("1", "1468")), differentText, DataBasis.COMPANY_SHARED, today).reasonCode())
			.isEqualTo("INDUSTRY_UNCONFIRMED");
		// PUBLIC_ONLY: 회원 입력은 없는 것으로 본다
		assertThat(judge.industry(List.of(group("1", "1468")), member, DataBasis.PUBLIC_ONLY, today).reasonCode())
			.isEqualTo("INDUSTRY_NOT_PROVIDED");
	}

	@Test
	void 지역은_BE2_시도_규칙으로_해석하고_명확히_다를_때만_제외한다() {
		// 하위 지역·옛 이름도 그 시·도로 본다
		assertThat(StructuredEligibilityJudge.province("서울특별시 강남구")).isEqualTo("서울특별시");
		assertThat(StructuredEligibilityJudge.province("강원도")).isEqualTo("강원특별자치도");
		assertThat(StructuredEligibilityJudge.province("전라북도 전주시")).isEqualTo("전북특별자치도");
		assertThat(StructuredEligibilityJudge.province("서울")).isNull();

		var seoulHq = List.of(new CompanyRegion("서울특별시", true, Basis.PUBLIC));
		// BE2 11-09: 시·군·구 단위 공고 제한은 시·도만 같으면 충족이 아니라 원문 확인(하위 지역 과대 충족 방지)
		assertThat(judge.region(List.of("서울특별시 강남구"), seoulHq, DataBasis.COMPANY_SHARED).status()).isEqualTo(JudgmentStatus.SOURCE_REVIEW_REQUIRED);
		assertThat(judge.region(List.of("서울특별시"), seoulHq, DataBasis.COMPANY_SHARED).status()).isEqualTo(JudgmentStatus.SATISFIED);
		assertThat(judge.region(List.of("부산광역시"), seoulHq, DataBasis.COMPANY_SHARED).reasonCode()).isEqualTo("REGION_OUTSIDE_LIMIT");
		// 정규화 전 표기 차이("서울")는 불일치로 단정하지 않는다
		var shortName = List.of(new CompanyRegion("서울", true, Basis.USER_INPUT));
		assertThat(judge.region(List.of("부산광역시"), shortName, DataBasis.COMPANY_SHARED).reasonCode()).isEqualTo("REGION_NAME_UNRESOLVED");
		// 공고 지역 원문을 해석할 수 없으면 원문 확인
		assertThat(judge.region(List.of("전국(일부 제외)"), seoulHq, DataBasis.COMPANY_SHARED).status()).isEqualTo(JudgmentStatus.SOURCE_REVIEW_REQUIRED);
		// 지점만 해당 지역이면 원문 확인
		var branch = List.of(new CompanyRegion("서울특별시", true, Basis.PUBLIC), new CompanyRegion("부산광역시", false, Basis.PUBLIC));
		assertThat(judge.region(List.of("부산광역시"), branch, DataBasis.COMPANY_SHARED).reasonCode()).isEqualTo("BRANCH_REGION_REVIEW");
		// 소재지가 없으면 기업 정보 확인, 공개 범위에서는 회원 입력 소재지를 쓰지 않는다
		assertThat(judge.region(List.of("서울특별시"), List.of(), DataBasis.COMPANY_SHARED).status()).isEqualTo(JudgmentStatus.COMPANY_INFO_REQUIRED);
		assertThat(judge.region(List.of("서울특별시"), List.of(new CompanyRegion("서울특별시", true, Basis.USER_INPUT)), DataBasis.PUBLIC_ONLY).status())
			.isEqualTo(JudgmentStatus.COMPANY_INFO_REQUIRED);
		assertThat(judge.region(List.of(), seoulHq, DataBasis.COMPANY_SHARED)).isNull();
	}

	/** BE2 포트 상태(11-08): EMPTY는 판정 대상 아님, NOT_COLLECTED·COLLECTED+빈 목록은 원문 확인, 주력 분야 제한은 원문 확인. */
	@Test
	void BE2_포트_상태와_주력_분야_제한을_그대로_판정한다() {
		var port = a509.sai42.analysis.input.NoticeStructuredLimitSource.class;
		assertThat(port).isNotNull();
		var company = List.of(new CompanyIndustry("1468", null, Basis.PUBLIC));
		var seoul = List.of(new CompanyRegion("서울특별시", true, Basis.PUBLIC));
		assertThat(judge.industry(license(a509.sai42.analysis.input.NoticeStructuredLimitSource.Status.EMPTY, List.of()), company,
			DataBasis.COMPANY_SHARED, today)).isNull();
		assertThat(judge.industry(license(a509.sai42.analysis.input.NoticeStructuredLimitSource.Status.NOT_COLLECTED, List.of()), company,
			DataBasis.COMPANY_SHARED, today).reasonCode()).isEqualTo("LICENSE_LIMIT_NOT_COLLECTED");
		assertThat(judge.industry(license(a509.sai42.analysis.input.NoticeStructuredLimitSource.Status.COLLECTED, List.of()), company,
			DataBasis.COMPANY_SHARED, today).reasonCode()).isEqualTo("LICENSE_LIMIT_NOT_BACKFILLED");
		var plain = new a509.sai42.analysis.input.NoticeStructuredLimitSource.Group("1", false,
			List.of(new a509.sai42.analysis.input.NoticeStructuredLimitSource.Item("1468", "SUCCEEDED", false)));
		assertThat(judge.industry(license(a509.sai42.analysis.input.NoticeStructuredLimitSource.Status.COLLECTED, List.of(plain)), company,
			DataBasis.COMPANY_SHARED, today).status()).isEqualTo(JudgmentStatus.SATISFIED);
		var mainField = new a509.sai42.analysis.input.NoticeStructuredLimitSource.Group("1", false,
			List.of(new a509.sai42.analysis.input.NoticeStructuredLimitSource.Item("1468", "SUCCEEDED", true)));
		assertThat(judge.industry(license(a509.sai42.analysis.input.NoticeStructuredLimitSource.Status.COLLECTED, List.of(mainField)), company,
			DataBasis.COMPANY_SHARED, today).reasonCode()).isEqualTo("MAIN_FIELD_REVIEW_REQUIRED");
		var failed = new a509.sai42.analysis.input.NoticeStructuredLimitSource.Group("1", false,
			List.of(new a509.sai42.analysis.input.NoticeStructuredLimitSource.Item(null, "FAILED", false)));
		assertThat(judge.industry(license(a509.sai42.analysis.input.NoticeStructuredLimitSource.Status.COLLECTED, List.of(failed)), company,
			DataBasis.COMPANY_SHARED, today).reasonCode()).isEqualTo("LICENSE_LIMIT_UNPARSED");

		assertThat(judge.region(region(a509.sai42.analysis.input.NoticeStructuredLimitSource.Status.EMPTY, List.of()), seoul,
			DataBasis.COMPANY_SHARED)).isNull();
		assertThat(judge.region(region(a509.sai42.analysis.input.NoticeStructuredLimitSource.Status.NOT_COLLECTED, List.of()), seoul,
			DataBasis.COMPANY_SHARED).reasonCode()).isEqualTo("REGION_LIMIT_NOT_COLLECTED");
		assertThat(judge.region(region(a509.sai42.analysis.input.NoticeStructuredLimitSource.Status.COLLECTED, List.of()), seoul,
			DataBasis.COMPANY_SHARED).reasonCode()).isEqualTo("REGION_LIMIT_NOT_BACKFILLED");
		assertThat(judge.region(region(a509.sai42.analysis.input.NoticeStructuredLimitSource.Status.COLLECTED, List.of("서울특별시")), seoul,
			DataBasis.COMPANY_SHARED).status()).isEqualTo(JudgmentStatus.SATISFIED);
	}

	/** BE2 11-09: 공고가 시·군·구 단위면 시·도만 같아도 충족이 아니라 원문 확인, 시·도부터 다르면 그대로 제한. */
	@Test
	void 시군구_단위_지역_제한은_시도만_같으면_원문_확인이다() {
		var seoul = List.of(new CompanyRegion("서울특별시", true, Basis.PUBLIC));
		var busan = List.of(new CompanyRegion("부산광역시", true, Basis.PUBLIC));
		assertThat(judge.region(List.of("서울특별시 강남구"), seoul, DataBasis.COMPANY_SHARED).reasonCode())
			.isEqualTo("REGION_SUBDIVISION_REVIEW");
		assertThat(judge.region(List.of("서울특별시 강남구"), busan, DataBasis.COMPANY_SHARED).status())
			.isEqualTo(JudgmentStatus.PARTICIPATION_RESTRICTED);
		assertThat(judge.region(List.of("서울특별시 강남구", "서울특별시"), seoul, DataBasis.COMPANY_SHARED).status())
			.isEqualTo(JudgmentStatus.SATISFIED);
		assertThat(judge.region(List.of("강원도"), List.of(new CompanyRegion("강원특별자치도", true, Basis.PUBLIC)),
			DataBasis.COMPANY_SHARED).status()).isEqualTo(JudgmentStatus.SATISFIED);
	}

	static a509.sai42.analysis.input.NoticeStructuredLimitSource.License license(a509.sai42.analysis.input.NoticeStructuredLimitSource.Status status,
		List<a509.sai42.analysis.input.NoticeStructuredLimitSource.Group> groups) {
		return new a509.sai42.analysis.input.NoticeStructuredLimitSource.License(status, "a".repeat(64), groups);
	}

	static a509.sai42.analysis.input.NoticeStructuredLimitSource.Region region(a509.sai42.analysis.input.NoticeStructuredLimitSource.Status status,
		List<String> names) {
		return new a509.sai42.analysis.input.NoticeStructuredLimitSource.Region(status, "b".repeat(64), names);
	}

	static ProfileEligibilityInputs.SanctionRecord sanction(String from, String until, String progress) {
		return new ProfileEligibilityInputs.SanctionRecord("조달청", from == null ? null : LocalDate.parse(from),
			until == null ? null : LocalDate.parse(until), progress, "부정당업자 제재(입찰 담합)", "국가를 당사자로 하는 계약에 관한 법률");
	}

	static ProfileEligibilityInputs.SanctionStatus records(ProfileEligibilityInputs.SanctionRecord... records) {
		return new ProfileEligibilityInputs.SanctionStatus(List.of(records), 0);
	}

	/** BE1 11-11 합의: 수집 시점 이력의 from·until·progress를 자격 기준일(등록 마감, 없으면 입찰 마감)에 맞춰 본다. */
	@Test
	void 제재는_기준일에_효력_있는_제재가_걸치면_제외_아니면_충족이다() {
		LocalDate deadline = LocalDate.parse("2026-11-20");
		var restricted = judge.sanction(records(sanction("2026-11-01", "2027-04-30", "제재")), deadline);
		assertThat(restricted.status()).isEqualTo(JudgmentStatus.PARTICIPATION_RESTRICTED);
		assertThat(restricted.reasonCode()).isEqualTo("SANCTIONED_AT_DEADLINE");
		assertThat(restricted.detail()).containsEntry("reason", "부정당업자 제재(입찰 담합)")
			.containsEntry("lawName", "국가를 당사자로 하는 계약에 관한 법률").containsEntry("referenceDate", "2026-11-20")
			.containsEntry("from", "2026-11-01").containsEntry("until", "2027-04-30");
		// 경계일 포함, 제재정정·재개도 효력 있음, 기간이 비면 그쪽 제한 없음
		assertThat(judge.sanction(records(sanction("2026-11-20", "2026-11-20", "제재정정")), deadline).status())
			.isEqualTo(JudgmentStatus.PARTICIPATION_RESTRICTED);
		assertThat(judge.sanction(records(sanction(null, null, "재개")), deadline).status()).isEqualTo(JudgmentStatus.PARTICIPATION_RESTRICTED);
		// 기준일 전에 끝났거나 뒤에 시작하면 충족, 제재정지는 효력 없음, 0건은 충족
		assertThat(judge.sanction(records(sanction("2026-01-01", "2026-11-19", "제재"), sanction("2026-11-21", null, "제재"),
			sanction("2026-11-01", "2027-01-01", "제재정지")), deadline).reasonCode()).isEqualTo("NOT_SANCTIONED_AT_DEADLINE");
		assertThat(judge.sanction(records(), deadline).status()).isEqualTo(JudgmentStatus.SATISFIED);
	}

	@Test
	void 제재는_모르는_값이면_판정하지_않는다() {
		LocalDate deadline = LocalDate.parse("2026-11-20");
		assertThat(judge.sanction(null, deadline).reasonCode()).as("이력 미수집").isEqualTo("SANCTION_UNKNOWN");
		assertThat(judge.sanction(null, deadline).status()).isEqualTo(JudgmentStatus.COMPANY_INFO_REQUIRED);
		assertThat(judge.sanction(records(sanction("2026-11-01", null, "제재")), null).reasonCode()).isEqualTo("SANCTION_REFERENCE_DATE_UNKNOWN");
		var unknownProgress = judge.sanction(records(sanction("2026-01-01", "2026-02-01", "처분취소")), deadline);
		assertThat(unknownProgress.status()).isEqualTo(JudgmentStatus.SOURCE_REVIEW_REQUIRED);
		assertThat(unknownProgress.reasonCode()).isEqualTo("SANCTION_RECORD_UNREADABLE");
		assertThat(judge.sanction(new ProfileEligibilityInputs.SanctionStatus(List.of(), 1), deadline).reasonCode())
			.as("읽지 못한 원소").isEqualTo("SANCTION_RECORD_UNREADABLE");
		// 진행 상태가 없거나 비면(null) NPE 없이 원문 확인
		var noProgress = judge.sanction(records(sanction("2026-01-01", "2026-02-01", null)), deadline);
		assertThat(noProgress.status()).isEqualTo(JudgmentStatus.SOURCE_REVIEW_REQUIRED);
		assertThat(noProgress.reasonCode()).isEqualTo("SANCTION_RECORD_UNREADABLE");
		// 모르는 값이 있어도 효력 있는 제재가 걸치면 참가 제한
		assertThat(judge.sanction(records(sanction(null, null, "처분취소"), sanction("2026-11-01", null, "제재")), deadline).status())
			.isEqualTo(JudgmentStatus.PARTICIPATION_RESTRICTED);
	}
}
