package a509.sai42.notice.outbox;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.notice.classification.NoticeClassificationStatus;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.reanalysis.api.ReanalysisNoticeSource;
import a509.sai42.reanalysis.api.ReanalysisRequestCommand;

/**
 * BE3 재분석 접수 포트({@link ReanalysisNoticeSource})의 BE2 구현(신청 단위 A안, DB-08 제외 사유 6종).
 *
 * <ul>
 *   <li>{@link #changedNotice}·{@link #changedNotices}: 원인 버전 검증은 {@link ChangedNoticeResolver}(불일치 거절, 최신으로 대체 안 함).
 *       목록은 원인 단위 버전이면 그 단위, 공고 버전이면 달린 FINALIZED 단위 전부(옛 부모 기준 139 누적분 소비).</li>
 *   <li>{@link #notice}: 공고·신청 단위의 현재 공개(FINALIZED) 버전. 없으면 404, 공개 버전이 없으면 revisionId·versionNo null.</li>
 *   <li>{@link #targets} 명시 공고(EXPLICIT_NOTICES): 공고마다 선택 또는 정상 제외(NOT_FOUND·NOT_FINALIZED·NOTICE_CANCELLED·
 *       UNIT_CANCELLED·QUALITY_BLOCKED). 이벤트 버전을 받지 않으므로 SUPERSEDED는 여기서 내지 않는다(접수 쪽 세대 검사).
 *       <i>(11-09 BE3 요청)</i> 그 공개 버전의 124 분류가 {@code OUT_OF_SERVICE_SCOPE}면 정상 제외 {@code OUT_OF_SERVICE_SCOPE},
 *       분류 전·코드표 불일치면 관심 범위와 같은 "분류 미준비" 예외(재시도 대상). IN_SERVICE_SCOPE·REVIEW_REQUIRED는 선택.</li>
 *   <li>{@link #targets} 관심 범위(INTEREST_SCOPE, BE3 11-06 조건 형식 {@code techFields}): 124 TECH 분류로 신청 단위를 고른다.
 *       분류되지 않은 대상 버전이 있으면 "분류 미준비" — 제외가 아니라 접수 오류이므로 예외를 던진다(재시도 대상).</li>
 * </ul>
 */
@Component
public class NoticeReanalysisSource implements ReanalysisNoticeSource {

	private final NamedParameterJdbcTemplate jdbc;
	private final ChangedNoticeResolver resolver;

	public NoticeReanalysisSource(NamedParameterJdbcTemplate jdbc, ChangedNoticeResolver resolver) {
		this.jdbc = jdbc;
		this.resolver = resolver;
	}

	@Override
	@Transactional(readOnly = true)
	public UUID changedNotice(ReanalysisRequestCommand.ChangedResource resource,
		ReanalysisRequestCommand.SourceVersions versions) {
		return resolver.changedNotice(resource(resource), versions(versions));
	}

	@Override
	@Transactional(readOnly = true)
	public List<UUID> changedNotices(ReanalysisRequestCommand.ChangedResource resource,
		ReanalysisRequestCommand.SourceVersions versions) {
		return resolver.targetUnits(resource(resource), versions(versions)).stream()
			.map(ChangedNoticeResolver.UnitTarget::unitId).toList();
	}

	@Override
	@Transactional(readOnly = true)
	public TargetNotice notice(UUID noticeId) {
		Row row = find(noticeId).orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
		return new TargetNotice(row.id(), row.revisionId(), row.revisionNo(), row.recordStatus());
	}

	@Override
	@Transactional(readOnly = true)
	public Selection targets(UUID companyId, DataBasis basis, TargetQuery query) {
		if (query.scope() == QueryScope.INTEREST_SCOPE) {
			return new Selection(interestTargets(query.interestCriteria()), List.of());
		}
		List<TargetNotice> selected = new ArrayList<>();
		List<Exclusion> excluded = new ArrayList<>();
		int unclassified = 0;
		int incompatible = 0;
		for (UUID noticeId : new LinkedHashSet<>(query.noticeIds())) {
			Optional<Row> found = find(noticeId);
			if (found.isEmpty()) {
				excluded.add(new Exclusion(noticeId, ExclusionReason.NOT_FOUND));
				continue;
			}
			Row row = found.get();
			if (row.parentCancelled()) {
				excluded.add(new Exclusion(noticeId, ExclusionReason.NOTICE_CANCELLED));
			} else if ("CANCELLED".equals(row.recordStatus())) {
				excluded.add(new Exclusion(noticeId, "APPLICATION_UNIT".equals(row.unitType())
					? ExclusionReason.UNIT_CANCELLED : ExclusionReason.NOTICE_CANCELLED));
			} else if (row.revisionId() == null) {
				excluded.add(new Exclusion(noticeId, ExclusionReason.NOT_FINALIZED));
			} else if ("BLOCKED".equals(row.overallStatus())) {
				excluded.add(new Exclusion(noticeId, ExclusionReason.QUALITY_BLOCKED));
			} else {
				// 서비스 범위(124, BE3 11-09 요청): 분류 전·코드표 불일치는 미준비(예외), 범위 밖은 정상 제외
				Scope scope = scope(row.revisionId());
				if (scope == null) {
					unclassified++;
				} else if (!scope.compatible()) {
					incompatible++;
				} else if (OUT_OF_SERVICE_SCOPE.equals(scope.status())) {
					excluded.add(new Exclusion(noticeId, OUT_OF_SERVICE_SCOPE));
				} else {
					selected.add(new TargetNotice(row.id(), row.revisionId(), row.revisionNo(), "ACTIVE"));
				}
			}
		}
		if (unclassified > 0) {
			throw new ClassificationNotReadyException(NoticeClassificationStatus.NOT_READY, unclassified);
		}
		if (incompatible > 0) {
			throw new ClassificationNotReadyException(NoticeClassificationStatus.UNKNOWN, incompatible);
		}
		return new Selection(selected, excluded);
	}

