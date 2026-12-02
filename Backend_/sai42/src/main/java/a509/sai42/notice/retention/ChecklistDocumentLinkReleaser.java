package a509.sai42.notice.retention;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 삭제된 기업 문서의 체크리스트 연결 해제(BE1 122 협의 2026-11-06).
 *
 * <ul>
 *   <li>BE1은 문서 행을 물리 삭제하지 않고 {@code document_status = DELETED}로만 바꾼다. 그래서 FK 충돌은 없지만, 살아 있는 연결
 *       (PROPOSED·CONFIRMED)이 남으면 준비 화면에 계속 보인다 → 그 연결을 {@code RELEASED}로 바꾼다.</li>
 *   <li>이미 RELEASED·REJECTED인 연결은 그대로 둔다(다시 불러도 0건, 멱등).</li>
 *   <li>BE1 문서 삭제 트랜잭션 안에서만 부른다(MANDATORY).</li>
 * </ul>
 */
@Service
public class ChecklistDocumentLinkReleaser {

	private final NamedParameterJdbcTemplate jdbc;

	public ChecklistDocumentLinkReleaser(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * @return RELEASED로 바꾼 연결 수
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public int releaseByCompanyDocument(UUID companyDocumentId, Instant releasedAt) {
		Objects.requireNonNull(companyDocumentId, "companyDocumentId");
		Objects.requireNonNull(releasedAt, "releasedAt");
		return jdbc.update("""
			UPDATE checklist_document_links
			SET link_status = 'RELEASED', released_at = :releasedAt
			WHERE company_document_id = :document AND link_status IN ('PROPOSED', 'CONFIRMED')
			""", new MapSqlParameterSource().addValue("document", companyDocumentId)
			.addValue("releasedAt", Timestamp.from(releasedAt)));
	}
}
