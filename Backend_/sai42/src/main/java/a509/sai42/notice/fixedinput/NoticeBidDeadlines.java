package a509.sai42.notice.fixedinput;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.notice.query.NoticeBidInfoReader;

/**
 * 고정 입력에 넣을 공고 기준일(BE3 11-11: 010 판정 기준일 referenceBasis NOTICE_DATE·REGISTRATION_DEADLINE·BID_DEADLINE,
 * 포트 {@code FixedInput}에 넣을 네 칸).
 *
 * <ul>
 *   <li>공고 버전(003) 단위. 신청 단위 버전이면 부모 공고 버전의 값(고정 입력과 같은 규칙). 원천 목록 항목이 바뀌면(정정 차수가 같아도)
 *       새 버전이 된다(버전 식별 input_hash = 목록 항목 원문 전체 해시).</li>
 *   <li>입찰 마감: 123 {@code source_schedule_key = bidClseDt}(APPLICATION, 대표 마감 v1의 필수 마감) {@code ends_at}.</li>
 *   <li>등록 마감: {@code source_schedule_key = bidQlfctRgstDt}(REGISTRATION) {@code ends_at}. 2026-11-11부터 저장하므로 그 전에 만든
 *       버전은 null.</li>
 *   <li>이 차수 게시일({@code published}): 003 {@code notice_published_at}(수집 때 {@code bidNtceDt}를 버전에 고정). 그 칸이 비어 있는
 *       예전 버전만 그 버전이 봉인한 목록 원문의 {@code bidNtceDt}를 읽는다({@link NoticeBidInfoReader}, 원문 보관 기한이 지나면 null).</li>
 *   <li>최초 게시일({@code originalPublished}, BE3 11-11: "공고일 기준 최근 N년"은 최초 게시일로 판정): 같은 공고의 원천 차수
 *       {@value #ORIGINAL_ORDER} 버전 게시일(위와 같은 규칙, 여러 버전이면 버전 번호가 가장 낮은 값 있는 것). 이 버전이 000 차수면 같은 값.
 *       000 차수 버전을 수집하지 못했으면 null — BE3는 판정 불가로 본다.</li>
 *   <li>원천 필드 하나당 한 행(버전·원천 키 유일)이라 고를 일이 없다. 행이 없거나 해석 실패(FAILED, 시각 없음)면 null.</li>
 * </ul>
 */
@Component
public class NoticeBidDeadlines {

	/** 나라장터 최초 공고 차수. */
	static final String ORIGINAL_ORDER = "000";

	/**
	 * @param bidClose          입찰 마감(없으면 null)
	 * @param registration      입찰참가자격 등록 마감(없으면 null)
	 * @param published         이 차수 게시(입찰공고) 일시(없으면 null)
	 * @param originalPublished 최초(000 차수) 게시 일시(없으면 null)
	 */
	public record Deadlines(Instant bidClose, Instant registration, Instant published, Instant originalPublished) {
	}

	private final NamedParameterJdbcTemplate jdbc;
	private final NoticeBidInfoReader bidInfo;

	public NoticeBidDeadlines(NamedParameterJdbcTemplate jdbc, NoticeBidInfoReader bidInfo) {
		this.jdbc = jdbc;
		this.bidInfo = bidInfo;
	}

	/** @return 버전이 없으면 empty */
	@Transactional(readOnly = true)
	public Optional<Deadlines> read(UUID noticeVersionId) {
		return jdbc.query("""
			SELECT b.id AS basis, b.opportunity_id, b.source_notice_order, b.notice_published_at,
			       (SELECT d.ends_at FROM opportunity_deadlines d
			        WHERE d.opportunity_revision_id = b.id
			          AND d.source_schedule_key = 'bidClseDt' AND d.interpretation_status = 'SUCCEEDED') AS bid_close,
			       (SELECT d.ends_at FROM opportunity_deadlines d
			        WHERE d.opportunity_revision_id = b.id
			          AND d.source_schedule_key = 'bidQlfctRgstDt' AND d.interpretation_status = 'SUCCEEDED') AS registration
			FROM opportunity_revision r
			JOIN opportunity_revision b ON b.id = coalesce(r.parent_opportunity_revision_id, r.id)
			WHERE r.id = :rev
			""", new MapSqlParameterSource("rev", noticeVersionId), (rs, n) -> {
			UUID basis = rs.getObject("basis", UUID.class);
			Instant published = published(basis, instant(rs.getTimestamp("notice_published_at")));
			Instant original = ORIGINAL_ORDER.equals(rs.getString("source_notice_order")) ? published
				: originalPublished(rs.getObject("opportunity_id", UUID.class));
			return new Deadlines(instant(rs.getTimestamp("bid_close")), instant(rs.getTimestamp("registration")), published,
				original);
		}).stream().findFirst();
	}

	private Instant originalPublished(UUID opportunityId) {
		List<Map<String, Object>> originals = jdbc.queryForList("""
			SELECT id, notice_published_at FROM opportunity_revision
			WHERE opportunity_id = :opp AND source_notice_order = :order
			ORDER BY revision_no
			""", new MapSqlParameterSource("opp", opportunityId).addValue("order", ORIGINAL_ORDER));
		for (Map<String, Object> row : originals) {
			Instant at = published((UUID) row.get("id"), instant((Timestamp) row.get("notice_published_at")));
			if (at != null) {
				return at;
			}
		}
		return null;
	}

	/** 버전에 고정한 값이 우선. 없을 때만(2026-11-11 전에 만든 버전) 목록 원문에서 읽는다. */
	private Instant published(UUID revision, Instant pinned) {
		if (pinned != null) {
			return pinned;
		}
		Map<String, Object> info = bidInfo.read(revision);
		return info.get("publishedAt") instanceof Instant at ? at : null;
	}

	private static Instant instant(Timestamp t) {
		return t == null ? null : t.toInstant();
	}
}
