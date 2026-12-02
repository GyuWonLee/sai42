package a509.sai42.analysis.repository;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import a509.sai42.analysis.api.PendingNoticeCorrection;
import tools.jackson.databind.json.JsonMapper;

/**
 * 게시 분석마다 가장 최근 정정 DRAFT 관측(V202611072400_03 {@code analysis_correction_observations})을 8.2·8.1 신호로 바꾼다.
 * <ul>
 *   <li>최신 관측이 {@code ANALYSIS_INPUT_CHANGED}·{@code UNDETERMINED}일 때만 신호를 만든다. 표시 전용·DRAFT 없음은 신호 없음.</li>
 *   <li>항목 코드는 BE2 정정 비교 항목 ID 그대로, 첨부({@code document:<원천 키>})는 {@code documents} 하나로 묶는다.
 *       첨부를 비교할 수 없어 보류한 관측({@code DOCUMENTS_NOT_COMPARABLE})도 {@code documents}를 넣는다.</li>
 *   <li>정정 확정 뒤 새 분석이 게시되면 새 분석에는 관측이 없어 신호가 사라진다.</li>
 * </ul>
 */
@Repository
public class NoticeCorrectionSignalRepository {

	static final Set<String> SIGNAL_IMPACTS = Set.of("ANALYSIS_INPUT_CHANGED", "UNDETERMINED");

	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper json = new JsonMapper();

	public NoticeCorrectionSignalRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	public Map<UUID, PendingNoticeCorrection> latest(Collection<UUID> analyses) {
		Map<UUID, PendingNoticeCorrection> result = new HashMap<>();
		if (analyses == null || analyses.isEmpty()) return result;
		jdbc.query("""
			SELECT DISTINCT ON (o.analysis_id) o.analysis_id, o.impact, o.reason, o.input_changes_json::text AS changes, o.observed_at,
			    d.source_notice_order
			FROM analysis_correction_observations o
			LEFT JOIN opportunity_revision d ON d.id = o.draft_version_id
			WHERE o.analysis_id IN (:analyses)
			ORDER BY o.analysis_id, o.observed_at DESC, o.id DESC
			""", new MapSqlParameterSource("analyses", analyses), rs -> {
			if (!SIGNAL_IMPACTS.contains(rs.getString("impact"))) return;
			Set<String> fields = new LinkedHashSet<>();
			for (var change : json.readTree(rs.getString("changes"))) {
				String code = change.asString();
				fields.add(code.startsWith("document:") ? "documents" : code);
			}
			if ("DOCUMENTS_NOT_COMPARABLE".equals(rs.getString("reason"))) fields.add("documents");
			Timestamp observed = rs.getTimestamp("observed_at");
			result.put(rs.getObject("analysis_id", UUID.class), new PendingNoticeCorrection(rs.getString("source_notice_order"),
				observed.toInstant(), new ArrayList<>(fields)));
		});
		return result;
	}

	public PendingNoticeCorrection latest(UUID analysis) {
		return latest(List.of(analysis)).get(analysis);
	}
}
