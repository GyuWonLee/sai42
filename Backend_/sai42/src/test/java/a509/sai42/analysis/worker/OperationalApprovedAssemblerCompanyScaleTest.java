package a509.sai42.analysis.worker;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import a509.sai42.analysis.input.CompanyAnalysisInputAssembler;
import a509.sai42.analysis.llm.application.AssessmentPromptFactory;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.company.api.CompanyProfileSnapshot;
import a509.sai42.company.api.PerformanceSnapshot;
import a509.sai42.company.api.ProfileItem;

/** 기업 규모를 3단계 채점 문맥에 싣는 규칙(11-16): 규모·재무 항목만, 근거가 모두 사용 가능한 항목만, 값은 그대로. */
class OperationalApprovedAssemblerCompanyScaleTest {

	static final Map<String, String> CONTEXT = Map.of("application_role", "PARTICIPATING_COMPANY", "schema_version", "1");
	static final UUID COMPANY = UUID.nameUUIDFromBytes("company".getBytes());
	static final UUID REVISION = UUID.nameUUIDFromBytes("revision".getBytes());
	static final UUID USABLE = UUID.nameUUIDFromBytes("usable".getBytes());
	static final UUID STALE = UUID.nameUUIDFromBytes("stale".getBytes());

	static ProfileItem item(String field, Map<String, Object> scope, Object value, String source, String date, String status, UUID evidence) {
		return new ProfileItem(UUID.nameUUIDFromBytes((field + scope + value).getBytes()), field, scope, value, source,
			date == null ? null : LocalDate.parse(date), status, evidence == null ? List.of() : List.of(evidence));
	}

	static CompanyAnalysisInputAssembler.Input input(List<ProfileItem> items) {
		var at = Instant.parse("2026-11-16T00:00:00Z");
		return new CompanyAnalysisInputAssembler.Input(new CompanyProfileSnapshot(COMPANY, DataBasis.COMPANY_SHARED, REVISION, 1, "a".repeat(64), at,
			items, List.of(), "2026-11-05.v6", List.of()), new PerformanceSnapshot(COMPANY, DataBasis.COMPANY_SHARED, REVISION, 1, at, List.of(), List.of()),
			Set.of(USABLE));
	}

	@Test
	@DisplayName("규모·재무 항목을 필드별 목록으로 정렬된 JSON에 싣고, 근거가 없거나 사용할 수 없는 항목과 규모 밖 항목은 뺀다")
	void 규모_항목을_싣는다() {
		var items = List.of(
			item("companySize", Map.of(), "SMALL_MEDIUM", "G2B_REGISTERED", "2026-01-02", "PUBLIC_SOURCE_CONFIRMED", USABLE),
			item("employeeCount", Map.of(), Map.of("count", 52, "basis", "NPS_SUBSCRIBER"), "NPS_SUBSCRIBER", "2026-10-01", "PUBLIC_SOURCE_CONFIRMED", USABLE),
			item("annualRevenue", Map.of("fiscalYear", 2025, "consolidation", "SEPARATE"), 7_100_000_000L, "DART", null, "PUBLIC_SOURCE_CONFIRMED", USABLE),
			item("creditRating", Map.of("agency", "NICE"), "BBB0", "SELF_REPORTED", null, "UNVERIFIED", STALE),
			item("capitalAmount", Map.of(), 500_000_000L, "SELF_REPORTED", null, "UNVERIFIED", null),
			item("companyName", Map.of(), "포티투마루", "G2B_REGISTERED", null, "PUBLIC_SOURCE_CONFIRMED", USABLE));

		var context = OperationalApprovedAssembler.withCompanyScale(CONTEXT, input(items));

		assertThat(context).containsAllEntriesOf(CONTEXT);
		assertThat(context.get(AssessmentPromptFactory.COMPANY_SCALE_CONTEXT_KEY)).isEqualTo(
			"{\"annualRevenue\":[{\"scope\":{\"consolidation\":\"SEPARATE\",\"fiscalYear\":2025},\"sourceType\":\"DART\","
				+ "\"value\":7100000000,\"verificationStatus\":\"PUBLIC_SOURCE_CONFIRMED\"}],"
				+ "\"companySize\":[{\"effectiveDate\":\"2026-01-02\",\"sourceType\":\"G2B_REGISTERED\",\"value\":\"SMALL_MEDIUM\","
				+ "\"verificationStatus\":\"PUBLIC_SOURCE_CONFIRMED\"}],"
				+ "\"employeeCount\":[{\"effectiveDate\":\"2026-10-01\",\"sourceType\":\"NPS_SUBSCRIBER\",\"value\":{\"basis\":\"NPS_SUBSCRIBER\",\"count\":52},"
				+ "\"verificationStatus\":\"PUBLIC_SOURCE_CONFIRMED\"}]}");
	}

	@Test
	@DisplayName("실을 규모 항목이 없으면 문맥을 그대로 둔다")
	void 규모가_없으면_그대로() {
		assertThat(OperationalApprovedAssembler.withCompanyScale(CONTEXT, input(List.of()))).isEqualTo(CONTEXT);
		assertThat(OperationalApprovedAssembler.withCompanyScale(CONTEXT, null)).isEqualTo(CONTEXT);
	}
}
