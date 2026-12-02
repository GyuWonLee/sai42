package a509.sai42.analysis.eligibility;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import a509.sai42.analysis.eligibility.StructuredEligibilityJudge.Judgment;

/**
 * 정형 제한 판정({@link StructuredEligibilityService.Result}) → 112 필터 결과 행(§2, 11-10).
 * 워커가 결과 저장 TX에서 {@code analysis_filter_results}에 남기고, 같은 상태 목록을 과업 적합도 결정({@code filters})에 넘긴다.
 * <ul>
 *   <li>규칙 코드: 업종 {@link #INDUSTRY}, 지역 {@link #REGION}, 제재 {@link #SANCTION}. 분석마다 세 행을 항상 남긴다.</li>
 *   <li>상태: 제한 없음(판정 null) → NOT_APPLICABLE, 충족 → PASSED, 참가 제한 → EXCLUDED,
 *       그 밖(회사 정보 필요·원문 확인 필요·조치 필요) → UNDETERMINED. 불명을 통과나 제외로 바꾸지 않는다.</li>
 *   <li>사유는 판정기의 사유 코드 그대로다. 근거 참조는 판정에 쓴 프로필 항목과 공고 정형값 출처(버전·해시)다.</li>
 * </ul>
 */
public final class StructuredFilterResults {

	public static final String INDUSTRY = "STRUCTURED_INDUSTRY";
	public static final String REGION = "STRUCTURED_REGION";
	public static final String SANCTION = "STRUCTURED_SANCTION";
	public static final String POLICY_VERSION = "structured-eligibility/v1";

	/** @param inputRefs 판정에 쓴 프로필 항목, @param basisRefs 공고 정형값 출처 */
	public record Row(String ruleCode, FilterResultJudge.Status status, String reason, List<Map<String, Object>> inputRefs,
					  List<Map<String, Object>> basisRefs) {
		public Row {
			Objects.requireNonNull(ruleCode);
			Objects.requireNonNull(status);
			if (reason == null || reason.isBlank()) throw new IllegalArgumentException("Filter reason required");
			inputRefs = List.copyOf(inputRefs);
			basisRefs = List.copyOf(basisRefs);
		}
	}

	private StructuredFilterResults() {
	}

	public static List<Row> rows(StructuredEligibilityService.Result result) {
		Objects.requireNonNull(result);
		var provenance = result.provenance();
		List<Row> rows = new ArrayList<>();
		rows.add(row(INDUSTRY, result.industry(), used(result, "industryCodes"), provenance == null ? List.of()
			: List.of(basis("LICENSE_LIMIT", provenance, provenance.licenseStatus(), provenance.licenseContentSha256()))));
		rows.add(row(REGION, result.region(), used(result, "headquartersRegion", "branchRegions"), provenance == null ? List.of()
			: List.of(basis("REGION_LIMIT", provenance, provenance.regionStatus(), provenance.regionContentSha256()))));
		// 참가 제한이면 걸린 제재(기관·기간·진행·사유·근거 법령·기준일)를 근거로 남겨 미충족 이유를 보여 준다(BE1 11-11)
		Map<String, String> sanctionDetail = result.sanction().detail();
		List<Map<String, Object>> sanctionBasis = new ArrayList<>();
		if (!sanctionDetail.isEmpty()) {
			Map<String, Object> ref = new LinkedHashMap<>();
			ref.put("type", "SANCTION_RECORD");
			ref.put("observedAt", "PROFILE_COLLECTION");
			ref.putAll(sanctionDetail);
			sanctionBasis.add(ref);
		}
		rows.add(row(SANCTION, result.sanction(), used(result, "sanctionStatus"), sanctionBasis));
		return List.copyOf(rows);
	}

	/** 과업 적합도 결정에 넘기는 상태 목록(행 순서와 같음). */
	public static List<FilterResultJudge.Status> statuses(List<Row> rows) {
		return rows.stream().map(Row::status).toList();
	}

	static FilterResultJudge.Status status(Judgment judgment) {
		if (judgment == null) return FilterResultJudge.Status.NOT_APPLICABLE;
		return switch (judgment.status()) {
			case SATISFIED -> FilterResultJudge.Status.PASSED;
			case PARTICIPATION_RESTRICTED -> FilterResultJudge.Status.EXCLUDED;
			default -> FilterResultJudge.Status.UNDETERMINED;
		};
	}

	private static Row row(String code, Judgment judgment, List<Map<String, Object>> inputRefs, List<Map<String, Object>> basisRefs) {
		return new Row(code, status(judgment), judgment == null ? "NO_STRUCTURED_LIMIT" : judgment.reasonCode(), inputRefs, basisRefs);
	}

	private static List<Map<String, Object>> used(StructuredEligibilityService.Result result, String... fields) {
		List<String> wanted = List.of(fields);
		List<Map<String, Object>> refs = new ArrayList<>();
		for (var item : result.inputs().usedItems()) {
			if (!wanted.contains(item.field())) continue;
			Map<String, Object> ref = new LinkedHashMap<>();
			ref.put("type", "PROFILE_ITEM");
			ref.put("field", item.field());
			ref.put("itemId", item.itemId() == null ? null : item.itemId().toString());
			ref.put("sourceType", item.sourceType());
			ref.put("basis", item.basis().name());
			refs.add(ref);
		}
		return refs;
	}

	private static Map<String, Object> basis(String type, StructuredEligibilityService.Provenance provenance, Object status, String sha256) {
		Map<String, Object> ref = new LinkedHashMap<>();
		ref.put("type", type);
		ref.put("noticeVersionId", provenance.noticeVersionId().toString());
		ref.put("sourceVersionId", provenance.sourceVersionId().toString());
		ref.put("status", status == null ? null : status.toString());
		ref.put("contentSha256", sha256);
		return ref;
	}
}
