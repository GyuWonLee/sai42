package a509.sai42.notice.version;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.notice.outbox.NoticeOutboxWriter;
import a509.sai42.notice.outbox.NoticeOutboxWriter.Recorded;
import a509.sai42.notice.outbox.NoticeOutboxWriter.VersionCreated;
import a509.sai42.notice.quality.ChildQualityTransitionMirror;

/**
 * 신청 단위 A안(BE3 11-05 조건부 확정) — FINALIZED 공고(ANNOUNCEMENT) 버전에 신청 단위(APPLICATION_UNIT)와 단위 버전을 만든다.
 *
 * <ul>
 *   <li><b>단위 키</b>: 그 공고 버전 기초금액(017)의 서로 다른 {@code bid_classification_no}마다 {@code CLS:{번호}} 단위 1건.
 *       분류 번호가 하나도 없으면 {@value #DEFAULT_UNIT_KEY} 단위 1건(단위 0건으로 두면 그 공고는 영원히 분석 대상이 아니므로).</li>
 *   <li><b>단위 002</b>: 부모와 같은 {@code source_system}·{@code source_record_key}에 단위 키만 다르다. 재수집·정정 버전에서도 같은 행을
 *       다시 쓴다(UNIQUE (source_system, source_record_key, source_unit_key)).</li>
 *   <li><b>단위 003</b>: 부모 003을 복사한 FINALIZED 버전(입력·해시·정규 필드·품질 값 동일), {@code parent_opportunity_revision_id} = 부모
 *       003. 생성 때 부모 015 품질 전이 이력 전체를 같은 seq·같은 봉투로 복사하고(actor SYSTEM, reason MIRROR_OF_PARENT),
 *       이후 부모 전이는 {@code QualityTransitionService}가 같은 TX에서 자식에 복사한다({@link ChildQualityTransitionMirror},
 *       BE3 11-06).</li>
 *   <li><b>004</b>: 부모 003 → 단위 002 {@code HAS_APPLICATION_UNIT}.</li>
 *   <li><b>139</b>: {@code registerOutbox}면 단위 003 기준으로 {@code NOTICE_VERSION_CREATED}를 등록한다(부모 기준 행은 만들지 않음).
 *       기존 공고 백필은 139를 새로 내지 않는다(옛 부모 기준 행은 어댑터가 단위로 매핑).</li>
 *   <li>멱등: 이미 이 부모 버전에 달린 단위 버전이 있으면 새로 만들지 않고 그 행을 돌려준다.</li>
 * </ul>
 */
@Component
public class ApplicationUnitWriter {

	public static final String DEFAULT_UNIT_KEY = "DEFAULT";
	public static final String CLASSIFICATION_PREFIX = "CLS:";

	/**
	 * 단위 키 {@code CLS:{번호}}의 입찰 분류 번호. DEFAULT 단위·공고 단위(빈 키)·다른 형식이면 null.
	 * 8.1 카드와 7.2 신청 단위 목록이 같은 규칙으로 쓴다.
	 */
	public static String classificationNo(String unitKey) {
		if (unitKey == null || !unitKey.startsWith(CLASSIFICATION_PREFIX)) {
			return null;
		}
		String no = unitKey.substring(CLASSIFICATION_PREFIX.length());
		return no.isBlank() ? null : no;
	}

	private final NamedParameterJdbcTemplate jdbc;
	private final NoticeOutboxWriter outbox;
	private final ChildQualityTransitionMirror childMirror;

	public ApplicationUnitWriter(NamedParameterJdbcTemplate jdbc, NoticeOutboxWriter outbox,
		ChildQualityTransitionMirror childMirror) {
		this.jdbc = jdbc;
		this.outbox = outbox;
		this.childMirror = childMirror;
	}

	/**
	 * 호출자는 부모 002·003을 이미 잠갔어야 한다(최종화 TX).
	 *
	 * @param parentRevisionId FINALIZED ANNOUNCEMENT 003
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public List<Unit> ensureUnits(UUID parentRevisionId, boolean registerOutbox) {
		Objects.requireNonNull(parentRevisionId, "parentRevisionId");
		Map<String, Object> parent = jdbc.queryForMap("""
			SELECT r.revision_status, r.finalized_at, o.id AS opportunity_id, o.unit_type, o.source_system, o.notice_no,
			       o.source_record_key, o.record_status, o.opportunity_kind, o.first_seen_at, o.last_seen_at,
			       r.source_notice_order
			FROM opportunity_revision r JOIN opportunity o ON o.id = r.opportunity_id
			WHERE r.id = :rev
			""", new MapSqlParameterSource("rev", parentRevisionId));
		if (!"ANNOUNCEMENT".equals(parent.get("unit_type"))) {
			throw new IllegalArgumentException("공고(ANNOUNCEMENT) 버전이 아닙니다: " + parentRevisionId);
		}
		if (!"FINALIZED".equals(parent.get("revision_status"))) {
			throw new IllegalStateException("FINALIZED 공고 버전에만 신청 단위를 만듭니다: " + parentRevisionId);
		}
		Instant finalizedAt = ((Timestamp) parent.get("finalized_at")).toInstant();
		List<Unit> units = new ArrayList<>();
		for (String key : unitKeys(parentRevisionId)) {
			units.add(ensureUnit(parentRevisionId, parent, key, finalizedAt, registerOutbox));
		}
		return List.copyOf(units);
	}

	/** 기초금액 분류 번호 → 단위 키(정렬). 없으면 DEFAULT 하나. */
	List<String> unitKeys(UUID parentRevisionId) {
		List<String> classifications = jdbc.queryForList("""
			SELECT DISTINCT btrim(bid_classification_no) AS no FROM notice_base_amount
			WHERE opportunity_revision_id = :rev AND btrim(coalesce(bid_classification_no, '')) <> ''
			ORDER BY 1
			""", new MapSqlParameterSource("rev", parentRevisionId), String.class);
		if (classifications.isEmpty()) {
			return List.of(DEFAULT_UNIT_KEY);
		}
		return classifications.stream().map(no -> CLASSIFICATION_PREFIX + no).toList();
	}

