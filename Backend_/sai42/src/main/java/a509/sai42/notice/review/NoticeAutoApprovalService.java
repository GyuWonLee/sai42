package a509.sai42.notice.review;

import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.notice.quality.NoticeQualityPolicy;
import a509.sai42.notice.quality.QualityState;
import a509.sai42.notice.quality.QualityTransitionService;
import a509.sai42.notice.quality.QualityTransitionService.Actor;
import a509.sai42.notice.quality.QualityTransitionService.Reason;
import a509.sai42.notice.review.NoticeAdoptionReader.CurrentAdoption;
import a509.sai42.notice.structuring.InputSelectionAutoRule;

/**
 * 채택 뒤 품질 처리 — 단계 완료 기록과 시스템 자동 승인(BE3 11-11 팀 결정 1번).
 *
 * <p>구조화 실행기가 채택(S0)을 바꾼 <b>뒤 별도 트랜잭션</b>에서 {@link #afterAdoption}을 부른다. 채택 트랜잭션 안에서 부르지 않는다:
 * 채택은 002·003을 먼저 잠그는데, 품질 전이는 BE3 체인 잠금을 002보다 먼저 잡아야 해서(사람 검수와 같은 순서) 순서가 뒤집힌다.</p>
 *
 * <ol>
 *   <li><b>단계 완료 기록</b>(스위치와 무관): 현재 채택이 있고 S1 자동 규칙으로 보류가 아니면(모든 문서 파싱 완료) extraction·
 *       normalization을 SUCCEEDED로 남긴다(actor SYSTEM, 사유 {@value #REASON_STAGES}). 검수 상태는 그대로라 READY가 되지 않는다.
 *       이 기록이 없으면 사람 검수 승인도 "앞 단계 미완료"로 막힌다.</li>
 *   <li><b>자동 승인</b>({@code sai42.notice.review.auto-approve.enabled}, 기본 꺼짐): 사람 검수 승인과 같은 조건(현재 채택 묶음·
 *       포인터 세대, collection·extraction·normalization이 SUCCEEDED·NOT_APPLICABLE)에 더해, 현재 채택의 S2가 채택한 영역이
 *       1개 이상이고, 내려받기·파싱 실패·미지원 형식 등 S1 보류가 없고, 검수 상태가 UNREVIEWED일 때만 APPROVED로 전이한다.
 *       actor SYSTEM·ref {@value #RULE_VERSION}, 사유 코드 {@value #REASON_AUTO_APPROVED}, 사유 글에 규칙 버전·묶음·세대를 남긴다.</li>
 * </ol>
 * 사람이 남긴 검수 결정(APPROVED·REJECTED·REVOKED·IN_REVIEW)은 덮어쓰지 않는다. "자동 승인 여부"와 "추천 품질 검증 완료 여부"는
 * 따로다: 자동 승인은 015 사유 코드로만 구분되고 사람 검수 완료로 표시하지 않는다.
 */
@Service
public class NoticeAutoApprovalService {

	public static final String RULE_VERSION = "notice-auto-approve/v1";
	public static final String REASON_AUTO_APPROVED = "NOTICE_REVIEW_AUTO_APPROVED";
	public static final String STAGES_RULE_VERSION = "structuring-stages/v1";
	public static final String REASON_STAGES = "NOTICE_STRUCTURING_ADOPTED";
	private static final Set<String> STAGE_DONE = Set.of("SUCCEEDED", "NOT_APPLICABLE");

	public enum Approval {
		/** 이번에 자동 승인했다 */
		APPROVED,
		/** 이미 이 채택 세대로 자동 승인했다(같은 요청 재실행) */
		ALREADY_APPROVED,
		/** 스위치가 꺼져 있다 */
		DISABLED,
		/** 조건을 못 채웠다({@link Result#reason}) */
		NOT_ELIGIBLE
	}

	/**
	 * @param stagesMarked 이번에 단계 완료를 기록했는지
	 * @param approval     자동 승인 결과
	 * @param reason       NOT_ELIGIBLE 사유(NO_ADOPTION·INPUT_HELD:&lt;S1 사유&gt;·NO_ADOPTED_AREA·STAGES_NOT_DONE·
	 *                     REVIEW_DECIDED:&lt;검수 상태&gt;). 그 밖에는 null
	 */
	public record Result(boolean stagesMarked, Approval approval, String reason, QualityState quality) {
	}

