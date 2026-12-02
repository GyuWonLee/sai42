package a509.sai42.analysis.eligibility;

import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import a509.sai42.analysis.eligibility.StructuredEligibilityJudge.Basis;
import a509.sai42.analysis.eligibility.StructuredEligibilityJudge.Judgment;
import a509.sai42.analysis.input.NoticeStructuredLimitSource;
import a509.sai42.company.api.CompanyProfileSnapshot;

/**
 * 정형값 자격 판정 조립(업종·지역·제재): 공고 쪽은 BE2 {@link NoticeStructuredLimitSource}, 기업 쪽은 고정된 BE1 프로필.
 * 110 저장·{@code ApprovedAssembler} 연결은 AI 010 비교 계약 뒤에 붙인다(체크리스트 §3).
 * <ul>
 *   <li>BE2 구현이 아직 없으면 업종·지역은 원문 확인({@code STRUCTURED_LIMIT_SOURCE_UNAVAILABLE})이다. 제한 없음으로 보지 않는다.</li>
 *   <li>포트 조회 실패는 그대로 올린다(빈 제한·0점으로 바꾸지 않는다). 다른 공고 버전 응답은 거절한다.</li>
 *   <li>판정 근거·입력 고정용으로 {@code sourceVersionId}와 면허·지역 {@code contentSha256}을 함께 돌려준다.</li>
 * </ul>
 */
@Component
public class StructuredEligibilityService {

	public static final String SOURCE_UNAVAILABLE = "STRUCTURED_LIMIT_SOURCE_UNAVAILABLE";

	/** 공고 정형값 출처. BE2 구현이 없으면 null. */
	public record Provenance(UUID noticeVersionId, UUID sourceVersionId, NoticeStructuredLimitSource.Status licenseStatus,
							 String licenseContentSha256, NoticeStructuredLimitSource.Status regionStatus, String regionContentSha256) {}

	/** 판정 결과가 null이면 해당 제한이 없는 공고(판정 대상 아님)다. 제재는 항상 판정한다. */
	public record Result(Judgment industry, Judgment region, Judgment sanction, Provenance provenance, ProfileEligibilityInputs inputs) {
		public Result {
			Objects.requireNonNull(sanction);
			Objects.requireNonNull(inputs);
		}
	}

	private final ObjectProvider<NoticeStructuredLimitSource> limits;
	private final StructuredEligibilityJudge judge = new StructuredEligibilityJudge();

	public StructuredEligibilityService(ObjectProvider<NoticeStructuredLimitSource> limits) {
		this.limits = limits;
	}

	/**
	 * 자격 기준일(BE3 결정 11-11): 등록 마감, 없으면 입찰 마감의 한국 날짜. 둘 다 모르면 null을 assess에 전달한다.
	 * 날짜와 무관한 판정은 계속하고 기준일이 필요한 판정만 확인 필요로 보존한다.
	 */
	public static LocalDate referenceDate(a509.sai42.analysis.input.NoticeFixedInputSource.NoticeDates dates) {
		var deadline = dates == null ? null : dates.eligibilityDeadline();
		return deadline == null ? null : deadline.atZone(java.time.ZoneId.of("Asia/Seoul")).toLocalDate();
	}

	public Result assess(UUID noticeVersionId, CompanyProfileSnapshot profile, LocalDate referenceDate) {
		Objects.requireNonNull(noticeVersionId);
		Objects.requireNonNull(profile);
		ProfileEligibilityInputs inputs = ProfileEligibilityInputs.from(profile);
		// 제재는 자격 기준일(호출자가 등록 마감, 없으면 입찰 마감 날짜로 넘김)에 맞춰 판정한다
		Judgment sanction = judge.sanction(inputs.sanction(), referenceDate);
		NoticeStructuredLimitSource source = limits == null ? null : limits.getIfAvailable();
		if (source == null) {
			Judgment unavailable = new Judgment(JudgmentStatus.SOURCE_REVIEW_REQUIRED, SOURCE_UNAVAILABLE, Basis.NONE);
			return new Result(unavailable, unavailable, sanction, null, inputs);
		}
		var found = source.findStructuredLimits(noticeVersionId);
		if (found == null) throw new IllegalStateException("Structured limit source returned no response");
		if (!noticeVersionId.equals(found.noticeVersionId()))
			throw new IllegalStateException("Structured limit response belongs to another notice version");
		Judgment industry = judge.industry(found.license(), inputs.industries(), profile.dataBasis(), referenceDate);
		Judgment region = judge.region(found.region(), inputs.regions(), profile.dataBasis());
		var provenance = new Provenance(found.noticeVersionId(), found.sourceVersionId(), found.license().status(),
			found.license().contentSha256(), found.region().status(), found.region().contentSha256());
		return new Result(industry, region, sanction, provenance, inputs);
	}
}
