package a509.sai42.notice.version;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.notice.attachment.NoticeAttachmentInventory;
import a509.sai42.notice.quality.NoticeQualityPolicy;
import a509.sai42.notice.quality.QualityState;
import a509.sai42.notice.quality.QualityTransitionService;
import a509.sai42.notice.quality.QualityTransitionService.Actor;
import a509.sai42.notice.quality.QualityTransitionService.Reason;
import tools.jackson.databind.json.JsonMapper;

/**
 * 공고 버전(003) 최종화 처리 단위 — DB-02 판단표 v2(BE3 11-04 회신 반영)의 F0~F7을 잠금 아래 다시 검사하고, 모두 만족하면
 * 015 품질 전이 + 003 FINALIZED + 139 두 basis 행을 <b>한 트랜잭션</b>으로 기록한다.
 *
 * <ul>
 *   <li>F0: 002 공고 → 003 버전 {@code FOR UPDATE} 아래에서 아래 조건을 검사한다(같은 TX에서 전이).</li>
 *   <li>F1: DRAFT. F7: 같은 공고에 상태와 관계없이 더 큰 revision_no가 없음(있으면 제외 사유와 최신 버전 ID를 돌려준다).</li>
 *   <li>F2: list_item COLLECTED, 조건 조회 3종 COLLECTED·EMPTY. F3: 저장된 input_components_json의 정규 JSON 해시 = input_hash.</li>
 *   <li>F5a: {@link NoticeAttachmentInventory} 첨부 목록 해석 완료(첨부 0건도 근거 필요).</li>
 *   <li>F5: 006 ACTIVE 중 PENDING 없음(DOWNLOADED·URL_INVALID·재시도 소진 FAILED만). F6: DOWNLOADED는 007 STORED이고 해시 일치.</li>
 *   <li>F4(기관·금액)는 페이지 트랜잭션에서 저장이 끝났으므로 따로 보지 않는다. 파싱 주기 작업이 지정한 DRAFT는 받은 첨부의 현재 P 또는
 *       시도 종료를 기다리고, 종료 실패로 P가 없는 첨부가 있으면 collection을 PARTIAL로 봉인한다.</li>
 *   <li>품질: collection을 SUCCEEDED(첨부 실패가 있으면 PARTIAL)로, 다른 단계는 그대로, overall은 {@link NoticeQualityPolicy}.
 *       첨부 0건이어도 extraction을 NOT_APPLICABLE로 바꾸지 않는다.</li>
 *   <li>조건을 못 맞추면 아무것도 쓰지 않고 {@link Outcome.Skipped}를 돌려준다(DRAFT 유지, 139 없음). 별도 종료 상태는 없다.</li>
 *   <li>호출: {@link NoticeFinalizationRunner}가 후보를 한 건씩 각자 트랜잭션으로 부른다. 주기 실행
 *       ({@link NoticeFinalizationScheduler})은 {@code sai42.notice.finalization.enabled=true}일 때만 켜진다(기본 꺼짐).
 *       품질 하향 차단({@code sp_block_recommendations})은 BE3 2차 제공 뒤 연결한다(이 경로는 하향이 아니다).</li>
 * </ul>
 */
@Service
public class NoticeRevisionFinalization {

	public static final Actor FINALIZER_ACTOR = new Actor(Actor.Type.SYSTEM, "be2-notice-finalizer/v1");
	public static final Reason REVISION_FINALIZED = new Reason("REVISION_FINALIZED", "공고 버전 입력 봉인(FINALIZED)");
	private static final List<String> LOOKUPS = List.of(NoticeInputComponents.BASIS_AMOUNT,
		NoticeInputComponents.LICENSE_LIMIT, NoticeInputComponents.PARTICIPATION_REGION);

	private final NamedParameterJdbcTemplate jdbc;
	private final NoticeRevisionFinalizer finalizer;
	private final QualityTransitionService transitions;
	private final NoticeAttachmentInventory inventory;
	private final JsonMapper jsonMapper;
	private final Clock clock;
	@Value("${sai42.notice.parse.enabled:false}")
	private boolean parseEnabled;
	/** 파싱을 기다리는 DRAFT(파싱 주기 작업의 지정 버전). 이 버전만 파싱 대기를 건다 */
	@Value("${sai42.notice.parse.revision-id:}")
	private String parseRevisionId;