	private final boolean enabled;
    // A pinned recovery scopes paid extraction and automatic review to the same revision.
    @Value("${sai42.notice.structuring.recovery.revision-id:#{null}}")
    private UUID recoveryRevisionId;
	private final NamedParameterJdbcTemplate jdbc;
	private final QualityTransitionService transitions;
	private final NoticeAdoptionReader adoptions;
	private final InputSelectionAutoRule inputRule;
	private final Clock clock;

	public NoticeAutoApprovalService(@Value("${sai42.notice.review.auto-approve.enabled:false}") boolean enabled,
		NamedParameterJdbcTemplate jdbc, QualityTransitionService transitions, NoticeAdoptionReader adoptions,
		InputSelectionAutoRule inputRule, Clock clock) {
		this.enabled = enabled;
		this.jdbc = jdbc;
		this.transitions = transitions;
		this.adoptions = adoptions;
		this.inputRule = inputRule;
		this.clock = clock;
	}

	@Transactional
	public Result afterAdoption(UUID revisionId) {
		List<UUID> owner = jdbc.queryForList("SELECT opportunity_id FROM opportunity_revision WHERE id = :rev",
			new MapSqlParameterSource("rev", revisionId), UUID.class);
		if (owner.isEmpty()) {
			throw new IllegalArgumentException("공고 버전이 없습니다: " + revisionId);
		}
		// 사람 검수와 같은 잠금 순서: BE3 체인 → 002 → 003
		transitions.lockChain(revisionId);
		jdbc.queryForList("SELECT id FROM opportunity WHERE id = :id FOR UPDATE",
			new MapSqlParameterSource("id", owner.getFirst()), UUID.class);
		String status = jdbc.queryForObject("SELECT revision_status FROM opportunity_revision WHERE id = :rev FOR UPDATE",
			new MapSqlParameterSource("rev", revisionId), String.class);
		QualityState current = transitions.current(revisionId);
		Optional<CurrentAdoption> adoption = "FINALIZED".equals(status) ? adoptions.current(revisionId) : Optional.empty();
		if (adoption.isEmpty()) {
			return new Result(false, enabled ? Approval.NOT_ELIGIBLE : Approval.DISABLED, "NO_ADOPTION", current);
		}
		CurrentAdoption a = adoption.get();
		InputSelectionAutoRule.Result input = inputRule.evaluate(revisionId);
		if (!input.selected()) {
			return new Result(false, enabled ? Approval.NOT_ELIGIBLE : Approval.DISABLED,
				"INPUT_HELD:" + input.holdReason(), current);
		}
		// 채택한 S1이 지금 문서 전체와 같아야 한다(채택 뒤 새 문서가 들어오거나 다시 파싱되면 옛 S1로 단계 완료·승인하지 않는다)
		UUID adoptedSelection = jdbc.queryForObject("""
			SELECT s.input_selection_id FROM notice_adoption_bundle b JOIN notice_review_snapshot s ON s.id = b.review_snapshot_id
			WHERE b.id = :bundle
			""", new MapSqlParameterSource("bundle", a.bundleId()), UUID.class);
		if (!inputRule.matchesCurrent(revisionId, adoptedSelection)) {
			return new Result(false, enabled ? Approval.NOT_ELIGIBLE : Approval.DISABLED,
				InputSelectionAutoRule.INPUT_SELECTION_STALE, current);
		}

		boolean marked = false;
		if (!STAGE_DONE.contains(current.extractionStatus()) || !STAGE_DONE.contains(current.normalizationStatus())) {
			QualityState next = NoticeQualityPolicy.withStages(current.collectionStatus(), "SUCCEEDED", "SUCCEEDED",
				current.reviewStatus());
			marked = transitions.transition(revisionId, next, key("structuring-stages", revisionId, a),
				new Actor(Actor.Type.SYSTEM, STAGES_RULE_VERSION), new Reason(REASON_STAGES, describe(STAGES_RULE_VERSION, a)),
				NoticeQualityPolicy.VERSION, clock.instant()).created();
			current = transitions.current(revisionId);
		}
		if (!enabled || (recoveryRevisionId != null && !recoveryRevisionId.equals(revisionId))) {
			return new Result(marked, Approval.DISABLED, null, current);
		}
		String approveKey = key("auto-review", revisionId, a);
		if (transitions.findByIdempotencyKey(revisionId, approveKey).isPresent()) {
			return new Result(marked, Approval.ALREADY_APPROVED, null, current);
		}
		Integer areas = jdbc.queryForObject("""
			SELECT count(*) FROM notice_adoption_bundle b
			JOIN notice_review_area_adoption raa ON raa.review_snapshot_id = b.review_snapshot_id
			WHERE b.id = :bundle
			""", new MapSqlParameterSource("bundle", a.bundleId()), Integer.class);
		if (areas == null || areas == 0) {
			return new Result(marked, Approval.NOT_ELIGIBLE, "NO_ADOPTED_AREA", current);
		}
		if (!STAGE_DONE.contains(current.collectionStatus()) || !STAGE_DONE.contains(current.extractionStatus())
			|| !STAGE_DONE.contains(current.normalizationStatus())) {
			return new Result(marked, Approval.NOT_ELIGIBLE, "STAGES_NOT_DONE", current);
		}
		if (!"UNREVIEWED".equals(current.reviewStatus())) {
			return new Result(marked, Approval.NOT_ELIGIBLE, "REVIEW_DECIDED:" + current.reviewStatus(), current);
		}
		QualityState next = NoticeQualityPolicy.withStages(current.collectionStatus(), current.extractionStatus(),
			current.normalizationStatus(), "APPROVED");
		transitions.transition(revisionId, next, approveKey, new Actor(Actor.Type.SYSTEM, RULE_VERSION),
			new Reason(REASON_AUTO_APPROVED, describe(RULE_VERSION, a)), NoticeQualityPolicy.VERSION, clock.instant());
		return new Result(marked, Approval.APPROVED, null, transitions.current(revisionId));
	}

