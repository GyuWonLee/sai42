package a509.sai42.notice.version;

import java.sql.Timestamp;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * BE3 {@code sp_invalidate_analyses}(BE3 1차 설치본 {@code V202611052111_03}) 호출. {@code sai42.notice.cancellation.enabled=true}일
 * 때만 빈이 생긴다. 함수가 backend에 없거나 앱 권한이 없으면 호출이 실패하고, 취소 전환 전체가 롤백된다.
 *
 * <p>활성화 조건(BE3 11-05): 신청 단위 생성 경로, 전체 잠금·멱등 처리, 함수·권한, 취소/무효화 원자성·경합 검증 완료.
 * 그전에는 켜지 않는다.</p>
 */
@Component
@ConditionalOnProperty(prefix = "sai42.notice.cancellation", name = "enabled", havingValue = "true")
public class JdbcNoticeInvalidationGateway implements NoticeInvalidationGateway {

	private final NamedParameterJdbcTemplate jdbc;

	public JdbcNoticeInvalidationGateway(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	@Override
	@Transactional(propagation = Propagation.MANDATORY)
	public int invalidate(Invalidation request) {
		Integer affected = jdbc.queryForObject("""
			SELECT sp_invalidate_analyses(:id, :reason, :targetType, :targetId, :companyId, :producer, :occurredAt,
			                              :dataBasis)
			""", new MapSqlParameterSource().addValue("id", request.invalidationId())
			.addValue("reason", request.reason()).addValue("targetType", request.targetType())
			.addValue("targetId", request.targetId()).addValue("companyId", request.companyId(), java.sql.Types.OTHER)
			.addValue("producer", request.producer()).addValue("occurredAt", Timestamp.from(request.occurredAt()))
			.addValue("dataBasis", request.dataBasis(), java.sql.Types.VARCHAR), Integer.class);
		return affected == null ? 0 : affected;
	}

	@Override
	@Transactional(propagation = Propagation.MANDATORY)
	public boolean hasInvalidationTargets(java.util.UUID unitId) {
		return Boolean.TRUE.equals(jdbc.queryForObject("""
			SELECT EXISTS (SELECT 1 FROM fn_be3_invalidation_targets('NOTICE', :unit, NULL))
			""", new MapSqlParameterSource("unit", unitId), Boolean.class));
	}
}
