package a509.sai42.analysis.service;

import java.util.*;

import a509.sai42.analysis.api.AnalysisNoticeSource.Target;
import a509.sai42.analysis.eligibility.StructuredFilterResults;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.document.DocumentType;

/**
 * 부족 조건 → 회원이 채울 6.11 항목 키·6.12 문서 종류·묶음 키(§14, BE1 보완 키 확정). 8.2 {@code suggestedAction}과
 * 회사 단위 필요 정보 API가 같은 규칙을 쓴다.
 * <ul>
 *   <li>자동 추출 문서는 실적({@code PROJECT_EVIDENCE})·인증({@code CERTIFICATE})뿐이다. 매출·재무·규모·업종·지역은 문서 종류가 없다(null).
 *       FINANCIAL 문서는 보관만 되어 "자료를 올리면 판정된다"는 안내가 틀리기 때문이다.</li>
 *   <li>묶음 기준은 010 {@code comparison.subject}와 대상 코드(v3 {@code targetCode}, BE2가 {@code targets}에 싣는다). 인증
 *       ({@code SME_CONFIRMATION} 같은 확인서 포함)·규모는 대상 코드별로 나눈다. subject가 없거나 {@code OTHER}·제재처럼 회원이 채울 수 없는
 *       조건은 키를 만들지 않는다(미분류).</li>
 *   <li>업종 면허·지역은 010 비교기가 아니라 정형 제한 판정(112와 같은 값)으로 판정하므로 010 대상 코드와 무관하게 분류 하나로 묶는다.
 *       112 필터 행({@link #byStructuredFilter})도 같은 키가 되어, 같은 공고의 010 행과 겹치면 한 번만 센다.</li>
 *   <li>8.2는 아직 subject를 받지 않아 조건 분류(category)로 해석한다.</li>
 * </ul>
 */
public final class RequiredInformationActionResolver {

	/** 정형 제한 판정 사유 중 회사 정보 부족(판정기 {@code COMPANY_INFO_REQUIRED})인 것. 원문 확인·제재 미상은 회원이 채울 수 없어 넣지 않는다. */
	static final Map<String, Set<String>> STRUCTURED_COMPANY_INFO_REASONS = Map.of(
		StructuredFilterResults.INDUSTRY, Set.of("INDUSTRY_NOT_PROVIDED", "INDUSTRY_UNCONFIRMED"),
		StructuredFilterResults.REGION, Set.of("REGION_NOT_PROVIDED"));

	/** @param key 같은 정보를 기다리는 조건을 묶는 키. 대상 코드 여러 개(OR)는 정렬해 {@code |}로 잇는다 */
	public record Action(String key, String category, String requestedField, String documentType, List<Target> targets) {
		public Action {
			Objects.requireNonNull(key);
			Objects.requireNonNull(category);
			Objects.requireNonNull(requestedField);
			targets = List.copyOf(targets);
		}

		/** 8.2 {@code suggestedAction} 모양. 문서 종류가 없으면 키는 있고 값이 null이다. */
		public Map<String, String> suggestedAction() {
			Map<String, String> action = new LinkedHashMap<>();
			action.put("type", "ADD_INFORMATION");
			action.put("requestedField", requestedField);
			action.put("documentType", documentType);
			return Collections.unmodifiableMap(action);
		}
	}

	private RequiredInformationActionResolver() {
	}

	/** 010 subject 기준(회사 단위 API). */
	public static Optional<Action> bySubject(String subject, List<Target> targets) {
		if (subject == null) return Optional.empty();
		List<Target> sorted = sortedDistinct(targets);
		return switch (subject) {
			case "PERFORMANCE" -> Optional.of(performance());
			case "CERTIFICATION" -> Optional.of(new Action(key("CERTIFICATION", sorted), "CERTIFICATION", ProfileFields.CERTIFICATIONS,
				DocumentType.CERTIFICATE.name(), sorted));
			case "COMPANY_SIZE" -> Optional.of(new Action(key("COMPANY_SIZE", sorted), "COMPANY_SIZE", ProfileFields.COMPANY_SIZE, null, sorted));
			case "INDUSTRY_LICENSE" -> Optional.of(industry());
			case "REGION" -> Optional.of(region());
			default -> Optional.empty(); // SANCTION(공공 원천), OTHER, 아직 없는 subject(재무·인력·업력 등)
		};
	}

	/** 112 정형 제한 필터 행 기준(업종·지역). 회사 정보 부족 사유가 아니면 비어 있다(그 조건은 이 API에 넣지 않는다). */
	public static Optional<Action> byStructuredFilter(String ruleCode, String reason) {
		if (ruleCode == null || !STRUCTURED_COMPANY_INFO_REASONS.getOrDefault(ruleCode, Set.of()).contains(reason)) return Optional.empty();
		return Optional.of(StructuredFilterResults.INDUSTRY.equals(ruleCode) ? industry() : region());
	}

	/** 조건 분류(category) 기준(8.2). */
	public static Optional<Action> byCategory(String category) {
		if (category == null) return Optional.empty();
		return switch (category) {
			case "PROJECT_EXPERIENCE" -> Optional.of(performance());
			case "ANNUAL_REVENUE" -> Optional.of(new Action("ANNUAL_REVENUE", "ANNUAL_REVENUE", ProfileFields.ANNUAL_REVENUE, null, List.of()));
			case "CERTIFICATION" -> Optional.of(new Action("CERTIFICATION", "CERTIFICATION", ProfileFields.CERTIFICATIONS,
				DocumentType.CERTIFICATE.name(), List.of()));
			default -> Optional.empty();
		};
	}

	private static Action performance() {
		return new Action("PERFORMANCE", "PERFORMANCE", "project", DocumentType.PROJECT_EVIDENCE.name(), List.of());
	}

	/** 나라장터 면허 제한은 업종 코드로 판정한다({@code industryCodes}, 정형 판정기). */
	private static Action industry() {
		return new Action("INDUSTRY_LICENSE", "INDUSTRY_LICENSE", ProfileFields.INDUSTRY_CODES, null, List.of());
	}

	/** 지역 판정은 본사 지역을 먼저 본다(지사 {@code branchRegions}는 보조). */
	private static Action region() {
		return new Action("REGION", "REGION", ProfileFields.HEADQUARTERS_REGION, null, List.of());
	}

	private static String key(String category, List<Target> targets) {
		if (targets.isEmpty()) return category;
		StringJoiner codes = new StringJoiner("|");
		targets.forEach(target -> codes.add(target.code()));
		return category + ":" + codes;
	}

	private static List<Target> sortedDistinct(List<Target> targets) {
		Map<String, Target> byCode = new TreeMap<>();
		for (Target target : targets == null ? List.<Target>of() : targets) byCode.putIfAbsent(target.code(), target);
		return List.copyOf(byCode.values());
	}
}
