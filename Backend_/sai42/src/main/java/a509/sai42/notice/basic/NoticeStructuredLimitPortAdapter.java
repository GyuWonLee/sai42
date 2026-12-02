package a509.sai42.notice.basic;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.analysis.input.NoticeStructuredLimitSource;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.notice.version.NoticeInputComponents;

/**
 * BE3 포트 {@link NoticeStructuredLimitSource} 구현(BE2, 11-09): 나라장터 면허 제한(028·029·030)·참가 가능 지역(020) 정형값.
 *
 * <ul>
 *   <li>신청 단위는 부모 공고 003 기준({@code sourceVersionId} = 실제로 읽은 003). 확정(FINALIZED) 버전만 준다. DRAFT는 수집 중 바뀔 수
 *       있어 409 {@code STATE_CONFLICT}, 없는 버전은 404.</li>
 *   <li>상태·해시는 003에 봉인된 {@code input_components_json.components}의 {@code license_limit}·{@code participation_region}.
 *       BE2 입력 구성 4값 중 {@code FAILED}(조회 실패)는 포트의 {@code NOT_COLLECTED}(알 수 없음 → 원문 확인)로 준다.</li>
 *   <li>{@code COLLECTED}인데 행이 없으면 11-05 이전 확정 버전의 백필 전이다. 목록을 비워 그대로 주고 BE3가 원문 확인으로 처리한다.</li>
 *   <li>면허: 그룹({@code source_group_no}, 그룹 번호가 없어 {@code UNKNOWN}으로 저장한 그룹은 {@code groupNo = null}) → 029 제한 항목
 *       → 030 허용 업종(코드·업종 이름). 그룹 안 항목·업종은 모두 OR라 029 경계 없이 030을 한 목록으로 펼친다. 029 원문의
 *       {@code indstrytyMfrcFldList}(주력 분야)가 비어 있지 않으면 그 029 아래 업종 전부 {@code mainFieldRestricted = true}.</li>
 *   <li>지역: 020 {@code region_name} 원문(하위 지역·옛 이름 그대로).</li>
 * </ul>
 */
@Component
class NoticeStructuredLimitPortAdapter implements NoticeStructuredLimitSource {

	private final NamedParameterJdbcTemplate jdbc;

	NoticeStructuredLimitPortAdapter(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	@Override
	@Transactional(readOnly = true)
	public StructuredLimits findStructuredLimits(UUID noticeVersionId) {
		List<Map<String, Object>> found = jdbc.queryForList("""
			SELECT s.id AS source_id, s.revision_status,
			       s.input_components_json -> 'components' -> :license ->> 'status' AS license_status,
			       s.input_components_json -> 'components' -> :license ->> 'content_sha256' AS license_sha,
			       s.input_components_json -> 'components' -> :region ->> 'status' AS region_status,
			       s.input_components_json -> 'components' -> :region ->> 'content_sha256' AS region_sha
			FROM opportunity_revision v
			JOIN opportunity_revision s ON s.id = COALESCE(v.parent_opportunity_revision_id, v.id)
			WHERE v.id = :id
			""", new MapSqlParameterSource("id", noticeVersionId).addValue("license", NoticeInputComponents.LICENSE_LIMIT)
			.addValue("region", NoticeInputComponents.PARTICIPATION_REGION));
		if (found.isEmpty()) {
			throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);
		}
		Map<String, Object> row = found.getFirst();
		if (!"FINALIZED".equals(row.get("revision_status"))) {
			throw new BusinessException(CommonErrorCode.STATE_CONFLICT, "확정된 공고 버전이 아닙니다.");
		}
		UUID source = (UUID) row.get("source_id");
		Status licenseStatus = status((String) row.get("license_status"));
		Status regionStatus = status((String) row.get("region_status"));
		License license = new License(licenseStatus, sha(licenseStatus, row.get("license_sha")),
			licenseStatus == Status.COLLECTED ? groups(source) : List.of());
		Region region = new Region(regionStatus, sha(regionStatus, row.get("region_sha")),
			regionStatus == Status.COLLECTED ? regions(source) : List.of());
		return new StructuredLimits(noticeVersionId, source, license, region);
	}

	/** BE2 입력 구성 4값 → 포트 3값. FAILED·값 없음은 알 수 없음(NOT_COLLECTED). */
	static Status status(String component) {
		if (component == null) {
			return Status.NOT_COLLECTED;
		}
		return switch (component) {
			case "COLLECTED" -> Status.COLLECTED;
			case "EMPTY" -> Status.EMPTY;
			default -> Status.NOT_COLLECTED;
		};
	}

	private static String sha(Status status, Object value) {
		return status == Status.COLLECTED && value != null ? value.toString() : null;
	}

	private List<Group> groups(UUID revision) {
		Map<UUID, GroupRow> groups = new LinkedHashMap<>();
		jdbc.query("""
			SELECT g.id AS group_id, g.source_group_no, g.review_required, a.industry_code, a.industry_name, a.parse_status::text AS parse_status,
			       a.id IS NOT NULL AS has_item,
			       coalesce(btrim(l.raw_values_json -> 'values' ->> 'indstrytyMfrcFldList'), '') <> '' AS main_field
			FROM notice_license_limit_group g
			LEFT JOIN notice_license_limit l ON l.notice_license_limit_group_id = g.id
			LEFT JOIN notice_allowed_industry a ON a.notice_license_limit_id = l.id
			WHERE g.opportunity_revision_id = :rev
			ORDER BY g.canonical_item_id, l.canonical_item_id, a.item_order
			""", new MapSqlParameterSource("rev", revision), rs -> {
			UUID id = rs.getObject("group_id", UUID.class);
			GroupRow group = groups.computeIfAbsent(id, k -> {
				try {
					String no = rs.getString("source_group_no");
					return new GroupRow(NoticeRestrictionWriter.UNKNOWN_GROUP.equals(no) ? null : no,
						rs.getBoolean("review_required"), new ArrayList<>());
				} catch (java.sql.SQLException e) {
					throw new IllegalStateException(e);
				}
			});
			if (rs.getBoolean("has_item")) {
				group.items().add(new Item(rs.getString("industry_code"), rs.getString("parse_status"),
					rs.getBoolean("main_field"), rs.getString("industry_name")));
			}
		});
		return groups.values().stream().map(g -> new Group(g.groupNo(), g.reviewRequired(), g.items())).toList();
	}

	private List<String> regions(UUID revision) {
		return jdbc.queryForList("""
			SELECT region_name FROM notice_region_limit WHERE opportunity_revision_id = :rev ORDER BY canonical_item_id
			""", new MapSqlParameterSource("rev", revision), String.class);
	}

	private record GroupRow(String groupNo, boolean reviewRequired, List<Item> items) {
	}
}
