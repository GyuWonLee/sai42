package a509.sai42.notice.memo;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.response.ErrorBody.FieldErrorDetail;
import a509.sai42.company.api.CompanyAccess;
import a509.sai42.company.api.CompanyRole;
import a509.sai42.company.api.MembershipQueryService;

/**
 * 공고별 기업 팀 메모(ERD 148, API-TBD-020).
 *
 * <ul>
 *   <li><b>권한</b>: 그 기업의 연결 회원·관리자만 조회·작성({@link MembershipQueryService#requireConnectedMember}: 관리자 후보 403
 *       AFFILIATION_VERIFICATION_REQUIRED, 가입 승인 대기·다른 기업 403 COMPANY_ACCESS_DENIED). 수정·삭제는 작성자 또는 같은 기업
 *       관리자만(403 ROLE_NOT_ALLOWED).</li>
 *   <li><b>대상</b>: {@code noticeId} = 공고(ANNOUNCEMENT) 또는 신청 단위 002. 없으면 404.</li>
 *   <li><b>본문</b>: 앞뒤 공백 제거 후 1~{@value #MAX_BODY}자(422). HTML은 저장 그대로, 출력 이스케이프는 화면이 한다.</li>
 *   <li><b>낙관적 잠금</b>: 수정·삭제는 version이 다르면 412 VERSION_CONFLICT. 삭제는 soft delete이고 목록에서 빠진다.</li>
 * </ul>
 */
@Service
public class NoticeMemoService {

	static final int MAX_BODY = 2000;

	private final MembershipQueryService memberships;
	private final NamedParameterJdbcTemplate jdbc;
	private final Clock clock;

	public NoticeMemoService(MembershipQueryService memberships, NamedParameterJdbcTemplate jdbc, Clock clock) {
		this.memberships = memberships;
		this.jdbc = jdbc;
		this.clock = clock;
	}

	@Transactional(readOnly = true)
	public List<Memo> list(UUID userId, UUID companyId, UUID noticeId) {
		memberships.requireConnectedMember(userId, companyId);
		requireNotice(noticeId);
		return jdbc.query(SELECT + """
			 WHERE m.company_id = :company AND m.opportunity_id = :notice AND m.deleted_at IS NULL
			ORDER BY m.created_at DESC, m.id DESC
			""", new MapSqlParameterSource().addValue("company", companyId).addValue("notice", noticeId),
			(rs, n) -> memo(rs, userId));
	}

	@Transactional
	public Memo create(UUID userId, UUID companyId, UUID noticeId, String body) {
		memberships.requireConnectedMember(userId, companyId);
		requireNotice(noticeId);
		String text = body(body);
		UUID id = IdGenerator.newId();
		Instant now = clock.instant();
		jdbc.update("""
			INSERT INTO company_notice_memos (id, created_at, company_id, opportunity_id, author_user_id, body, version, updated_at)
			VALUES (:id, :now, :company, :notice, :author, :body, 0, :now)
			""", new MapSqlParameterSource().addValue("id", id).addValue("now", Timestamp.from(now))
			.addValue("company", companyId).addValue("notice", noticeId).addValue("author", userId).addValue("body", text));
		return find(id, companyId, noticeId, userId, false).orElseThrow();
	}

	@Transactional
	public Memo update(UUID userId, UUID companyId, UUID noticeId, UUID memoId, String body, Long version) {
		CompanyAccess access = memberships.requireConnectedMember(userId, companyId);
		String text = body(body);
		Memo memo = editable(access, companyId, noticeId, memoId, version);
		jdbc.update("UPDATE company_notice_memos SET body = :body, version = version + 1 WHERE id = :id",
			new MapSqlParameterSource().addValue("id", memo.memoId()).addValue("body", text));
		return find(memoId, companyId, noticeId, userId, false).orElseThrow();
	}

