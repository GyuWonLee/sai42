package a509.sai42.notice.outbox;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.outbox.OutboxNotReadyException;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;

/**
 * BE3 재분석 접수의 원인 공고 확인(BE3 {@code ReanalysisNoticeSource.changedNotice} 어댑터의 BE2 구현, API 10.1 "changedResource와
 * 원인 버전의 소속·정합성 검증"). BE3 포트 인터페이스({@code reanalysis.api.ReanalysisNoticeSource}, origin/ec)가 backend에
 * 들어오면 그 구현체가 이 서비스를 호출한다(targets·notice는 별도 구현).
 *
 * <ul>
 *   <li>{@code changedResource.type = NOTICE_VERSION}(BE3 수용 2026-11-03), {@code id} = 003 id, {@code version} = 003 revision_no.</li>
 *   <li>003을 id로 찾아 소속 공고(002 id)를 돌려준다. {@code changedResource.version}·{@code sourceVersions.noticeVersionId}·
 *       {@code noticeVersionNo}가 그 003과 하나라도 다르면 거절한다(400 INVALID_REQUEST). <b>불일치를 무시하거나 현재 최신 버전으로
 *       대체하지 않는다.</b> 과거의 정상 원인 버전이 최신과 다르다는 이유로는 거절하지 않는다(최신 여부를 보지 않음).</li>
 *   <li>003이 없으면 404 RESOURCE_NOT_FOUND. type이 다르거나 식별자가 없으면 400.</li>
 * </ul>
 */
@Service
public class ChangedNoticeResolver {

	private final NamedParameterJdbcTemplate jdbc;

	public ChangedNoticeResolver(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * @return 원인 공고(002) id
	 */
	@Transactional(readOnly = true)
	public UUID changedNotice(ChangedResource resource, SourceVersions versions) {
		Objects.requireNonNull(resource, "resource");
		Objects.requireNonNull(versions, "versions");
		if (!NoticeOutboxWriter.CHANGED_RESOURCE_TYPE.equals(resource.type())) {
			throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
		}
		if (versions.noticeVersionId() == null || versions.noticeVersionNo() == null) {
			throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
		}
		List<Revision> rows = jdbc.query("""
			SELECT id, opportunity_id, revision_no FROM opportunity_revision WHERE id = :id
			""", new MapSqlParameterSource("id", resource.id()), (rs, n) -> new Revision(rs.getObject("id", UUID.class),
			rs.getObject("opportunity_id", UUID.class), rs.getLong("revision_no")));
		if (rows.isEmpty()) {
			throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);
		}
		Revision revision = rows.getFirst();
		boolean consistent = revision.id().equals(versions.noticeVersionId())
			&& revision.revisionNo() == versions.noticeVersionNo()
			&& (resource.version() == null || revision.revisionNo() == resource.version());
		if (!consistent) {
			throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
		}
		return revision.opportunityId();
	}

	/**
	 * 원인 버전을 분석 대상 신청 단위 버전 목록으로 바꾼다(신청 단위 A안, BE3 11-05 4번 "어댑터 매핑").
	 *
	 * <ul>
	 *   <li>원인 003이 신청 단위(APPLICATION_UNIT) 버전이면 그 단위 하나.</li>
	 *   <li>원인 003이 공고(ANNOUNCEMENT) 버전이면 그 버전에 달린(단위 003 {@code parent_opportunity_revision_id} = 원인 003) 단위
	 *       버전 전부. A안 이전에 부모 기준으로 등록된 139 행을 BE3가 그대로 소비할 수 있게 한다. 단위가 아직 없으면(백필 전·기초금액 불일치) <b>빈 목록이 아니라</b> {@link ApplicationUnitsNotReadyException}(공용 미준비 원인 사슬 → 발송기 대기, 시도 횟수 유지, 11-09).</li>
	 *   <li>원인 버전의 소속·버전 번호 검증은 {@link #changedNotice}와 같다(불일치 거절, 최신으로 대체하지 않음).</li>
	 * </ul>
	 */
	@Transactional(readOnly = true)
	public List<UnitTarget> targetUnits(ChangedResource resource, SourceVersions versions) {
		UUID opportunityId = changedNotice(resource, versions);
		String unitType = jdbc.queryForObject("SELECT unit_type FROM opportunity WHERE id = :id",
			new MapSqlParameterSource("id", opportunityId), String.class);
		if ("APPLICATION_UNIT".equals(unitType)) {
			return List.of(new UnitTarget(opportunityId, resource.id(), versions.noticeVersionNo()));
		}
		List<UnitTarget> units = jdbc.query("""
			SELECT r.opportunity_id, r.id, r.revision_no
			FROM opportunity_revision r JOIN opportunity o ON o.id = r.opportunity_id
			WHERE r.parent_opportunity_revision_id = :parent AND o.unit_type = 'APPLICATION_UNIT'
			  AND r.revision_status = 'FINALIZED'
			ORDER BY o.source_unit_key, r.id
			""", new MapSqlParameterSource("parent", resource.id()), (rs, n) -> new UnitTarget(
			rs.getObject("opportunity_id", UUID.class), rs.getObject("id", UUID.class), rs.getLong("revision_no")));
		if (units.isEmpty()) {
			// 확정 공고 버전에는 단위가 최소 1개(DEFAULT) 생긴다. 없으면 백필 전·기초금액 불일치라 단위 매핑이 준비되지 않은 것이다.
			// 빈 목록을 주면 BE3가 부모 공고로 대체하므로(부모를 분석 대상으로 쓰면 안 됨, BE3 11-09) 미준비로 대기시킨다
			throw new ApplicationUnitsNotReadyException(resource.id());
		}
		return units;
	}

	/**
	 * 원인 공고 버전에 확정 신청 단위가 아직 없음(신청 단위 백필 전, 기초금액 상태·행 불일치 등). 공용 {@link OutboxNotReadyException}
	 * ({@code NOTICE_NOT_FINALIZED})을 원인으로 달아 BE3 접수 어댑터·공통 발송기가 시도 횟수를 세지 않고 대기한다.
	 */
	public static class ApplicationUnitsNotReadyException extends IllegalStateException {

		public ApplicationUnitsNotReadyException(UUID announcementRevisionId) {
			super("신청 단위가 아직 없는 공고 버전입니다: " + announcementRevisionId, new OutboxNotReadyException(
				OutboxNotReadyException.Reason.NOTICE_NOT_FINALIZED,
				"application units not ready announcementRevision=" + announcementRevisionId));
		}
	}

	/** 분석 대상 신청 단위(002)와 그 단위 버전(003). */
	public record UnitTarget(UUID unitId, UUID unitRevisionId, long unitRevisionNo) {
	}

	private record Revision(UUID id, UUID opportunityId, long revisionNo) {
	}

	/** 10.1 changedResource(BE3 {@code ReanalysisRequestCommand.ChangedResource}와 같은 모양). */
	public record ChangedResource(String type, UUID id, Long version) {

		public ChangedResource {
			Objects.requireNonNull(type, "type");
			Objects.requireNonNull(id, "id");
			if (version != null && version <= 0) {
				throw new IllegalArgumentException("version은 1 이상이어야 합니다.");
			}
		}
	}

	/** 10.1 sourceVersions의 공고 부분. */
	public record SourceVersions(UUID noticeVersionId, Long noticeVersionNo) {

		public SourceVersions {
			if (noticeVersionNo != null && noticeVersionNo <= 0) {
				throw new IllegalArgumentException("noticeVersionNo는 1 이상이어야 합니다.");
			}
		}
	}
}
