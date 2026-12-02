package a509.sai42.notice.review;

import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import a509.sai42.notice.structuring.NoticeAdoptionService;

/**
 * 현재 채택 묶음 조회 — DB-03 2부 M4 채택 포인터(S0, {@code notice_adoption_pointer}) 기준. 미설치 구현(항상 채택 없음)을 대신한다.
 *
 * <p>채택은 부모 공고 003에 있다(B7). 신청 단위 버전을 받으면 부모 공고 버전의 포인터를 본다. 포인터가 없으면 empty
 * (검수 승인은 409로 거절 — normalization 근거 없음).</p>
 */
@Component
class AdoptionTableNoticeAdoptionReader implements NoticeAdoptionReader {

	private final NoticeAdoptionService adoptions;
	private final NamedParameterJdbcTemplate jdbc;

	AdoptionTableNoticeAdoptionReader(NoticeAdoptionService adoptions, NamedParameterJdbcTemplate jdbc) {
		this.adoptions = adoptions;
		this.jdbc = jdbc;
	}

	@Override
	public Optional<CurrentAdoption> current(UUID revisionId) {
		UUID adoptionRevision = jdbc.query("""
				SELECT COALESCE(parent_opportunity_revision_id, id) FROM opportunity_revision WHERE id = :rev
				""", new MapSqlParameterSource("rev", revisionId), (rs, n) -> rs.getObject(1, UUID.class))
			.stream().findFirst().orElse(null);
		if (adoptionRevision == null) {
			return Optional.empty();
		}
		return adoptions.current(adoptionRevision)
			.map(current -> new CurrentAdoption(current.bundleId(), current.pointerSeq()));
	}
}