	/**
	 * 삭제한 메모의 본문을 대신하는 문구. 본문 칸은 비울 수 없어(NOT NULL·공백 금지) 원문 대신 이 값을 둔다.
	 * 원문은 삭제 즉시 지운다(약관·개인정보 처리방침 검토 2026-11-09: 지운 메모 내용을 기업 정리 때까지 남기지 않음).
	 */
	static final String DELETED_BODY = "[삭제된 메모]";

	@Transactional
	public void delete(UUID userId, UUID companyId, UUID noticeId, UUID memoId, Long version) {
		CompanyAccess access = memberships.requireConnectedMember(userId, companyId);
		Memo memo = editable(access, companyId, noticeId, memoId, version);
		jdbc.update("""
			UPDATE company_notice_memos SET deleted_at = :now, body = :deleted, version = version + 1 WHERE id = :id
			""", new MapSqlParameterSource().addValue("id", memo.memoId()).addValue("deleted", DELETED_BODY)
			.addValue("now", Timestamp.from(clock.instant())));
	}

	private Memo editable(CompanyAccess access, UUID companyId, UUID noticeId, UUID memoId, Long version) {
		if (version == null) {
			throw validation("version", "version은 필수입니다.");
		}
		Memo memo = find(memoId, companyId, noticeId, access.userId(), true)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
		if (!memo.authorUserId().equals(access.userId()) && access.companyRole() != CompanyRole.ADMIN) {
			throw new BusinessException(CommonErrorCode.ROLE_NOT_ALLOWED, "작성자나 기업 관리자만 바꿀 수 있습니다.");
		}
		if (memo.version() != version) {
			throw new BusinessException(CommonErrorCode.VERSION_CONFLICT);
		}
		return memo;
	}

	private Optional<Memo> find(UUID memoId, UUID companyId, UUID noticeId, UUID viewerId, boolean lock) {
		return jdbc.query(SELECT + """
			 WHERE m.id = :id AND m.company_id = :company AND m.opportunity_id = :notice AND m.deleted_at IS NULL
			""" + (lock ? " FOR UPDATE OF m" : ""), new MapSqlParameterSource().addValue("id", memoId)
			.addValue("company", companyId).addValue("notice", noticeId), (rs, n) -> memo(rs, viewerId)).stream().findFirst();
	}

	private static final String SELECT = """
		SELECT m.id, m.opportunity_id, m.author_user_id, u.display_name, m.body, m.version, m.created_at, m.updated_at
		FROM company_notice_memos m JOIN users u ON u.id = m.author_user_id
		""";

	private static Memo memo(ResultSet rs, UUID viewerId) throws SQLException {
		UUID author = rs.getObject("author_user_id", UUID.class);
		return new Memo(rs.getObject("id", UUID.class), rs.getObject("opportunity_id", UUID.class), author,
			rs.getString("display_name"), rs.getString("body"), rs.getLong("version"),
			rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant(), author.equals(viewerId));
	}

	private void requireNotice(UUID noticeId) {
		Boolean exists = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM opportunity WHERE id = :id)",
			new MapSqlParameterSource("id", noticeId), Boolean.class);
		if (!Boolean.TRUE.equals(exists)) {
			throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);
		}
	}

	private static String body(String body) {
		String text = body == null ? "" : body.strip();
		if (text.isEmpty()) {
			throw validation("body", "메모 내용을 입력해 주세요.");
		}
		if (text.length() > MAX_BODY) {
			throw validation("body", "메모는 " + MAX_BODY + "자 이하입니다.");
		}
		return text;
	}

	private static BusinessException validation(String field, String message) {
		return new BusinessException(CommonErrorCode.VALIDATION_ERROR, CommonErrorCode.VALIDATION_ERROR.message(),
			List.of(new FieldErrorDetail(field, message)));
	}

	/**
	 * @param mine 요청자가 작성자인지(화면의 수정·삭제 버튼용. 관리자는 남의 메모도 수정·삭제 가능)
	 */
	public record Memo(UUID memoId, UUID noticeId, UUID authorUserId, String authorName, String body, long version,
					   Instant createdAt, Instant updatedAt, boolean mine) {
	}

	public record MemoRequest(String body, Long version) {
	}
}
