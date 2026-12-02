package a509.sai42.notice.quality;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.notice.outbox.NoticeReadyEventRecorder;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * 015 QUALITY_TRANSITION 기록(ERD 015, 003 {@code tg_revision_quality_consistency}·{@code sp_record_quality_transition}의
 * 서비스 구현, service-rules BE2 9절). 호출자 트랜잭션에 참여한다(REQUIRED).
 *
 * <ul>
 *   <li>초기 전이({@link #recordInitial}): 신규 003과 같은 트랜잭션에서 seq=1, previous {@code {"initial": true}},
 *       next = 003 현재 품질. 003의 현재 품질·seq가 봉투와 다르면 거절한다(현재 품질 = 같은 seq 전이의 next).</li>
 *   <li>전이({@link #transition}): 003 {@code FOR UPDATE} → seq = current + 1 → previous = 현재 품질 → 015 INSERT →
 *       003 현재 품질·seq UPDATE. 같은 버전의 같은 멱등 키는 기존 전이를 돌려준다(UQ).</li>
 *   <li>QUALITY_TRANSITION 행은 {@code run_type}·{@code run_status}·문서·AI 컬럼이 없다(DB CHECK). UPDATE·DELETE는 하지 않는다.</li>
 * </ul>
 *
 * <p>품질 하향 시 게시 차단(113)은 {@link QualityDowngradeBlocker}(BE3 sp_block_recommendations, C02 4.1, 스위치 기본 꺼짐).</p>
 */
@Service
public class QualityTransitionService {

	public static final String INITIAL_PREVIOUS = "{\"initial\": true}";
	/** BE2 운영값(사전 없음). 초기 전이의 멱등 키 접두어. */
	public static final String INITIAL_KEY_PREFIX = "revision-created:";
	private static final String READY = "READY";
	private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
	};

	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper jsonMapper;
	private final ChildQualityTransitionMirror childMirror;
	private final NoticeReadyEventRecorder readyEvents;
	private final QualityDowngradeBlocker blocker;

	public QualityTransitionService(NamedParameterJdbcTemplate jdbc, JsonMapper jsonMapper,
		ChildQualityTransitionMirror childMirror, NoticeReadyEventRecorder readyEvents,
		QualityDowngradeBlocker blocker) {
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
		this.childMirror = childMirror;
		this.readyEvents = readyEvents;
		this.blocker = blocker;
	}

	/** 게시 불가로 내리는 전이에서 BE3 추천 차단을 같은 TX로 부르는지(차단 스위치). 꺼져 있으면 READY 하향을 막는 경로가 있다. */
	public boolean blocksDowngrades() {
		return blocker.enabled();
	}

	/**
	 * 신규 003의 seq=1 초기 전이. 003 행이 {@code current_transition_seq = 1}이고 현재 품질이 {@code quality}와 같아야 한다.
	 */
	@Transactional(propagation = Propagation.REQUIRED)
	public UUID recordInitial(UUID revisionId, QualityState quality, Actor actor, Reason reason, String policyVersion,
		Instant occurredAt) {
		Objects.requireNonNull(revisionId, "revisionId");
		Objects.requireNonNull(quality, "quality");
		Current current = lock(revisionId);
		if (current.seq() != 1 || !current.quality().equals(quality)) {
			throw new IllegalStateException("초기 전이는 seq=1·현재 품질과 같은 봉투로만 기록합니다: " + revisionId);
		}
		return insert(revisionId, 1, INITIAL_KEY_PREFIX + revisionId, INITIAL_PREVIOUS, quality, actor, reason,
			policyVersion, occurredAt);
	}

	/**
	 * 품질 전이. 같은 버전·같은 멱등 키가 이미 있으면 그 전이를 돌려주고 아무것도 바꾸지 않는다.
	 */
	@Transactional(propagation = Propagation.REQUIRED)
	public Transition transition(UUID revisionId, QualityState next, String idempotencyKey, Actor actor, Reason reason,
		String policyVersion, Instant occurredAt) {
		Objects.requireNonNull(revisionId, "revisionId");
		Objects.requireNonNull(next, "next");
		requireText(idempotencyKey, "idempotencyKey");
		// C02 4.1: 차단 함수와 같은 순서(002 → 003 체인)로 먼저 잠근다(스위치 꺼지면 생략)
		blocker.lockChain(revisionId);
		Current current = lock(revisionId);
		Optional<Transition> existing = find(revisionId, idempotencyKey);
		if (existing.isPresent()) {
			return existing.get();
		}
		long seq = current.seq() + 1;
		UUID runId = insert(revisionId, seq, idempotencyKey, json(current.quality().envelope()), next, actor, reason,
			policyVersion, occurredAt);
		jdbc.update("""
			UPDATE opportunity_revision
			SET overall_status = :overall, quality_state_json = CAST(:state AS jsonb), current_transition_seq = :seq
			WHERE id = :id AND current_transition_seq = :currentSeq
			""", new MapSqlParameterSource().addValue("overall", next.overallStatus())
			.addValue("state", json(next.stateJson())).addValue("seq", seq).addValue("id", revisionId)
			.addValue("currentSeq", current.seq()));
		// 신청 단위 A안(BE3 11-06): 같은 TX에서 자식 단위 버전마다 같은 seq·같은 봉투의 015 행을 복사하고
		// 자식 현재 품질·seq를 맞춘다(BE3 101 무결성 가드·최종화가 자식 seq = 자식 015 seq를 요구)
		childMirror.mirrorTransition(revisionId, runId);
		// READY 도달(이전 ≠ READY, 다음 = READY): 같은 TX에서 단위 버전마다 READY 이벤트(채택이 없으면 만들지 않음)
		if (!READY.equals(current.quality().overallStatus()) && READY.equals(next.overallStatus())) {
			readyEvents.recordReady(revisionId, runId, seq, occurredAt);
		}
		// 품질 하향(다음 품질이 게시 불가): 같은 TX에서 BE3 차단 함수 1회(부모·직속 신청 단위 함께, 스위치 기본 꺼짐)
		// 차단 함수에는 사유 코드만 넘긴다. 운영자 메모는 015 reason_text에 남는다(BE3 11-07 합의)
		blocker.blockIfDenied(revisionId, seq, next, blockReasonCode(reason));
		return new Transition(runId, seq, true);
	}

	/** 게시 차단 사유 코드(sp_block_recommendations): 검수 반려·철회는 그 코드, 그 밖의 하향은 품질 하향. */
	public static final String BLOCK_REASON_QUALITY_DOWNGRADE = "QUALITY_DOWNGRADE";

	static final Set<String> BLOCK_REASON_PASS_THROUGH = Set.of("NOTICE_REVIEW_REJECTED", "NOTICE_REVIEW_REVOKED");

	static String blockReasonCode(Reason reason) {
		return reason != null && BLOCK_REASON_PASS_THROUGH.contains(reason.code()) ? reason.code()
			: BLOCK_REASON_QUALITY_DOWNGRADE;
	}

	/**
	 * 002 → 003 체인(대상 + 직속 신청 단위) 배타 잠금(BE3 {@code fn_be3_lock_revision_chain}, 차단 스위치 꺼지면 생략).
	 * 전이 전에 자체 잠금을 잡는 호출자(검수)는 자기 002 잠금보다 먼저 부른다. {@link #transition} 안에서 다시 불러도 같은 TX라 안전하다.
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public void lockChain(UUID revisionId) {
		blocker.lockChain(revisionId);
	}

	@Transactional(readOnly = true)
	public QualityState current(UUID revisionId) {
		return jdbc.query("""
			SELECT overall_status, quality_state_json::text AS state, current_transition_seq
			FROM opportunity_revision WHERE id = :id
			""", new MapSqlParameterSource("id", revisionId), (rs, n) -> QualityState.of(rs.getString("overall_status"),
			jsonMapper.readValue(rs.getString("state"), MAP))).stream().findFirst()
			.orElseThrow(() -> new IllegalArgumentException("공고 버전이 없습니다: " + revisionId));
	}

	/** 같은 버전·멱등 키로 이미 기록된 전이(재요청 판별용). 없으면 empty. */
	@Transactional(propagation = Propagation.REQUIRED)
	public Optional<Transition> findByIdempotencyKey(UUID revisionId, String idempotencyKey) {
		Objects.requireNonNull(revisionId, "revisionId");
		requireText(idempotencyKey, "idempotencyKey");
		return find(revisionId, idempotencyKey);
	}

	private Current lock(UUID revisionId) {
		List<Current> rows = jdbc.query("""
			SELECT overall_status, quality_state_json::text AS state, current_transition_seq
			FROM opportunity_revision WHERE id = :id FOR UPDATE
			""", new MapSqlParameterSource("id", revisionId), (rs, n) -> new Current(
			QualityState.of(rs.getString("overall_status"), jsonMapper.readValue(rs.getString("state"), MAP)),
			rs.getLong("current_transition_seq")));
		if (rows.isEmpty()) {
			throw new IllegalArgumentException("공고 버전이 없습니다: " + revisionId);
		}
		return rows.getFirst();
	}

	private Optional<Transition> find(UUID revisionId, String idempotencyKey) {
		return jdbc.query("""
			SELECT id, transition_seq FROM processing_run
			WHERE opportunity_revision_id = :id AND event_type = 'QUALITY_TRANSITION' AND idempotency_key = :key
			""", new MapSqlParameterSource().addValue("id", revisionId).addValue("key", idempotencyKey),
			(rs, n) -> new Transition(rs.getObject("id", UUID.class), rs.getLong("transition_seq"), false))
			.stream().findFirst();
	}

	private UUID insert(UUID revisionId, long seq, String idempotencyKey, String previousJson, QualityState next,
		Actor actor, Reason reason, String policyVersion, Instant occurredAt) {
		Objects.requireNonNull(actor, "actor");
		Objects.requireNonNull(reason, "reason");
		requireText(policyVersion, "policyVersion");
		Objects.requireNonNull(occurredAt, "occurredAt");
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO processing_run (id, opportunity_revision_id, document_id, event_type, policy_version, transition_seq,
			    idempotency_key, previous_quality_json, next_quality_json, actor_type, actor_ref, occurred_at,
			    reason_code, reason_text)
			VALUES (:id, :revisionId, NULL, 'QUALITY_TRANSITION', :policy, :seq, :key, CAST(:previous AS jsonb),
			        CAST(:next AS jsonb), :actorType, :actorRef, :occurredAt, :reasonCode, :reasonText)
			""", new MapSqlParameterSource().addValue("id", id).addValue("revisionId", revisionId)
			.addValue("policy", policyVersion).addValue("seq", seq).addValue("key", idempotencyKey)
			.addValue("previous", previousJson).addValue("next", json(next.envelope()))
			.addValue("actorType", actor.type().name()).addValue("actorRef", actor.ref())
			.addValue("occurredAt", Timestamp.from(occurredAt)).addValue("reasonCode", reason.code())
			.addValue("reasonText", reason.text()));
		return id;
	}

	private String json(Map<String, Object> body) {
		return jsonMapper.writeValueAsString(body);
	}

	private static void requireText(String value, String name) {
		if (value == null || value.isBlank()) {
			throw new IllegalArgumentException(name + "은(는) 비어 있을 수 없습니다.");
		}
	}

	private record Current(QualityState quality, long seq) {
	}

	/** 015 actor_type(d_actor_type)·actor_ref. */
	public record Actor(Type type, String ref) {

		public Actor {
			Objects.requireNonNull(type, "type");
			requireText(ref, "ref");
		}

		public enum Type {
			USER, SYSTEM
		}
	}

	/** 015 reason_code·reason_text(사전 없음, BE2 운영값). */
	public record Reason(String code, String text) {

		public Reason {
			requireText(code, "code");
			requireText(text, "text");
		}
	}

	/**
	 * @param created 이번에 새로 기록했으면 true, 같은 멱등 키의 기존 전이면 false
	 */
	public record Transition(UUID runId, long seq, boolean created) {
	}
}
