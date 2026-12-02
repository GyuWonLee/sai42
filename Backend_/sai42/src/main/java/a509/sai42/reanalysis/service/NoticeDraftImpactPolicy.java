package a509.sai42.reanalysis.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import a509.sai42.reanalysis.api.NoticeDraftChangeSource.Comparison;
import a509.sai42.reanalysis.api.NoticeDraftChangeSource.FieldChange;
import tools.jackson.databind.JsonNode;

/**
 * 정정 DRAFT 비교 결과(BE2 {@code NoticeDraftChangeSource})를 게시 보호 관점으로 판정한다(정정 DRAFT 제안 2장, BE2 11-07 표본).
 * 상태가 없는 순수 규칙이며 호출 시점(소비 시점)은 BE2와 합의한 뒤 연결한다.
 * <ul>
 *   <li>DRAFT 차이만으로는 기존 게시를 철회하지 않는다. 공식 취소·품질 하향·근거 철회는 각자 기존 무효화·차단 경로를 따른다.</li>
 *   <li>원문 링크·기관 이름만 바뀌면({@code DISPLAY_ONLY}) 기존 게시를 유지하고 새 DRAFT를 분석 입력으로 쓰지 않는다.
 *       공고명은 관심 범위 분류 입력이라 표시 전용이 아니다.</li>
 *   <li>분석 입력이 바뀌면({@code ANALYSIS_INPUT_CHANGED}) 기존 게시를 유지하고 변경 신호만 남긴다. 정정 FINALIZED → READY·채택 뒤
 *       재분석한다.</li>
 *   <li>첨부 해시가 없어 비교할 수 없거나({@code documentsComparable=false}), 게시 분석의 버전이 비교 기준(현재 공개 버전)과 다르면
 *       {@code UNDETERMINED}로 보류·관측한다. 임의 판정하지 않는다.</li>
 * </ul>
 * 신청 단위는 {@code publishedVersionId}가 단위 003이고 실제 비교 기준은 그 부모 공고 003이다. 게시 분석은 단위 003 기준이므로
 * {@code publishedVersionId}와 대조한다(부모 기준 id는 판정에 필요하지 않다).
 */
public final class NoticeDraftImpactPolicy {

	public enum Impact { NO_DRAFT, DISPLAY_ONLY, ANALYSIS_INPUT_CHANGED, UNDETERMINED }

	/**
	 * @param impact             판정
	 * @param retractPublication 항상 false(DRAFT 차이로 철회하지 않음)
	 * @param recordSignal       변경 신호를 남겨야 하면 true
	 * @param inputChanges       분석 입력으로 본 변경(항목 ID, 첨부는 {@code document:<원천 키>})
	 * @param reason             판정 근거 코드
	 */
	public record Assessment(Impact impact, boolean retractPublication, boolean recordSignal, List<String> inputChanges,
		String reason) {
		public Assessment {
			Objects.requireNonNull(impact);
			inputChanges = List.copyOf(inputChanges);
			if (retractPublication) throw new IllegalArgumentException("A draft difference never retracts a publication");
		}
	}

	/**
	 * 표시 전용 항목. 공고명은 BE2 관심 범위 분류에 쓰여 대상 기업 범위가 달라질 수 있으므로 분석 입력이다.
	 * 기관은 이름만 바뀐 경우에 한해 표시 전용이고 코드가 바뀌면 분석 입력 변경이다.
	 */
	static final Set<String> DISPLAY_ITEMS = Set.of("link/NOTICE_DETAIL");
	static final String ORGANIZATION_PREFIX = "organization/";

	/**
	 * @param comparison         BE2 비교 결과
	 * @param publishedRevisionId 판정 대상 게시 분석의 공고 버전(101 opportunity_revision_id, 신청 단위면 단위 003)
	 */
	public Assessment assess(Comparison comparison, UUID publishedRevisionId) {
		Objects.requireNonNull(comparison);
		Objects.requireNonNull(publishedRevisionId);
		if (!publishedRevisionId.equals(comparison.publishedVersionId())) {
			return new Assessment(Impact.UNDETERMINED, false, true, List.of(), "BASE_VERSION_MISMATCH");
		}
		if (comparison.draftVersionId() == null) {
			if (!comparison.fields().isEmpty() || !comparison.documents().isEmpty()) {
				return new Assessment(Impact.UNDETERMINED, false, true, List.of(), "CHANGES_WITHOUT_DRAFT");
			}
			return new Assessment(Impact.NO_DRAFT, false, false, List.of(), "NO_DRAFT");
		}
		List<String> input = new ArrayList<>();
		for (FieldChange field : comparison.fields()) {
			if (!displayOnly(field)) input.add(field.itemId());
		}
		comparison.documents().forEach(document -> input.add("document:" + document.sourceDocumentKey()));
		if (!comparison.documentsComparable()) {
			return new Assessment(Impact.UNDETERMINED, false, true, input, "DOCUMENTS_NOT_COMPARABLE");
		}
		if (!input.isEmpty()) {
			return new Assessment(Impact.ANALYSIS_INPUT_CHANGED, false, true, input, "ANALYSIS_INPUT_CHANGED");
		}
		return comparison.fields().isEmpty()
			? new Assessment(Impact.NO_DRAFT, false, false, List.of(), "NO_DIFFERENCE")
			: new Assessment(Impact.DISPLAY_ONLY, false, false, List.of(), "DISPLAY_ONLY");
	}

	private static boolean displayOnly(FieldChange field) {
		if (DISPLAY_ITEMS.contains(field.itemId())) return true;
		if (field.itemId() == null || !field.itemId().startsWith(ORGANIZATION_PREFIX)) return false;
		String before = code(field.before());
		String after = code(field.after());
		return before != null && before.equals(after);
	}

	// BE2 기관 값 {"code","name"}의 코드(11-07 합의 형식). 객체가 아니거나 코드가 없으면 null(판단할 수 없으므로 분석 입력 변경으로 본다).
	// 화면 표시 문자열 "이름 (코드)"는 이름에 괄호가 있으면 깨지므로 잘라서 해석하지 않는다.
	private static String code(JsonNode value) {
		if (value == null || !value.isObject()) return null;
		JsonNode code = value.get("code");
		return code == null || !code.isString() || code.asString().isBlank() ? null : code.asString().strip();
	}
}
