package a509.sai42.user;

import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 회원 탈퇴 때 바로 파기하는 본인 자료(탈퇴 트랜잭션 안). JPA로 바꾼 요청 행을 먼저 반영(flush)한 뒤 불러야
 * 커밋 때 엔티티가 옛 메모·사유로 덮어쓰지 않는다.
 * <ul>
 *   <li>가입 요청(057): 요청 메모·반려 사유를 비운다(지난 요청·다른 기업 포함)</li>
 *   <li>소속 확인·이의제기(126): 반려 사유만 고정 문구로 바꾼다(반려 건은 사유가 있어야 한다).
 *       제출 서류 목록은 서류 파기 작업이 파일 위치를 읽고, 확인 근거는 기업 확인·운영자 감사 기록이라 남긴다</li>
 *   <li>알림 설정(146)·알림 발송 기록(147): 행을 지운다</li>
 * </ul>
 * 동의 이력(145)·회원 이력(155)·감사(141)는 증빙·보안 기록이라 남긴다.
 */
@Repository
class WithdrawnUserDataRepository {

	// 126 rejection_reason: 반려 건(REJECTED)은 비울 수 없어 지운 까닭을 남긴다
	static final String PURGED_REJECTION_REASON = "회원 탈퇴로 삭제됨";

	private final JdbcTemplate jdbc;

	WithdrawnUserDataRepository(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	void purge(UUID userId) {
		jdbc.update("""
			UPDATE company_join_requests SET request_note = NULL, rejection_reason = NULL, version = version + 1
			WHERE requester_user_id = ? AND (request_note IS NOT NULL OR rejection_reason IS NOT NULL)
			""", userId);
		jdbc.update("""
			UPDATE company_affiliation_requests SET rejection_reason = ?, version = version + 1
			WHERE requester_user_id = ? AND rejection_reason IS NOT NULL
			""", PURGED_REJECTION_REASON, userId);
		jdbc.update("DELETE FROM user_notification_preferences WHERE user_id = ?", userId);
		jdbc.update("DELETE FROM notification_deliveries WHERE user_id = ?", userId);
	}
}
