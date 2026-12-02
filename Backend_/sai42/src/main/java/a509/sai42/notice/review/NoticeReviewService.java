package a509.sai42.notice.review;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.response.ErrorBody.FieldErrorDetail;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.notice.quality.NoticeQualityPolicy;
import a509.sai42.notice.quality.QualityState;
import a509.sai42.notice.quality.QualityTransitionService;
import a509.sai42.notice.quality.QualityTransitionService.Actor;
import a509.sai42.notice.quality.QualityTransitionService.Reason;
import a509.sai42.notice.quality.QualityTransitionService.Transition;
import a509.sai42.notice.review.NoticeAdoptionReader.CurrentAdoption;

/**
 * 공고 버전 운영자 수동 검수(MVP 검수 경로, BE3 11-05 회신 조건부 수용). 검수 결과를 015 품질 전이로 남기고 overall은
 * {@link NoticeQualityPolicy}로 다시 계산한다(READY를 직접 지정하지 않음). 검수 승인은 자격 충족·추천 승인을 뜻하지 않는다.
 *
 * <ul>
 *   <li><b>비활성</b>: {@code sai42.notice.review.enabled=false}(기본)면 503 TEMPORARILY_UNAVAILABLE. 저장·이벤트 경계(B안·READY
 *       이벤트) 확인 뒤 켠다.</li>
 *   <li>권한: 서비스 운영자({@link MembershipQueryService#requireOperator}). 운영자 권한은 호출 권한일 뿐이며 실제 검수 담당자는
 *       운영 절차로 정한다. 행위자는 015 {@code actor_type = USER}, {@code actor_ref} = 운영자 id.</li>
 *   <li>잠금: 002 공고 → 003 버전 {@code FOR UPDATE}(최종화·품질 전이와 같은 순서) 아래에서 모든 조건을 다시 검사한다.</li>
 *   <li>공통 검사: 003이 FINALIZED, 현재 품질 seq = 요청의 {@code expectedTransitionSeq}(검토 중 입력·품질이 바뀌면 412).</li>
 *   <li><b>APPROVED</b>: 요청의 채택 묶음(bundleId·pointerSeq)이 현재 채택과 같고({@link NoticeAdoptionReader}, 채택 없으면 409),
 *       collection·extraction·normalization이 모두 SUCCEEDED 또는 NOT_APPLICABLE(아니면 409 — 검수로 앞 단계를 건너뛰지 못함).
 *       B안 설치 전에는 채택이 없으므로 항상 거절된다.</li>
 *   <li><b>REJECTED</b>: READY에서 내리는 것은 품질 하향이라 게시 차단({@code sp_block_recommendations})이 같은 TX로
 *       걸려야 한다. 차단 스위치({@code sai42.notice.quality.block-recommendations-enabled})가 켜져 있으면 허용하고
 *       ({@link QualityTransitionService}가 체인 잠금 → 015 전이·미러 → 차단 함수 순으로 처리), 꺼져 있으면 409.</li>
 *   <li><b>REVOKED</b>(승인 철회): 현재 검수 상태가 APPROVED인 버전만(아니면 409). overall은 규칙상 BLOCKED가 된다.
 *       READY에서 내리는 경우는 REJECTED와 같이 차단 스위치가 켜져 있을 때만 허용한다(같은 TX에서 게시 차단). 철회 뒤 다시
 *       APPROVED 검수는 할 수 있다(새 전이).</li>
 *   <li>멱등: 키 {@code review:{버전}:{expectedSeq}:{decision}}. 같은 요청을 다시 보내면 기존 전이를 돌려준다(seq 검사보다 먼저 확인).</li>
 * </ul>
 */
@Service
public class NoticeReviewService {

	public static final String REASON_APPROVED = "NOTICE_REVIEW_APPROVED";
	public static final String REASON_REJECTED = "NOTICE_REVIEW_REJECTED";
	public static final String REASON_REVOKED = "NOTICE_REVIEW_REVOKED";
	private static final Set<String> STAGE_DONE = Set.of("SUCCEEDED", "NOT_APPLICABLE");
	private static final int MAX_NOTE = 1000;

