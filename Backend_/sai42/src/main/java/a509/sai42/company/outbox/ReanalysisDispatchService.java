package a509.sai42.company.outbox;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.api.CompanyAccess;
import a509.sai42.company.api.CompanyRole;
import a509.sai42.company.api.MembershipQueryService;

/**
 * 재분석 요청 전달 상태 조회(API 명세 6.20). `company` outbox(ERD 138) 한 행을 보여 준다.
 * <ul>
 *   <li>기업에 연결된 회원·관리자만(관리자 후보·승인 대기·다른 기업은 403)</li>
 *   <li>관리자는 기업의 모든 요청, 일반 회원은 본인이 일으킨 요청만. 그 밖·없는 요청은 404(존재를 드러내지 않음)</li>
 *   <li>요청자가 없는 시스템 요청(프로필 자동 확정 등)은 관리자만 본다</li>
 * </ul>
 */
@Service
public class ReanalysisDispatchService {

	private final NamedParameterJdbcTemplate jdbc;
	private final MembershipQueryService memberships;

	public ReanalysisDispatchService(NamedParameterJdbcTemplate jdbc, MembershipQueryService memberships) {
		this.jdbc = jdbc;
		this.memberships = memberships;
	}

	@Transactional(readOnly = true)
	public DispatchView find(UUID userId, UUID companyId, UUID dispatchRequestId) {
		CompanyAccess access = memberships.requireConnectedMember(userId, companyId);
		// 권한 밖 요청과 없는 요청을 같은 404로 묶으려고 요청자 조건을 조회 조건에 넣는다(행 존재를 드러내지 않음)
		return jdbc.query("""
			SELECT id, delivery_status, analysis_job_id, disposition, delivered_at, attempt_count, next_retry_at,
			       last_error
			FROM company_outbox_events
			WHERE id = :id AND company_id = :companyId
			  AND (:admin OR requested_by_user_id = :userId)
			""", new MapSqlParameterSource("id", dispatchRequestId).addValue("companyId", companyId)
			.addValue("admin", access.companyRole() == CompanyRole.ADMIN).addValue("userId", userId),
			(rs, rowNum) -> new DispatchView(rs.getObject("id", UUID.class), rs.getString("delivery_status"),
				rs.getObject("analysis_job_id", UUID.class), rs.getString("disposition"),
				instant(rs.getTimestamp("delivered_at")), rs.getInt("attempt_count"),
				instant(rs.getTimestamp("next_retry_at")), rs.getString("last_error")))
			.stream().findFirst()
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
	}

	private static Instant instant(Timestamp timestamp) {
		return timestamp == null ? null : timestamp.toInstant();
	}

	/**
	 * @param deliveryStatus QUEUED·DELIVERING·DELIVERED·FAILED. DELIVERED는 재분석 접수이지 분석 성공이 아니다
	 * @param analysisJobId  분석 작업 ID. DELIVERED일 때만
	 * @param disposition    CREATED·DUPLICATE·MERGED·STALE_IGNORED(OBSERVED는 `notice` 전용). DELIVERED일 때만
	 * @param deliveredAt    접수 시각. DELIVERED일 때만
	 * @param nextRetryAt    재시도 대기면 다음 시도 시각
	 * @param lastError      마지막 오류(저장할 때 마스킹됨). FAILED면 반드시 있다
	 */
	public record DispatchView(UUID dispatchRequestId, String deliveryStatus, UUID analysisJobId, String disposition,
							   Instant deliveredAt, int attemptCount, Instant nextRetryAt, String lastError) {
	}
}
