package a509.sai42.notice.query;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import a509.sai42.notice.query.NoticeViews.OneLineSummary;

/**
 * 공고 목록·상세(7.1·7.2)의 {@code oneLineSummary}(DTL-001B). 원천은 162 {@code notice_result_summary}(AI 구조화 FINAL의 summary).
 *
 * <p>아래를 모두 만족할 때만 준다. 아니면 null(제안 B, BE3·AI·FE 11-11 회신):</p>
 * <ol>
 *   <li>그 버전에 현재 채택 묶음이 있고, 그 묶음의 S2가 OVERVIEW 영역을 채택했다(S2는 요약 파생 상태가 INVALID·FAILED·NOT_EXECUTED면
 *       OVERVIEW를 채택하지 않는다).</li>
 *   <li>OVERVIEW를 채택한 R의 요약이 {@code AI_DRAFT}이고 문장이 있다. OVERVIEW를 채택한 R이 여럿이면 문장이 모두 같을 때만 주고(대표 id는
 *       가장 작은 요약 id), 문장이 서로 다르면 고르지 않는다. 문장이 없는 R(요약 없음·실패·상한 초과)은 비교에서 빠진다.</li>
 *   <li>문장은 응답에서만 줄바꿈·연속 공백을 공백 하나로 줄이고 앞뒤를 자른다(AI가 한 줄을 보장하지 않음, BE3 11-11). 고친 뒤
 *       비었거나 100자를 넘으면 null. 162 원문과 봉인 해시는 그대로다.</li>
 *   <li>버전 품질이 BLOCKED가 아니다(추천 카드 근거 열람·basicSummary와 같은 기준).</li>
 * </ol>
 * 사람 검수 전(자동 채택) 요약이므로 FE는 "AI 초안"을 표시한다. 요약이 없거나 실패해도 공고·채택은 막지 않는다.
 */
@Component
public class NoticeOneLineSummaryReader {

	private final NamedParameterJdbcTemplate jdbc;

	public NoticeOneLineSummaryReader(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/** @return 버전 → 한 줄 요약(줄 수 없는 버전은 빠진다) */
	public Map<UUID, OneLineSummary> read(Collection<UUID> revisionIds) {
		if (revisionIds == null || revisionIds.isEmpty()) {
			return Map.of();
		}
		Map<UUID, List<OneLineSummary>> found = new HashMap<>();
		jdbc.query("""
			SELECT DISTINCT p.opportunity_revision_id AS revision_id, s.id, s.summary_text
			FROM notice_adoption_pointer p
			JOIN notice_adoption_bundle b ON b.id = p.adoption_bundle_id
			JOIN notice_review_area_adoption a ON a.review_snapshot_id = b.review_snapshot_id AND a.area = 'OVERVIEW'
			JOIN notice_result_summary s ON s.result_set_id = a.result_set_id
			JOIN opportunity_revision r ON r.id = p.opportunity_revision_id
			WHERE p.opportunity_revision_id IN (:ids)
			  AND r.overall_status IS DISTINCT FROM 'BLOCKED'
			  AND s.summary_status = 'AI_DRAFT' AND s.summary_text IS NOT NULL
			""", new MapSqlParameterSource("ids", revisionIds), rs -> {
			UUID revision = rs.getObject("revision_id", UUID.class);
			found.computeIfAbsent(revision, k -> new java.util.ArrayList<>()).add(
				new OneLineSummary(rs.getObject("id", UUID.class), revision, rs.getString("summary_text")));
		});
		Map<UUID, OneLineSummary> result = new HashMap<>();
		found.forEach((revision, summaries) -> {
			OneLineSummary picked = pick(summaries);
			if (picked != null) {
				result.put(revision, picked);
			}
		});
		return result;
	}

	/**
	 * 같은 버전의 후보 요약들 → 보여 줄 문장으로 고친 값({@link #display})이 모두 같으면 가장 작은 id의 요약(문장은 고친 값), 아니면 null.
	 * 고친 뒤 비었거나 100자를 넘어도 null.
	 */
	static OneLineSummary pick(List<OneLineSummary> summaries) {
		if (summaries.isEmpty()) {
			return null;
		}
		List<String> shown = summaries.stream().map(s -> display(s.text())).distinct().toList();
		if (shown.size() != 1 || shown.getFirst() == null) {
			return null;
		}
		OneLineSummary first = summaries.stream().min(java.util.Comparator.comparing(s -> s.summaryId().toString())).orElseThrow();
		return new OneLineSummary(first.summaryId(), first.noticeVersionId(), shown.getFirst());
	}

	private static final java.util.regex.Pattern WHITESPACE = java.util.regex.Pattern.compile("[\\s\\u2028\\u2029]+",
		java.util.regex.Pattern.UNICODE_CHARACTER_CLASS);

	/**
	 * 응답에 보여 줄 문장(BE3 11-11): 줄바꿈을 포함한 연속 공백을 공백 하나로 줄이고 앞뒤 공백을 자른다. 162에는 원문 그대로
	 * 저장하고 봉인 해시도 원문 기준이며, 응답에서만 고친다. 고친 뒤 비었거나 100자(글자 수)를 넘으면 null.
	 */
	static String display(String text) {
		if (text == null) {
			return null;
		}
		String shown = WHITESPACE.matcher(text).replaceAll(" ").strip();
		return shown.isEmpty() || shown.codePointCount(0, shown.length()) > a509.sai42.notice.structuring.ResultSummary.MAX_TEXT_LENGTH
			? null : shown;
	}

	public OneLineSummary read(UUID revisionId) {
		return read(List.of(revisionId)).get(revisionId);
	}

}