	NoticeRevisionFinalization(NamedParameterJdbcTemplate jdbc, NoticeRevisionFinalizer finalizer,
		QualityTransitionService transitions, NoticeAttachmentInventory inventory, JsonMapper jsonMapper, Clock clock) {
		this.jdbc = jdbc;
		this.finalizer = finalizer;
		this.transitions = transitions;
		this.inventory = inventory;
		this.jsonMapper = jsonMapper;
		this.clock = clock;
	}

	/**
	 * 최종화 후보(DRAFT) — {@code after} 다음부터 생성 순서({@code created_at, id})로 최대 {@code limit}건.
	 *
	 * <p>같은 공고에 더 큰 revision_no가 있는 옛 DRAFT(F7 SUPERSEDED)는 다시 봐도 결과가 바뀌지 않으므로 후보에서 뺀다. 그 행은 지우거나
	 * 바꾸지 않고 DRAFT로 남으며, 제외 사유와 최신 버전은 003 데이터로 언제든 다시 확인할 수 있다({@link #supersededDrafts}).
	 * 조건 검사는 {@link #finalizeIfReady}가 잠금 아래에서 다시 한다(여기서 거른 결과를 믿지 않는다).</p>
	 *
	 * @param after 이전 페이지의 마지막 후보. 첫 페이지는 null
	 */
	@Transactional(readOnly = true)
	public List<Candidate> candidates(Candidate after, int limit) {
		if (limit <= 0) {
			throw new IllegalArgumentException("limit은 1 이상이어야 합니다.");
		}
		MapSqlParameterSource params = new MapSqlParameterSource("limit", limit)
			.addValue("afterAt", after == null ? null : Timestamp.from(after.createdAt()))
			.addValue("afterId", after == null ? null : after.revisionId());
		return jdbc.query("""
			SELECT r.id, r.created_at FROM opportunity_revision r
			WHERE r.revision_status = 'DRAFT'
			  AND NOT EXISTS (SELECT 1 FROM opportunity_revision n
			                  WHERE n.opportunity_id = r.opportunity_id AND n.revision_no > r.revision_no)
			  AND (CAST(:afterAt AS timestamptz) IS NULL OR (r.created_at, r.id) > (CAST(:afterAt AS timestamptz), CAST(:afterId AS uuid)))
			ORDER BY r.created_at, r.id
			LIMIT :limit
			""", params, (rs, i) -> new Candidate(rs.getObject("id", UUID.class),
			rs.getTimestamp("created_at").toInstant()));
	}

	/**
	 * 후보에서 빠진 옛 DRAFT(같은 공고에 더 큰 revision_no가 있음)와 그 공고의 최신 버전 — 제외 사유·최신 버전 연결 추적용
	 * (DB-02 BE3 회신). 생성 순서로 최대 {@code limit}건.
	 */
	@Transactional(readOnly = true)
	public List<Superseded> supersededDrafts(int limit) {
		if (limit <= 0) {
			throw new IllegalArgumentException("limit은 1 이상이어야 합니다.");
		}
		return jdbc.query("""
			SELECT r.id, r.revision_no, latest.id AS latest_id, latest.revision_no AS latest_no
			FROM opportunity_revision r
			JOIN LATERAL (SELECT n.id, n.revision_no FROM opportunity_revision n
			              WHERE n.opportunity_id = r.opportunity_id ORDER BY n.revision_no DESC LIMIT 1) latest ON true
			WHERE r.revision_status = 'DRAFT' AND latest.revision_no > r.revision_no
			ORDER BY r.created_at, r.id
			LIMIT :limit
			""", new MapSqlParameterSource("limit", limit), (rs, i) -> new Superseded(rs.getObject("id", UUID.class),
			rs.getLong("revision_no"), rs.getObject("latest_id", UUID.class), rs.getLong("latest_no")));
	}

	/** 최종화 후보 한 건과 페이지 커서. */
	public record Candidate(UUID revisionId, Instant createdAt) {

		public Candidate {
			Objects.requireNonNull(revisionId, "revisionId");
			Objects.requireNonNull(createdAt, "createdAt");
		}
	}

	/** 더 새 버전 때문에 최종화하지 않는 옛 DRAFT와 같은 공고의 최신 버전. */
	public record Superseded(UUID revisionId, long revisionNo, UUID latestRevisionId, long latestRevisionNo) {
	}

