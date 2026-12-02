package a509.sai42.notice.quality;

import java.util.List;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

/**
 * 품질 하향 시 추천 게시 차단(BE3 {@code sp_block_recommendations}, C02 4.1). 품질 전이와 같은 트랜잭션에서 부른다.
 *
 * <ol>
 *   <li>전이 전에 002 → 003 체인(대상 + 직속 신청 단위) 배타 잠금을 먼저 잡는다({@code fn_be3_lock_revision_chain}).
 *       BE3 차단 함수가 같은 순서로 잠그므로 잠금 순서가 뒤집히지 않는다.</li>
 *   <li>015 전이를 기록한 뒤(자식 단위 미러 포함, 같은 seq), 다음 품질이 게시 불가({@code fn_quality_policy})면
 *       대상 003 id·그 seq로 <b>한 번</b> 호출한다. 함수가 직속 신청 단위까지 함께 막는다.</li>
 * </ol>
 *
 * <p>스위치 {@code sai42.notice.quality.block-recommendations-enabled}(기본 꺼짐). 앱 역할의 실행 권한은 인프라가
 * {@code sp_configure_be3_runtime_role}을 실행해야 생기므로, 그 전에는 끈 채로 둔다(켜면 권한 오류로 전이 TX가 롤백된다).</p>
 */
@Component
public class QualityDowngradeBlocker {

	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper jsonMapper;
	private final boolean enabled;

	public QualityDowngradeBlocker(NamedParameterJdbcTemplate jdbc, JsonMapper jsonMapper,
		@Value("${sai42.notice.quality.block-recommendations-enabled:false}") boolean enabled) {
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
		this.enabled = enabled;
	}

	public boolean enabled() {
		return enabled;
	}

	/** 전이 전에 부른다. 꺼져 있으면 아무것도 하지 않는다. */
	void lockChain(UUID revisionId) {
		if (!enabled) {
			return;
		}
		List<UUID> chain = jdbc.queryForList("""
			SELECT id FROM opportunity_revision WHERE id = :rev
			UNION ALL
			SELECT id FROM opportunity_revision WHERE parent_opportunity_revision_id = :rev
			""", new MapSqlParameterSource("rev", revisionId), UUID.class);
		jdbc.queryForList("SELECT fn_be3_lock_revision_chain(CAST(:ids AS uuid[]), true)",
			new MapSqlParameterSource("ids", chain.stream().map(UUID::toString).toArray(String[]::new)), Object.class);
	}

	/**
	 * 전이·미러 기록 뒤에 부른다. 다음 품질이 게시 불가일 때만 차단 함수를 부른다.
	 *
	 * @return 막은 추천 수(꺼져 있거나 게시 가능이면 0)
	 */
	int blockIfDenied(UUID revisionId, long seq, QualityState next, String reason) {
		if (!enabled) {
			return 0;
		}
		Boolean allowed = jdbc.queryForObject("""
			SELECT allowed_for_publication FROM fn_quality_policy(:overall, CAST(:state AS jsonb))
			""", new MapSqlParameterSource("overall", next.overallStatus())
			.addValue("state", jsonMapper.writeValueAsString(next.stateJson())), Boolean.class);
		if (Boolean.TRUE.equals(allowed)) {
			return 0;
		}
		Integer blocked = jdbc.queryForObject("SELECT sp_block_recommendations(:rev, :seq, :reason)",
			new MapSqlParameterSource("rev", revisionId).addValue("seq", seq).addValue("reason", reason), Integer.class);
		return blocked == null ? 0 : blocked;
	}
}