	/**
	 * 관심 범위 대상(BE3 11-06 조건 형식): {@code {"techFields":[{"code"},{"code","parentCode"}]}}.
	 * 살아 있는 신청 단위의 현재 공개 버전 중 124가 IN_SERVICE_SCOPE이고 TECH 코드가 맞는 것(같은 코드, 선택 그룹의 세부,
	 * 선택 세부의 그룹만 판단 — 목록 필터·추천과 같은 규칙, 같은 그룹의 다른 세부는 안 맞음). 취소·품질 차단은 뺀다.
	 * 분류(124)가 없는 대상 버전이 하나라도 있으면 "분류 미준비" — 정상 0건과 구분해 접수 오류로 던진다.
	 */
	private List<TargetNotice> interestTargets(java.util.Map<String, Object> criteria) {
		List<String> codes = new ArrayList<>();
		List<String> groupsOfDetails = new ArrayList<>();
		List<String> groups = new ArrayList<>();
		if (criteria.get("techFields") instanceof List<?> fields) {
			for (Object field : fields) {
				if (field instanceof java.util.Map<?, ?> f && f.get("code") instanceof String code && !code.isBlank()) {
					codes.add(code);
					if (f.get("parentCode") instanceof String parent && !parent.isBlank()) {
						groupsOfDetails.add(parent);
					} else {
						groups.add(code);
					}
				}
			}
		}
		if (codes.isEmpty()) {
			return List.of();
		}
		String candidates = """
			FROM opportunity o
			JOIN LATERAL (SELECT r.id, r.revision_no, r.overall_status, r.parent_opportunity_revision_id
			              FROM opportunity_revision r
			              WHERE r.opportunity_id = o.id AND r.revision_status = 'FINALIZED'
			              ORDER BY r.revision_no DESC LIMIT 1) v ON true
			WHERE o.unit_type = 'APPLICATION_UNIT' AND o.record_status = 'ACTIVE'
			  AND v.overall_status <> 'BLOCKED'
			  AND NOT EXISTS (SELECT 1 FROM opportunity_revision p JOIN opportunity po ON po.id = p.opportunity_id
			                  WHERE p.id = v.parent_opportunity_revision_id AND po.record_status = 'CANCELLED')
			""";
		Integer unclassified = jdbc.queryForObject("SELECT count(*) " + candidates
			+ " AND NOT EXISTS (SELECT 1 FROM opportunity_classifications c WHERE c.opportunity_revision_id = v.id)",
			new MapSqlParameterSource(), Integer.class);
		if (unclassified != null && unclassified > 0) {
			throw new ClassificationNotReadyException(NoticeClassificationStatus.NOT_READY, unclassified);
		}
		// 분류는 있으나 코드표 버전이 호환되지 않음 → UNKNOWN(코드 의미가 다를 수 있어 매칭하지 않는다, BE3 11-07)
		Integer incompatible = jdbc.queryForObject("SELECT count(*) " + candidates
			+ " AND EXISTS (SELECT 1 FROM opportunity_classifications c WHERE c.opportunity_revision_id = v.id"
			+ " AND NOT " + NoticeClassificationStatus.COMPATIBLE_SQL + ")",
			new MapSqlParameterSource(), Integer.class);
		if (incompatible != null && incompatible > 0) {
			throw new ClassificationNotReadyException(NoticeClassificationStatus.UNKNOWN, incompatible);
		}
		MapSqlParameterSource p = new MapSqlParameterSource("codes", codes)
			.addValue("groups", groups.isEmpty() ? List.of("") : groups)
			.addValue("detailGroups", groupsOfDetails.isEmpty() ? List.of("") : groupsOfDetails);
		return jdbc.query("SELECT o.id, v.id AS revision_id, v.revision_no " + candidates + """
			  AND EXISTS (SELECT 1 FROM opportunity_classifications c
			              CROSS JOIN LATERAL jsonb_array_elements(c.business_field_codes_json) e
			              WHERE c.opportunity_revision_id = v.id AND c.scope_status = 'IN_SERVICE_SCOPE'
			                AND (e ->> 'code' IN (:codes)
			                     OR e ->> 'parentCode' IN (:groups)
			                     OR (e ->> 'parentCode' IS NULL AND e ->> 'code' IN (:detailGroups))))
			ORDER BY o.id
			""", p, (rs, n) -> new TargetNotice(rs.getObject("id", UUID.class), rs.getObject("revision_id", UUID.class),
			rs.getLong("revision_no"), "ACTIVE"));
	}