	@Transactional(propagation = Propagation.REQUIRED)
	@SuppressWarnings("unchecked")
	public Outcome finalizeIfReady(UUID revisionId) {
		Objects.requireNonNull(revisionId, "revisionId");
		MapSqlParameterSource params = new MapSqlParameterSource("rev", revisionId);
		List<UUID> owner = jdbc.queryForList("SELECT opportunity_id FROM opportunity_revision WHERE id = :rev", params,
			UUID.class);
		if (owner.isEmpty()) {
			throw new IllegalArgumentException("공고 버전이 없습니다: " + revisionId);
		}
		UUID opportunityId = owner.getFirst();
		// F0: 002 → 003 잠금(최종화 전이·139와 같은 순서)
		jdbc.queryForList("SELECT id FROM opportunity WHERE id = :id FOR UPDATE", new MapSqlParameterSource("id",
			opportunityId), UUID.class);
		Map<String, Object> revision = jdbc.queryForMap("""
			SELECT revision_no, revision_status, input_hash, input_components_json::text AS components
			FROM opportunity_revision WHERE id = :rev FOR UPDATE
			""", params);
		// F1
		if (!"DRAFT".equals(revision.get("revision_status"))) {
			return Outcome.Skipped.of(revisionId, SkipReason.NOT_DRAFT, null);
		}
		// F7: 상태와 관계없이 더 큰 revision_no
		List<UUID> newer = jdbc.queryForList("""
			SELECT id FROM opportunity_revision WHERE opportunity_id = :op AND revision_no > :no
			ORDER BY revision_no DESC LIMIT 1
			""", new MapSqlParameterSource().addValue("op", opportunityId).addValue("no", revision.get("revision_no")),
			UUID.class);
		if (!newer.isEmpty()) {
			return new Outcome.Skipped(revisionId, SkipReason.SUPERSEDED, "더 새 공고 버전이 있음", newer.getFirst());
		}
		// F2·F3
		Map<String, Object> stored = jsonMapper.readValue((String) revision.get("components"), Map.class);
		Map<String, Object> components = stored.get("components") instanceof Map<?, ?> m ? (Map<String, Object>) m
			: Map.of();
		if (!"COLLECTED".equals(status(components, NoticeInputComponents.LIST_ITEM))) {
			return Outcome.Skipped.of(revisionId, SkipReason.INPUT_INCOMPLETE, NoticeInputComponents.LIST_ITEM);
		}
		for (String lookup : LOOKUPS) {
			String status = status(components, lookup);
			if (!"COLLECTED".equals(status) && !"EMPTY".equals(status)) {
				return Outcome.Skipped.of(revisionId, SkipReason.INPUT_INCOMPLETE, lookup + "=" + status);
			}
		}
		if (!NoticeCanonicalJson.sha256Hex(stored).equals(revision.get("input_hash"))) {
			return Outcome.Skipped.of(revisionId, SkipReason.INPUT_HASH_MISMATCH, null);
		}
		// F5a
		NoticeAttachmentInventory.Result attachments = inventory.check(revisionId);
		if (!attachments.complete()) {
			return Outcome.Skipped.of(revisionId, SkipReason.ATTACHMENT_LIST_INCOMPLETE,
				attachments.issues().stream().map(i -> i.code() + (i.detail() == null ? "" : ":" + i.detail()))
					.reduce((a, b) -> a + "," + b).orElse(null));
		}
		// F5·F6
		Map<String, Object> documents = jdbc.queryForMap("""
			SELECT count(*) FILTER (WHERE d.download_status = 'PENDING') AS pending,
			       count(*) FILTER (WHERE d.download_status IN ('URL_INVALID', 'FAILED')) AS failed,
			       count(*) FILTER (WHERE d.download_status = 'DOWNLOADED'
			                          AND (o.id IS NULL OR o.storage_status <> 'STORED' OR d.content_hash IS NULL
			                               OR d.content_hash <> o.content_hash)) AS mismatched
			FROM document d LEFT JOIN stored_object o ON o.id = d.stored_object_id
			WHERE d.opportunity_revision_id = :rev AND d.document_status = 'ACTIVE'
			""", params);
		if (((Number) documents.get("pending")).longValue() > 0) {
			return Outcome.Skipped.of(revisionId, SkipReason.ATTACHMENT_PENDING, documents.get("pending") + "건");
		}
		if (((Number) documents.get("mismatched")).longValue() > 0) {
			return Outcome.Skipped.of(revisionId, SkipReason.ATTACHMENT_HASH_MISMATCH, documents.get("mismatched") + "건");
		}
		// 파싱 대기: 파싱 주기 작업이 지정한 DRAFT만(다른 DRAFT는 지금처럼 봉인하고 확정 뒤 모드가 파싱한다).
		// 받은 첨부마다 현재 P가 있거나, 시도가 끝나 더 진행하지 않는 상태(종료 실패·형식 미지원)여야 봉인한다.
		// 종료 실패 문서는 성공으로 치지 않고 collection을 PARTIAL로 남겨 수동 확인 대상으로 둔다(AI 11-12).
		long unparsed = 0;
		if (parseEnabled && revisionId.toString().equalsIgnoreCase(parseRevisionId == null ? "" : parseRevisionId.trim())) {
			Map<String, Object> parse = jdbc.queryForMap("""
				SELECT count(*) FILTER (WHERE NOT EXISTS (SELECT 1 FROM notice_document_current_parse c WHERE c.document_id = d.id)
				                          AND (EXISTS (SELECT 1 FROM processing_run p WHERE p.document_id = d.id
				                                       AND p.event_type = 'PROCESSING' AND p.run_status IN ('QUEUED', 'PROCESSING'))
				                               OR NOT EXISTS (SELECT 1 FROM processing_run p WHERE p.document_id = d.id
				                                              AND p.event_type = 'PROCESSING'))) AS waiting,
				       count(*) FILTER (WHERE NOT EXISTS (SELECT 1 FROM notice_document_current_parse c
				                                          WHERE c.document_id = d.id)) AS unparsed
				FROM document d
				WHERE d.opportunity_revision_id = :rev AND d.document_status = 'ACTIVE' AND d.download_status = 'DOWNLOADED'
				""", params);
			if (((Number) parse.get("waiting")).longValue() > 0) {
				return Outcome.Skipped.of(revisionId, SkipReason.PARSING_INCOMPLETE, parse.get("waiting") + "건");
			}
			unparsed = ((Number) parse.get("unparsed")).longValue();
		}
		boolean partial = ((Number) documents.get("failed")).longValue() > 0 || unparsed > 0;

		Instant now = clock.instant();
		QualityState current = transitions.current(revisionId);
		QualityState next = NoticeQualityPolicy.withStages(partial ? "PARTIAL" : "SUCCEEDED", current.extractionStatus(),
			current.normalizationStatus(), current.reviewStatus());
		QualityTransitionService.Transition transition = transitions.transition(revisionId, next,
			"finalize:" + revisionId, FINALIZER_ACTOR, REVISION_FINALIZED, NoticeQualityPolicy.VERSION, now);
		NoticeRevisionFinalizer.Finalized finalized = finalizer.finalizeDraft(revisionId, now);
		return new Outcome.Finalized(revisionId, finalized.revisionNo(), transition.seq(), next, finalized.finalizedAt());
	}