	private final boolean enabled;
	private final MembershipQueryService memberships;
	private final NamedParameterJdbcTemplate jdbc;
	private final QualityTransitionService transitions;
	private final NoticeAdoptionReader adoptions;
	private final Clock clock;

	public NoticeReviewService(@Value("${sai42.notice.review.enabled:false}") boolean enabled,
		MembershipQueryService memberships, NamedParameterJdbcTemplate jdbc, QualityTransitionService transitions,
		NoticeAdoptionReader adoptions, Clock clock) {
		this.enabled = enabled;
		this.memberships = memberships;
		this.jdbc = jdbc;
		this.transitions = transitions;
		this.adoptions = adoptions;
		this.clock = clock;
	}

	@Transactional
	public Result review(UUID operatorId, UUID revisionId, Request request) {
		Objects.requireNonNull(revisionId, "revisionId");
		if (!enabled) {
			throw new BusinessException(CommonErrorCode.TEMPORARILY_UNAVAILABLE, "공고 검수 경로가 아직 활성화되지 않았습니다.");
		}
		memberships.requireOperator(operatorId);
		request.validate();
		String key = "review:" + revisionId + ":" + request.expectedTransitionSeq() + ":" + request.decision();

		List<UUID> owner = jdbc.queryForList("SELECT opportunity_id FROM opportunity_revision WHERE id = :rev",
			new MapSqlParameterSource("rev", revisionId), UUID.class);
		if (owner.isEmpty()) {
			throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);
		}
		// BE3 체인 잠금(002 → 003 체인, 직속 신청 단위 포함)을 자기 002 잠금보다 먼저 잡는다(BE3 11-07, 차단 스위치 꺼지면 생략)
		transitions.lockChain(revisionId);
		// 002 → 003 잠금(최종화·품질 전이와 같은 순서)
		jdbc.queryForList("SELECT id FROM opportunity WHERE id = :id FOR UPDATE",
			new MapSqlParameterSource("id", owner.getFirst()), UUID.class);
		String status = jdbc.queryForObject("SELECT revision_status FROM opportunity_revision WHERE id = :rev FOR UPDATE",
			new MapSqlParameterSource("rev", revisionId), String.class);

		Optional<Transition> previous = transitions.findByIdempotencyKey(revisionId, key);
		if (previous.isPresent()) {
			return new Result(revisionId, request.decision(), previous.get().seq(), transitions.current(revisionId), false);
		}
		if (!"FINALIZED".equals(status)) {
			throw new BusinessException(CommonErrorCode.STATE_CONFLICT, "확정(FINALIZED)된 공고 버전만 검수할 수 있습니다.");
		}
		Long currentSeq = jdbc.queryForObject("SELECT current_transition_seq FROM opportunity_revision WHERE id = :rev",
			new MapSqlParameterSource("rev", revisionId), Long.class);
		if (currentSeq == null || currentSeq != request.expectedTransitionSeq()) {
			throw new BusinessException(CommonErrorCode.VERSION_CONFLICT,
				"검토한 뒤 공고 품질이 바뀌었습니다. 다시 조회한 뒤 검수해 주세요.");
		}
		QualityState current = transitions.current(revisionId);

