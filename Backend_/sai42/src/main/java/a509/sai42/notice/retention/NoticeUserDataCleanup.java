package a509.sai42.notice.retention;

import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 탈퇴한 사용자의 BE2 개인 공고 상태 삭제(BE1 122 탈퇴 정리 협의 2026-11-06).
 *
 * <ul>
 *   <li>대상: 149 {@code user_notice_states}(숨김·열람 기록). 사용자 단위라 기업 추천 결과에 영향이 없다.</li>
 *   <li>저장 공고({@code saved_opportunities})·체크리스트 담당자 기록은 기업 기록이라 지우지 않는다(사용자 행은 BE1이 익명화해 유지).</li>
 *   <li>BE1 탈퇴 처리 트랜잭션 안에서만 부른다(MANDATORY).</li>
 * </ul>
 */
@Service
public class NoticeUserDataCleanup {

	private final NamedParameterJdbcTemplate jdbc;

	public NoticeUserDataCleanup(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * @return 지운 숨김·열람 기록 수
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public int deleteForWithdrawnUser(UUID userId) {
		Objects.requireNonNull(userId, "userId");
		return jdbc.update("DELETE FROM user_notice_states WHERE user_id = :user", new MapSqlParameterSource("user", userId));
	}
}