	private static String status(Map<String, Object> components, String key) {
		return components.get(key) instanceof Map<?, ?> component && component.get("status") instanceof String s ? s : null;
	}

	public enum SkipReason {
		/** 이미 FINALIZED */
		NOT_DRAFT,
		/** F7: 같은 공고에 더 큰 revision_no가 있음 */
		SUPERSEDED,
		/** F2: 입력 구성 요소 미확보 */
		INPUT_INCOMPLETE,
		/** F3: input_hash 재계산 불일치 */
		INPUT_HASH_MISMATCH,
		/** F5a: 첨부 목록 해석 완료 근거 없음 */
		ATTACHMENT_LIST_INCOMPLETE,
		/** F5: 다운로드가 끝나지 않은 첨부 */
		ATTACHMENT_PENDING,
		/** F6: 받은 첨부의 006·007 불일치 */
		ATTACHMENT_HASH_MISMATCH,
		/** 파싱 지정 버전에서 현재 P를 아직 받지 못했고 시도가 진행 중이거나 아직 없음(종료 실패는 기다리지 않음). */
		PARSING_INCOMPLETE
	}

	public sealed interface Outcome {

		/** 015 품질 전이 + 003 FINALIZED + 139 */
		record Finalized(UUID revisionId, long revisionNo, long transitionSeq, QualityState quality, Instant finalizedAt)
			implements Outcome {
		}

		/**
		 * 아무것도 쓰지 않음(DRAFT 유지).
		 *
		 * @param latestRevisionId SUPERSEDED일 때 같은 공고의 가장 큰 revision_no 버전(최신 버전 연결 추적)
		 */
		record Skipped(UUID revisionId, SkipReason reason, String detail, UUID latestRevisionId) implements Outcome {

			static Skipped of(UUID revisionId, SkipReason reason, String detail) {
				return new Skipped(revisionId, reason, detail, null);
			}
		}
	}
}