	/**
	 * 채택 뒤 처리를 (다시) 해야 할 수 있는 공고 버전: 채택이 있는 확정 버전 중 extraction·normalization이 아직 완료가 아니거나, 스위치가
	 * 켜져 있고 검수 상태가 UNREVIEWED인 것(확정 시각 순). 채택 뒤 처리가 실패했거나 스위치를 나중에 켠 경우를 실행기가 이어 처리한다
	 * (리뷰 지적: 채택된 버전은 대상 고르기에서 빠지므로 따로 찾아야 한다). 조건을 못 채우는 버전도 나올 수 있고, 그때
	 * {@link #afterAdoption}은 NOT_ELIGIBLE을 돌려준다.
	 */
	@Transactional(readOnly = true)
	public List<UUID> pendingAfterAdoption(int limit) {
		return pendingAfterAdoption(limit, null);
	}

	/**
	 * {@link #pendingAfterAdoption(int)}와 같되 {@code afterId} 다음 버전부터(id 순). 조건을 못 채워 상태가 바뀌지 않는 버전이 앞쪽에
	 * 쌓여도 호출자가 커서를 이어 가면 뒤쪽 버전에 도달한다(구조화 실행기가 매 바퀴 부른다).
	 */
	@Transactional(readOnly = true)
	public List<UUID> pendingAfterAdoption(int limit, UUID afterId) {
		return jdbc.queryForList("""
			SELECT r.id FROM opportunity_revision r
			JOIN notice_adoption_pointer p ON p.opportunity_revision_id = r.id
			WHERE r.revision_status = 'FINALIZED'
			  AND (CAST(:after AS uuid) IS NULL OR r.id > CAST(:after AS uuid))
			  AND (coalesce(r.quality_state_json->>'extraction_status', '') NOT IN ('SUCCEEDED', 'NOT_APPLICABLE')
			       OR coalesce(r.quality_state_json->>'normalization_status', '') NOT IN ('SUCCEEDED', 'NOT_APPLICABLE')
			       OR (:enabled AND (CAST(:only AS uuid) IS NULL OR r.id=CAST(:only AS uuid))
                         AND r.quality_state_json->>'review_status' = 'UNREVIEWED'))
			ORDER BY r.id
			LIMIT :limit
			""", new MapSqlParameterSource("enabled", enabled).addValue("limit", limit).addValue("after", afterId).addValue("only", recoveryRevisionId), UUID.class);
	}

	private static String key(String prefix, UUID revisionId, CurrentAdoption a) {
		return prefix + ":" + revisionId + ":" + a.bundleId() + ":" + a.pointerSeq();
	}

	private static String describe(String rule, CurrentAdoption a) {
		return "rule=" + rule + " bundle=" + a.bundleId() + " pointerSeq=" + a.pointerSeq();
	}
}