		QualityState next;
		Reason reason;
		if (request.decision() == Decision.APPROVED) {
			CurrentAdoption adoption = adoptions.current(revisionId).orElseThrow(() -> new BusinessException(
				CommonErrorCode.STATE_CONFLICT, "채택된 정규화 결과(B안 묶음)가 없어 승인할 수 없습니다."));
			if (!adoption.bundleId().equals(request.bundleId()) || adoption.pointerSeq() != request.pointerSeq()) {
				throw new BusinessException(CommonErrorCode.VERSION_CONFLICT,
					"검토한 뒤 채택 묶음이 바뀌었습니다. 다시 조회한 뒤 검수해 주세요.");
			}
			List<String> notDone = new ArrayList<>();
			if (!STAGE_DONE.contains(current.collectionStatus())) {
				notDone.add("collection=" + current.collectionStatus());
			}
			if (!STAGE_DONE.contains(current.extractionStatus())) {
				notDone.add("extraction=" + current.extractionStatus());
			}
			if (!STAGE_DONE.contains(current.normalizationStatus())) {
				notDone.add("normalization=" + current.normalizationStatus());
			}
			if (!notDone.isEmpty()) {
				throw new BusinessException(CommonErrorCode.STATE_CONFLICT,
					"앞 단계가 끝나지 않아 승인할 수 없습니다: " + String.join(", ", notDone));
			}
			next = NoticeQualityPolicy.withStages(current.collectionStatus(), current.extractionStatus(),
				current.normalizationStatus(), "APPROVED");
			reason = new Reason(REASON_APPROVED, request.note());
		} else {
			boolean revoke = request.decision() == Decision.REVOKED;
			if (revoke && !"APPROVED".equals(current.reviewStatus())) {
				throw new BusinessException(CommonErrorCode.STATE_CONFLICT, "승인(APPROVED)된 공고 버전만 철회할 수 있습니다.");
			}
			// READY에서 내리는 반려·철회는 품질 하향이라 게시 차단이 같은 TX로 걸릴 때만 허용한다
			// (전이가 체인 잠금 → 015 → sp_block_recommendations)
			if ("READY".equals(current.overallStatus()) && !transitions.blocksDowngrades()) {
				throw new BusinessException(CommonErrorCode.STATE_CONFLICT,
					"READY 공고의 반려·승인 철회는 게시 차단이 켜진 뒤에만 할 수 있습니다.");
			}
			next = NoticeQualityPolicy.withStages(current.collectionStatus(), current.extractionStatus(),
				current.normalizationStatus(), revoke ? "REVOKED" : "REJECTED");
			reason = new Reason(revoke ? REASON_REVOKED : REASON_REJECTED, request.note());
		}
		Transition transition = transitions.transition(revisionId, next, key,
			new Actor(Actor.Type.USER, operatorId.toString()), reason, NoticeQualityPolicy.VERSION, clock.instant());
		return new Result(revisionId, request.decision(), transition.seq(), next, transition.created());
	}

	public enum Decision {
		APPROVED, REJECTED, REVOKED
	}

	/**
	 * @param expectedTransitionSeq 검토할 때 본 003 품질 seq
	 * @param bundleId              검토한 채택 묶음(APPROVED 필수)
	 * @param pointerSeq            검토한 채택 포인터 세대(APPROVED 필수)
	 * @param note                  검수 사유(필수, 1000자 이하). 015 reason_text에 남는다
	 */
	public record Request(Decision decision, Long expectedTransitionSeq, UUID bundleId, Long pointerSeq, String note) {

		void validate() {
			List<FieldErrorDetail> errors = new ArrayList<>();
			if (decision == null) {
				errors.add(new FieldErrorDetail("decision", "APPROVED·REJECTED·REVOKED 중 하나여야 합니다."));
			}
			if (expectedTransitionSeq == null || expectedTransitionSeq < 1) {
				errors.add(new FieldErrorDetail("expectedTransitionSeq", "검토한 품질 seq(1 이상)가 필요합니다."));
			}
			if (decision == Decision.APPROVED && (bundleId == null || pointerSeq == null || pointerSeq < 1)) {
				errors.add(new FieldErrorDetail("bundleId", "승인에는 검토한 채택 묶음 id와 pointerSeq가 필요합니다."));
			}
			if (note == null || note.isBlank() || note.length() > MAX_NOTE) {
				errors.add(new FieldErrorDetail("note", "검수 사유를 1~" + MAX_NOTE + "자로 적어 주세요."));
			}
			if (!errors.isEmpty()) {
				throw new BusinessException(CommonErrorCode.VALIDATION_ERROR, CommonErrorCode.VALIDATION_ERROR.message(),
					errors);
			}
		}
	}

	/**
	 * @param created 이번에 새로 기록했으면 true, 같은 요청의 기존 전이면 false
	 */
	public record Result(UUID noticeVersionId, Decision decision, long transitionSeq, QualityState quality,
						 boolean created) {
	}
}