	private Unit ensureUnit(UUID parentRevisionId, Map<String, Object> parent, String key, Instant finalizedAt,
		boolean registerOutbox) {
		MapSqlParameterSource params = new MapSqlParameterSource().addValue("id", IdGenerator.newId())
			.addValue("system", parent.get("source_system")).addValue("noticeNo", parent.get("notice_no"))
			.addValue("recordKey", parent.get("source_record_key")).addValue("unitKey", key)
			.addValue("status", parent.get("record_status")).addValue("kind", parent.get("opportunity_kind"))
			.addValue("firstSeen", parent.get("first_seen_at")).addValue("lastSeen", parent.get("last_seen_at"))
			.addValue("parentRev", parentRevisionId);
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (:id, :system, :noticeNo, :firstSeen, :lastSeen, :status, :kind, 'APPLICATION_UNIT', :recordKey, :unitKey)
			ON CONFLICT (source_system, source_record_key, source_unit_key) DO NOTHING
			""", params);
		UUID unitId = jdbc.queryForObject("""
			SELECT id FROM opportunity
			WHERE source_system = :system AND source_record_key = :recordKey AND source_unit_key = :unitKey FOR UPDATE
			""", params, UUID.class);
		params.addValue("unit", unitId);

		List<Map<String, Object>> existing = jdbc.queryForList("""
			SELECT id, revision_no FROM opportunity_revision
			WHERE opportunity_id = :unit AND parent_opportunity_revision_id = :parentRev
			""", params);
		UUID revisionId;
		long revisionNo;
		boolean created;
		if (!existing.isEmpty()) {
			revisionId = (UUID) existing.getFirst().get("id");
			revisionNo = ((Number) existing.getFirst().get("revision_no")).longValue();
			created = false;
		} else {
			revisionId = IdGenerator.newId();
			revisionNo = jdbc.queryForObject(
				"SELECT COALESCE(MAX(revision_no), 0) + 1 FROM opportunity_revision WHERE opportunity_id = :unit", params,
				Long.class);
			jdbc.update("""
				INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, unified_notice_no,
				    business_division_name, notice_title, notice_published_at, schema_version, structure_version, input_hash,
				    canonical_hash, canonical_payload, input_source_refs_json, input_components_json, quality_state_json,
				    overall_status, current_transition_seq, history_completeness, revision_status, finalized_at,
				    parent_opportunity_revision_id)
				SELECT :rev, :unit, :no, source_notice_order, unified_notice_no, business_division_name, notice_title,
				       notice_published_at, schema_version, structure_version, input_hash, canonical_hash, canonical_payload,
				       input_source_refs_json, input_components_json, quality_state_json, overall_status, current_transition_seq,
				       history_completeness, 'FINALIZED', finalized_at, id
				FROM opportunity_revision WHERE id = :parentRev
				""", params.addValue("rev", revisionId).addValue("no", revisionNo));
			// 부모 015 품질 전이 이력을 같은 seq·같은 봉투로 복사(BE3 11-06: 자식 seq = 자식 015 seq)
			childMirror.copyHistory(parentRevisionId, revisionId);
			created = true;
		}
		jdbc.update("""
			INSERT INTO opportunity_relation (id, opportunity_revision_id, target_opportunity_id, relation_type,
			                                  target_source_system, target_notice_no, target_source_record_key,
			                                  target_source_unit_key, target_notice_order, source_refs_json,
			                                  verification_status)
			VALUES (:relId, :parentRev, :unit, 'HAS_APPLICATION_UNIT', :system, :noticeNo, :recordKey, :unitKey, :order,
			        '[]'::jsonb, 'VERIFIED')
			ON CONFLICT (opportunity_revision_id, relation_type, target_source_system, target_source_record_key,
			             target_source_unit_key) DO NOTHING
			""", params.addValue("relId", IdGenerator.newId()).addValue("order", parent.get("source_notice_order")));
		Recorded recorded = registerOutbox
			? outbox.recordVersionCreated(new VersionCreated(unitId, revisionId, revisionNo, finalizedAt))
			: null;
		return new Unit(unitId, key, revisionId, revisionNo, created, recorded);
	}

	/**
	 * @param outbox 단위 버전 139 두 basis 행(백필이면 null)
	 */
	public record Unit(UUID unitId, String unitKey, UUID revisionId, long revisionNo, boolean created, Recorded outbox) {
	}
}
