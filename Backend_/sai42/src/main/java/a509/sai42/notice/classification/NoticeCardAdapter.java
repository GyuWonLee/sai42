package a509.sai42.notice.classification;

import java.sql.Timestamp;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.notice.basic.NoticeBasicDataWriter.AmountType;
import a509.sai42.notice.version.ApplicationUnitWriter;
import a509.sai42.recommendation.api.NoticeCardSource;
import tools.jackson.databind.json.JsonMapper;

/**
 * BE3 추천 목록 포트 {@link NoticeCardSource}의 BE2 구현(고정 버전 카드). 요청한 (공고, 공고 버전)마다 카드 하나를 돌려준다.
 *
 * <ul>
 *   <li>제목: 그 버전의 공고명. 기관: 024 NOTICE_AGENCY 원문 이름(없으면 빈 문자열). 신청 단위 버전은 자기 024·123 행이 없으므로
 *       부모 공고 버전의 기관·마감을 쓴다.</li>
 *   <li>마감: 대표 마감 v1({@code notice-deadline/v1}) — 필수 마감 후보 중 가장 이른 ends_at. 후보가 없거나 하나라도 시각을 못
 *       읽었으면 null(목록 API와 같은 규칙).</li>
 *   <li>분류: 124 TECH 코드(세부는 부모 그룹과 함께, 그룹만은 parentCode null). 124 행이 없거나(분류 미준비) 범위 밖·검토 필요면 빈 집합 →
 *       BE3 관심 분야 필터에서 빠진다.</li>
 *   <li>근거 열람 가능: 그 버전 품질이 BLOCKED가 아니면 true.</li>
 *   <li>취소 여부: 공고 또는 신청 단위의 부모 공고가 현재 CANCELLED이면 true.</li>
 *   <li>금액: 기준 버전(신청 단위면 부모)의 025 추정가격({@link NoticeCardAmountReader}, 7.1 목록과 같은 규칙). 없거나 정수로 못
 *       읽으면 null.</li>
 *   <li>분류 번호: 신청 단위 키 {@code CLS:{번호}}의 번호(같은 제목 단위 카드 구분용). DEFAULT 단위·공고 단위면 null.</li>
 *   <li>버전이 그 공고 것이 아니거나 FINALIZED가 아니면 예외(포트 계약상 모든 키에 카드가 있어야 한다).</li>
 * </ul>
 */
@Component
public class NoticeCardAdapter implements NoticeCardSource {

	/** 카드 금액 종류(BE3 11-11 포트 정의: 7.1 목록 amount와 같은 추정가격). */
	static final AmountType CARD_AMOUNT_TYPE = AmountType.ESTIMATED_PRICE;

	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper jsonMapper;
	private final NoticeCardAmountReader amounts;

	public NoticeCardAdapter(NamedParameterJdbcTemplate jdbc, JsonMapper jsonMapper, NoticeCardAmountReader amounts) {
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
		this.amounts = amounts;
	}

	@Override
	@Transactional(readOnly = true)
	public Map<Key, Card> cards(Set<Key> keys) {
		Objects.requireNonNull(keys, "keys");
		Map<Key, Card> cards = new HashMap<>();
		for (Key key : keys) {
			cards.put(key, card(key));
		}
		return cards;
	}

	private Card card(Key key) {
		List<Map<String, Object>> rows = jdbc.queryForList("""
			SELECT r.notice_title, r.overall_status, r.revision_status,
			       COALESCE(r.parent_opportunity_revision_id, r.id) AS basis_revision_id,
			       o.unit_type, o.source_unit_key,
			       c.scope_status, c.business_field_codes_json::text AS codes,
			       (o.record_status = 'CANCELLED' OR COALESCE(po.record_status = 'CANCELLED', false)) AS cancelled
			FROM opportunity_revision r
			JOIN opportunity o ON o.id = r.opportunity_id
			LEFT JOIN opportunity_revision pr ON pr.id = r.parent_opportunity_revision_id
			LEFT JOIN opportunity po ON po.id = pr.opportunity_id
			LEFT JOIN opportunity_classifications c ON c.opportunity_revision_id = r.id
			WHERE r.id = :rev AND r.opportunity_id = :notice
			""", new MapSqlParameterSource("rev", key.noticeVersionId()).addValue("notice", key.noticeId()));
		if (rows.isEmpty() || !"FINALIZED".equals(rows.getFirst().get("revision_status"))) {
			throw new IllegalStateException("공고 카드를 만들 수 없는 버전입니다: " + key);
		}
		Map<String, Object> row = rows.getFirst();
		UUID basis = (UUID) row.get("basis_revision_id");
		MapSqlParameterSource p = new MapSqlParameterSource("rev", basis);
		List<String> organizations = jdbc.queryForList("""
			SELECT source_organization_name FROM notice_organization
			WHERE opportunity_revision_id = :rev AND role = 'NOTICE_AGENCY'
			ORDER BY canonical_item_id LIMIT 1
			""", p, String.class);
		Map<String, Object> deadline = jdbc.queryForMap("""
			SELECT CASE WHEN count(d.id) > 0 AND bool_and(d.interpretation_status = 'SUCCEEDED' AND d.ends_at IS NOT NULL)
			            THEN min(d.ends_at) END AS ends_at,
			       min(d.schedule_type) AS schedule_type
			FROM opportunity_deadlines d
			WHERE d.opportunity_revision_id = :rev AND d.is_required IS TRUE
			  AND d.requirement_policy_version = 'notice-deadline/v1'
			""", p);
		// 대표 마감 종류는 공고 목록·상세(7.1·7.2)와 같은 BID_CLOSE(notice-deadline/v1의 필수 마감 = 원천 입찰 마감, BE3 P2).
		// 123 schedule_type 저장값(APPLICATION)을 그대로 내보내지 않는다
		Deadline representative = deadline.get("ends_at") instanceof Timestamp at && deadline.get("schedule_type") != null
			? new Deadline(a509.sai42.notice.deadline.ScheduleType.BID_CLOSE.name(), at.toInstant()) : null;
		String organization = organizations.isEmpty() || organizations.getFirst() == null ? "" : organizations.getFirst();
		String title = row.get("notice_title") == null ? "" : (String) row.get("notice_title");
		Amount amount = amounts.read(basis, CARD_AMOUNT_TYPE).map(a -> new Amount(a.value(), a.currency())).orElse(null);
		return new Card(title, organization, classifications(row), representative,
			!"BLOCKED".equals(row.get("overall_status")), Boolean.TRUE.equals(row.get("cancelled")), amount,
			bidClassificationNo(row));
	}

	/** 신청 단위 키 {@code CLS:{번호}}의 번호. DEFAULT 단위·공고 단위면 null(ApplicationUnitWriter 단위 키 규칙). */
	static String bidClassificationNo(Map<String, Object> row) {
		return "APPLICATION_UNIT".equals(row.get("unit_type"))
			? ApplicationUnitWriter.classificationNo((String) row.get("source_unit_key")) : null;
	}

	@SuppressWarnings("unchecked")
	private Set<Classification> classifications(Map<String, Object> row) {
		if (!"IN_SERVICE_SCOPE".equals(row.get("scope_status")) || row.get("codes") == null) {
			return Set.of();
		}
		Set<Classification> result = new LinkedHashSet<>();
		for (Object element : jsonMapper.readValue((String) row.get("codes"), List.class)) {
			if (element instanceof Map<?, ?> code && code.get("code") instanceof String value && !value.isBlank()) {
				Object parent = code.get("parentCode");
				result.add(new Classification(value, parent instanceof String s && !s.isBlank() ? s : null));
			}
		}
		return result;
	}
}
