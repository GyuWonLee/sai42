package a509.sai42.company.interest;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.user.UserDisplayNames;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.api.CompanyInterestQueryService;
import a509.sai42.company.api.CompanyInterests;
import a509.sai42.company.api.CompanyInterests.InterestField;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.company.api.PublicViewerAccess;

/**
 * 기업 관심 분야 조회·변경(API 명세 5장 CMP-006)과 `recommendation`용 현재 관심 분야 조회.
 *
 * <p>변경은 목록 전체를 지우고 같은 변경자·시각으로 다시 넣는다. 그래서 어느 행이든 마지막 변경자·시각이다.
 * 변경자 이름은 연결 회원에게만 보여 주고 관리자 후보에게는 숨긴다(소속 미확인자에게 직원 이름을 노출하지 않음).
 */
@Service
public class CompanyInterestService implements CompanyInterestQueryService {

	static final String WITHDRAWN_NAME = UserDisplayNames.WITHDRAWN_NAME;

	private final NamedParameterJdbcTemplate jdbc;
	private final MembershipQueryService memberships;
	private final CompanyRepository companies;
	private final InterestFieldCatalog catalog;
	private final InterestChangeOutbox outbox;
	private final Clock clock;

	public CompanyInterestService(NamedParameterJdbcTemplate jdbc, MembershipQueryService memberships,
		CompanyRepository companies, InterestFieldCatalog catalog, InterestChangeOutbox outbox, Clock clock) {
		this.jdbc = jdbc;
		this.memberships = memberships;
		this.companies = companies;
		this.catalog = catalog;
		this.outbox = outbox;
		this.clock = clock;
	}

	/**
	 * 연결 회원·관리자 후보가 조회한다. 가입 승인 대기·다른 기업은 403.
	 */
	@Transactional(readOnly = true)
	public InterestView view(UUID userId, UUID companyId) {
		PublicViewerAccess access = memberships.requirePublicViewer(userId, companyId);
		return toView(rows(companyId), access.dataBasis() == DataBasis.COMPANY_SHARED);
	}

	/**
	 * 기업에 연결된 일반 회원·관리자가 바꾼다(관리자 후보·가입 승인 대기는 거절). 같은 목록이면 아무것도 바꾸지 않고 현재 상태를 돌려준다(기록·재분석 요청 없음).
	 * 이미 고른 코드는 비활성이 됐어도 그대로 둘 수 있다. 그래서 기업을 잠그고 현재 목록을 읽은 뒤 검사한다.
	 *
	 * @param codes 기술 분야(그룹·세부)를 1개 이상 포함해야 한다
	 */
	@Transactional
	public InterestChange replace(UUID userId, UUID companyId, List<String> codes) {
		memberships.requireConnectedMember(userId, companyId);
		companies.findByIdForUpdate(companyId).orElseThrow();
		// 잠금을 기다리는 사이 내보내졌거나 탈퇴했으면 여기서 막는다(내보내기·탈퇴도 기업 행을 잠근다)
		memberships.requireConnectedMember(userId, companyId);

		List<Row> current = rows(companyId);
		List<UUID> currentIds = current.stream().map(Row::fieldId).toList();
		List<UUID> fieldIds = catalog.requireSelectable(codes, currentIds);
		if (new HashSet<>(fieldIds).equals(new HashSet<>(currentIds))) {
			return InterestChange.unchanged(toView(current, true));
		}

		Instant now = changedAt(current);
		MapSqlParameterSource params = new MapSqlParameterSource("companyId", companyId)
			.addValue("userId", userId).addValue("now", Timestamp.from(now));
		jdbc.update("DELETE FROM company_interest_fields WHERE company_id = :companyId", params);
		jdbc.batchUpdate("""
			INSERT INTO company_interest_fields (company_id, business_field_id, selected_by_user_id, selected_at)
			VALUES (:companyId, :fieldId, :userId, :now)
			""", fieldIds.stream()
			.map(fieldId -> new MapSqlParameterSource(params.getValues()).addValue("fieldId", fieldId))
			.toArray(MapSqlParameterSource[]::new));
		UUID dispatchRequestId = outbox.record(companyId, userId, version(now), now);
		return new InterestChange(toView(rows(companyId), true), true, dispatchRequestId);
	}

	@Override
	@Transactional(readOnly = true)
	public CompanyInterests findCurrent(UUID companyId) {
		List<Row> rows = rows(companyId);
		Instant updatedAt = rows.isEmpty() ? null : rows.getFirst().selectedAt();
		return new CompanyInterests(companyId,
			rows.stream().map(row -> new InterestField(row.code(), row.kind(), row.parentCode())).toList(),
			updatedAt, updatedAt == null ? 0 : version(updatedAt));
	}