	/**
	 * 관심 범위 조회 때 쓸 수 없는 분류가 있음 — 정상 0건과 구분되는 접수 오류(재시도 대상).
	 * {@link #status()}: NOT_READY(124 없음) / UNKNOWN(코드표 버전 불일치).
	 */
	public static class ClassificationNotReadyException extends IllegalStateException {

		private final NoticeClassificationStatus status;

		public ClassificationNotReadyException(int unclassified) {
			this(NoticeClassificationStatus.NOT_READY, unclassified);
		}

		/**
		 * 공용 미준비 예외({@link a509.sai42.common.outbox.OutboxNotReadyException}, CLASSIFICATION_NOT_READY)를 원인으로 단다(BE1).
		 * 공통 발송기는 원인 사슬에서 이 예외를 찾아 시도 횟수를 세지 않고 기다리므로, BE3 매핑이 빠져도 미준비로 처리된다(겹쳐도 무방).
		 */
		public ClassificationNotReadyException(NoticeClassificationStatus status, int count) {
			super(status == NoticeClassificationStatus.UNKNOWN
				? "코드표 버전이 맞지 않는 공고 분류가 " + count + "건 있어 대상을 조회할 수 없습니다."
				: "공고 분류가 끝나지 않은 공고 버전이 " + count + "건 있어 대상을 조회할 수 없습니다.",
				new a509.sai42.common.outbox.OutboxNotReadyException(
					a509.sai42.common.outbox.OutboxNotReadyException.Reason.CLASSIFICATION_NOT_READY,
					"notice classification " + status.name() + " count=" + count));
			this.status = status;
		}

		public NoticeClassificationStatus status() {
			return status;
		}
	}

	/**
	 * 명시 공고의 서비스 범위 밖 정상 제외 코드(BE3 11-09 요청, NTC-002: 범위 밖은 추천 대상 아님). BE3가 합의 제외 목록에 추가한다.
	 */
	static final String OUT_OF_SERVICE_SCOPE = "OUT_OF_SERVICE_SCOPE";

	/** 그 버전의 124 분류. 없으면 null. compatible = 호환 코드표로 만든 분류. */
	private Scope scope(UUID revisionId) {
		return jdbc.query("SELECT c.scope_status, " + NoticeClassificationStatus.COMPATIBLE_SQL + " AS compatible"
				+ " FROM opportunity_classifications c WHERE c.opportunity_revision_id = :rev",
			new MapSqlParameterSource("rev", revisionId),
			(rs, n) -> new Scope(rs.getString("scope_status"), rs.getBoolean("compatible"))).stream().findFirst()
			.orElse(null);
	}

	private record Scope(String status, boolean compatible) {
	}

	/** 공고·단위와 현재 공개 버전, 단위면 부모 공고 취소 여부. */
	private Optional<Row> find(UUID noticeId) {
		return jdbc.query("""
			SELECT o.id, o.unit_type, o.record_status, v.id AS revision_id, v.revision_no, v.overall_status,
			       EXISTS (SELECT 1 FROM opportunity_revision p JOIN opportunity po ON po.id = p.opportunity_id
			               WHERE p.id = v.parent_opportunity_revision_id AND po.record_status = 'CANCELLED') AS parent_cancelled
			FROM opportunity o
			LEFT JOIN LATERAL (SELECT r.id, r.revision_no, r.overall_status, r.parent_opportunity_revision_id
			                   FROM opportunity_revision r
			                   WHERE r.opportunity_id = o.id AND r.revision_status = 'FINALIZED'
			                   ORDER BY r.revision_no DESC LIMIT 1) v ON true
			WHERE o.id = :id
			""", new MapSqlParameterSource("id", noticeId), (rs, n) -> new Row(rs.getObject("id", UUID.class),
			rs.getString("unit_type"), rs.getString("record_status"), rs.getObject("revision_id", UUID.class),
			rs.getObject("revision_no") == null ? null : rs.getLong("revision_no"), rs.getString("overall_status"),
			rs.getBoolean("parent_cancelled"))).stream().findFirst();
	}

	private static ChangedNoticeResolver.ChangedResource resource(ReanalysisRequestCommand.ChangedResource r) {
		if (r == null || r.type() == null || r.id() == null) {
			throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
		}
		return new ChangedNoticeResolver.ChangedResource(r.type(), r.id(), r.version());
	}

	private static ChangedNoticeResolver.SourceVersions versions(ReanalysisRequestCommand.SourceVersions v) {
		if (v == null) {
			throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
		}
		return new ChangedNoticeResolver.SourceVersions(v.noticeVersionId(), v.noticeVersionNo());
	}

	private record Row(UUID id, String unitType, String recordStatus, UUID revisionId, Long revisionNo,
					   String overallStatus, boolean parentCancelled) {
	}
}