	// 그룹 순서대로, 그룹 바로 뒤에 그 세부를 둔다
	private List<Row> rows(UUID companyId) {
		return jdbc.query("""
			SELECT f.id, f.field_code, f.field_name, f.field_kind, p.field_code AS parent_code, i.selected_at,
			       u.display_name, u.account_status
			FROM company_interest_fields i
			JOIN business_fields f ON f.id = i.business_field_id
			LEFT JOIN business_fields p ON p.id = f.parent_field_id
			JOIN users u ON u.id = i.selected_by_user_id
			WHERE i.company_id = :companyId
			ORDER BY coalesce(p.display_order, f.display_order), coalesce(p.field_code, f.field_code),
			         f.parent_field_id IS NOT NULL, f.display_order, f.field_code
			""", new MapSqlParameterSource("companyId", companyId), (rs, rowNum) -> new Row(
			rs.getObject("id", UUID.class), rs.getString("field_code"), rs.getString("field_name"),
			rs.getString("field_kind"), rs.getString("parent_code"), rs.getTimestamp("selected_at").toInstant(),
			"WITHDRAWN".equals(rs.getString("account_status")) ? WITHDRAWN_NAME : rs.getString("display_name")));
	}

	/**
	 * @param connected 연결 회원(관리자·일반 회원)이 본다. 변경자 이름과 설정 필요 여부는 연결 회원에게만 알린다
	 */
	private static InterestView toView(List<Row> rows, boolean connected) {
		List<InterestItem> items = rows.stream()
			.map(row -> new InterestItem(row.code(), row.name(), row.kind(), row.parentCode()))
			.toList();
		if (rows.isEmpty()) {
			// 바꿀 수 있는 연결 회원에게만 설정이 필요하다고 알린다(관리자 후보는 바꿀 수 없다)
			return new InterestView(items, null, null, connected);
		}
		Row first = rows.getFirst();
		return new InterestView(items, first.selectedAt(), connected ? new UpdatedBy(first.selectorName()) : null,
			false);
	}

	/**
	 * 변경 시각이 곧 관심 버전(마이크로초)이라 기업마다 늘 커져야 한다. 같은 마이크로초에 두 번 바뀌거나 서버 시계가
	 * 뒤로 가도 직전 변경 시각 + 1µs보다 작지 않게 한다. 기업 행을 잠근 뒤 부르므로 동시 변경끼리 겹치지 않는다.
	 */
	private Instant changedAt(List<Row> current) {
		Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
		if (current.isEmpty()) {
			return now;
		}
		Instant next = current.getFirst().selectedAt().plus(1, ChronoUnit.MICROS);
		return now.isBefore(next) ? next : now;
	}

	private static long version(Instant at) {
		return ChronoUnit.MICROS.between(Instant.EPOCH, at);
	}

	private record Row(UUID fieldId, String code, String name, String kind, String parentCode, Instant selectedAt,
					   String selectorName) {
	}

	/**
	 * @param updatedAt 마지막 변경 시각. 고른 적이 없으면 null
	 * @param updatedBy         마지막 변경자. 관리자 후보에게는 null
	 * @param selectionRequired 관심 분야가 하나도 없어 연결 회원이 골라야 한다(정리가 끝난 기업에 관리자 후보로 다시 가입해
	 *                          승인된 관리자 등). 관리자 후보에게는 늘 false
	 */
	public record InterestView(List<InterestItem> items, Instant updatedAt, UpdatedBy updatedBy,
							   boolean selectionRequired) {

		public InterestView {
			items = List.copyOf(items);
		}
	}

	/**
	 * @param kind       TECH 기술, INDUSTRY 산업
	 * @param parentCode 세부면 그룹 코드, 그룹이면 null
	 */
	public record InterestItem(String code, String name, String kind, String parentCode) {
	}

	/**
	 * @param name 표시 이름. 탈퇴한 회원이면 "탈퇴한 회원"
	 */
	public record UpdatedBy(String name) {
	}

	/**
	 * @param changed           목록이 실제로 바뀌었으면 true
	 * @param dispatchRequestId 재분석 요청 ID(6.20 전달 상태 조회). 바뀌지 않았으면 null
	 */
	public record InterestChange(List<InterestItem> items, Instant updatedAt, UpdatedBy updatedBy, boolean changed,
								 UUID dispatchRequestId) {

		InterestChange(InterestView view, boolean changed, UUID dispatchRequestId) {
			this(view.items(), view.updatedAt(), view.updatedBy(), changed, dispatchRequestId);
		}

		static InterestChange unchanged(InterestView view) {
			return new InterestChange(view, false, null);
		}
	}
}
