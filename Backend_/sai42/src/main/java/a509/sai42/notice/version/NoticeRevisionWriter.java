package a509.sai42.notice.version;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.notice.outbox.NoticeOutboxWriter;
import a509.sai42.notice.quality.QualityState;
import a509.sai42.notice.quality.QualityTransitionService;
import a509.sai42.notice.quality.QualityTransitionService.Actor;
import a509.sai42.notice.quality.QualityTransitionService.Reason;
import tools.jackson.databind.json.JsonMapper;

/**
 * 신규 공고 버전(003 DRAFT) 생성 — 003 INSERT + 015 seq=1 초기 품질 전이를 <b>한 트랜잭션</b>으로
 * (ERD 003 tg_revision_quality_consistency, service-rules BE2 9절). 호출자 트랜잭션에 참여한다(REQUIRED).
 *
 * <ul>
 *   <li>{@code revision_no}: 002 공고 행 {@code FOR UPDATE} 아래 MAX+1(새 차수·정정 수집본·재정규화 모두). 원천 차수는
 *       {@code source_notice_order}에 원문 보존(정렬 키 아님).</li>
 *   <li>입력 구성({@code input_components_json})은 호출자가 {@link NoticeInputComponents}로 넘기고, {@code schema_version}은 그
 *       schema, {@code input_hash}는 그 객체의 정규 JSON SHA-256으로 이 클래스가 계산한다(ERD 2026-11-04: 저장값으로 재계산 가능,
 *       Java가 해시 일치 책임). {@code structure_version}·{@code canonical_hash}·{@code canonical_payload}·
 *       {@code input_source_refs_json}은 호출자가 넘긴다({@link NoticeCanonicalPayload}). DB 제약(NOT NULL·
 *       UNIQUE NULLS NOT DISTINCT(opportunity_id, source_notice_order, input_hash, structure_version)·구성 요소 구조 CHECK)이 적용된다.</li>
 *   <li>초기 품질은 호출자가 넘긴 {@link QualityState}로 003에 쓰고, 같은 값으로 015 seq=1 전이를 기록한다.
 *       {@code history_completeness}는 변경 이력 수집 전이라 {@code UNKNOWN}(BE2 초기값).</li>
 *   <li><b>DRAFT 생성에서는 139를 만들지 않는다</b>(BE3 회신 2026-11-04). BE3 접수는 대상 스냅샷을 FINALIZED 003으로만 받고
 *       원인 버전보다 오래된 대상은 거절하므로, 139 두 basis 행은 DRAFT→FINALIZED 전이와 같은 트랜잭션에서
 *       {@link NoticeRevisionFinalizer}가 기록한다. FINALIZED 전에 끝나는 DRAFT는 139 없이 끝난다.
 *       <b>예외(11-07 BE3 합의)</b>: 공개 버전이 있는 공고의 정정 DRAFT는 게시 보호 관측용 {@code NOTICE_CORRECTION_DRAFTED}
 *       두 행을 {@link #createOrRefreshDraft}가 같은 트랜잭션에서 남긴다(분석 작업 아님, BE3 OBSERVED 응답).</li>
 *   <li>재관측 판정은 두 경로로 나눈다(74 보고서 12-5, BE3 "영향 없음" 회신). 정기 수집({@link #createDraftIfAbsent})은
 *       structure_version과 관계없이 같은 (공고, 원천 차수, input_hash)면 재관측이다. 매핑 오류 수정용 명시적 재정규화
 *       ({@link #createRenormalizedDraftIfAbsent})만 같은 input_hash·새 structure_version으로 새 003을 만든다. 두 경로 모두 최종화 시
 *       139 trigger는 {@code NOTICE_VERSION_CREATED}·changeType {@code ADDED}이며, 재정규화라는 사실은 003의 같은 input_hash·
 *       새 structure_version으로 추적한다.</li>
 * </ul>
 *
 * <p>2026-11-04 현재 이 클래스를 부르는 수집 경로(페이지 커밋 확장)는 없다. FINALIZED 조건·정정(NOTICE_CORRECTED)은 미합의.</p>
 */
@Service
public class NoticeRevisionWriter {

	public static final String HISTORY_COMPLETENESS_INITIAL = "UNKNOWN";
	/** BE2 운영값(사전 없음): 초기 전이 행위자·사유·정책 버전. */
	public static final Actor SYSTEM_ACTOR = new Actor(Actor.Type.SYSTEM, "be2-notice-collector/v1");
	public static final Reason REVISION_CREATED = new Reason("REVISION_CREATED", "공고 버전 생성(초기 품질)");
	public static final String QUALITY_POLICY_VERSION = "notice-quality/v1";

	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper jsonMapper;
	private final QualityTransitionService transitions;
	private final NoticeOutboxWriter outbox;

	public NoticeRevisionWriter(NamedParameterJdbcTemplate jdbc, JsonMapper jsonMapper,
		QualityTransitionService transitions, NoticeOutboxWriter outbox) {
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
		this.transitions = transitions;
		this.outbox = outbox;
	}

	@Transactional(propagation = Propagation.REQUIRED)
	public CreatedRevision createDraft(DraftRevision draft) {
		Objects.requireNonNull(draft, "draft");
		lockOpportunity(draft.opportunityId());
		long revisionNo = jdbc.queryForObject(
			"SELECT COALESCE(MAX(revision_no), 0) + 1 FROM opportunity_revision WHERE opportunity_id = :id",
			new MapSqlParameterSource("id", draft.opportunityId()), Long.class);
		UUID revisionId = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, unified_notice_no,
			    business_division_name, notice_title, notice_published_at, schema_version, structure_version, input_hash,
			    canonical_hash, canonical_payload, input_source_refs_json, input_components_json, quality_state_json,
			    overall_status, current_transition_seq, history_completeness, revision_status, created_at)
			VALUES (:id, :opportunityId, :revisionNo, :order, :unifiedNo, :division, :title, :publishedAt, :schemaVersion,
			        :structureVersion, :inputHash, :canonicalHash, CAST(:canonical AS jsonb), CAST(:sourceRefs AS jsonb),
			        CAST(:components AS jsonb), CAST(:quality AS jsonb), :overall, 1, :history, 'DRAFT', :createdAt)
			""", new MapSqlParameterSource().addValue("id", revisionId).addValue("opportunityId", draft.opportunityId())
			.addValue("revisionNo", revisionNo).addValue("order", draft.sourceNoticeOrder())
			.addValue("unifiedNo", draft.unifiedNoticeNo()).addValue("division", draft.businessDivisionName())
			.addValue("title", draft.noticeTitle())
			.addValue("publishedAt", draft.noticePublishedAt() == null ? null : Timestamp.from(draft.noticePublishedAt()))
			.addValue("schemaVersion", draft.schemaVersion()).addValue("structureVersion", draft.structureVersion())
			.addValue("inputHash", draft.inputHash()).addValue("canonicalHash", draft.canonicalHash())
			.addValue("canonical", jsonMapper.writeValueAsString(draft.canonicalPayload()))
			.addValue("sourceRefs", jsonMapper.writeValueAsString(draft.inputSourceRefs()))
			.addValue("components", jsonMapper.writeValueAsString(draft.inputComponents().toJson()))
			.addValue("quality", jsonMapper.writeValueAsString(draft.initialQuality().stateJson()))
			.addValue("overall", draft.initialQuality().overallStatus()).addValue("history", HISTORY_COMPLETENESS_INITIAL)
			.addValue("createdAt", Timestamp.from(draft.occurredAt())));
		UUID transitionRunId = transitions.recordInitial(revisionId, draft.initialQuality(), SYSTEM_ACTOR,
			REVISION_CREATED, QUALITY_POLICY_VERSION, draft.occurredAt());
		return new CreatedRevision(revisionId, revisionNo, transitionRunId);
	}

	/**
	 * 정기 수집(12-5 A 경로)의 멱등 생성. 002 공고 행 {@code FOR UPDATE} 아래에서 같은 (공고, 원천 차수, input_hash) 버전을
	 * <b>structure_version과 관계없이</b> 먼저 찾고(여럿이면 가장 큰 revision_no), 있으면 003·015를 새로 쓰지 않고 기존 버전을
	 * 돌려준다(재관측). 구조 버전만 바뀐 정기 수집은 새 003을 만들지 않으며 기존 버전은 옛 구조 그대로 둔다. 없을 때만
	 * {@link #createDraft}로 003 DRAFT + 015 seq=1을 만든다. 139는 만들지 않는다(최종화 때 기록).
	 *
	 * <p>같은 공고를 동시에 수집해도 002 잠금으로 직렬화되므로 UNIQUE 위반으로 페이지 트랜잭션 전체가 롤백되지 않는다.
	 * input_hash·structure_version의 계산 규칙은 이 메서드가 정하지 않는다(호출자 책임).</p>
	 */
	@Transactional(propagation = Propagation.REQUIRED)
	public DraftOutcome createDraftIfAbsent(DraftRevision draft) {
		Objects.requireNonNull(draft, "draft");
		lockOpportunity(draft.opportunityId());
		Optional<ExistingRevision> same = findSameObservation(draft.opportunityId(), draft.sourceNoticeOrder(),
			draft.inputHash());
		if (same.isPresent()) {
			return DraftOutcome.existing(same.get());
		}
		return DraftOutcome.created(createDraft(draft));
	}

	/**
	 * 명시적 재정규화(12-5 B 경로, 매핑 오류 수정)의 멱등 생성. 운영자가 대상 공고를 지정해 실행하는 경로이며 정기 수집에서 부르지
	 * 않는다. 같은 (공고, 원천 차수, input_hash)의 기존 버전이 있어야 하고(없으면 재정규화가 아니라 새 수집본이므로 거절), 같은
	 * structure_version 버전이 이미 있으면 그것을 돌려준다. 없으면 같은 input_hash·새 structure_version으로 새 003 DRAFT를 만든다
	 * (revision_no MAX+1, 기존 FINALIZED 행은 고치지 않음). 최종화 시 139는 {@code NOTICE_VERSION_CREATED}/{@code ADDED}다.
	 *
	 * <p>2026-11-04 현재 호출 경로(운영 실행 진입점) 없음.</p>
	 */
	@Transactional(propagation = Propagation.REQUIRED)
	public DraftOutcome createRenormalizedDraftIfAbsent(DraftRevision draft) {
		Objects.requireNonNull(draft, "draft");
		lockOpportunity(draft.opportunityId());
		if (findSameObservation(draft.opportunityId(), draft.sourceNoticeOrder(), draft.inputHash()).isEmpty()) {
			throw new IllegalArgumentException("재정규화할 같은 입력의 기존 버전이 없습니다: " + draft.opportunityId());
		}
		Optional<ExistingRevision> same = findSameInput(draft.opportunityId(), draft.sourceNoticeOrder(),
			draft.inputHash(), draft.structureVersion());
		if (same.isPresent()) {
			return DraftOutcome.existing(same.get());
		}
		return DraftOutcome.created(createDraft(draft));
	}

	/**
	 * 정기 수집에서 조건 조회까지 받은 입력의 생성·갱신(2026-11-04 사용자 결정, ERD 11-04 DRAFT 갱신 규칙).
	 * 002 공고 행 {@code FOR UPDATE} 아래에서:
	 * <ol>
	 *   <li>같은 (공고, 원천 차수, input_hash) 버전이 있으면 그대로 돌려준다(재관측, 어떤 행도 바꾸지 않음).</li>
	 *   <li>같은 공고·차수의 최신 버전이 DRAFT이고 목록 항목 해시·schema·structure_version이 같으면(조건 조회 결과만 다름)
	 *       그 DRAFT의 {@code input_components_json}·{@code input_hash}·{@code input_source_refs_json}을 한 문장으로 갱신하고,
	 *       저장값을 다시 읽어 Java 정규 JSON 해시와 input_hash가 같은지 같은 트랜잭션에서 확인한다. canonical·하위 행은 목록 원문이
	 *       같아 그대로다.</li>
	 *   <li>그 밖(최신이 FINALIZED, 목록 항목이 다름, 버전 없음)은 새 DRAFT를 만든다. FINALIZED·이전 버전 행은 고치지 않는다.</li>
	 * </ol>
	 * UNIQUE 충돌을 피하려고 기존 행을 덮어쓰거나 지우지 않는다(충돌이면 DB 오류로 호출자 트랜잭션이 롤백된다). 139는 만들지 않는다.
	 */
	@Transactional(propagation = Propagation.REQUIRED)
	public DraftOutcome createOrRefreshDraft(DraftRevision draft) {
		Objects.requireNonNull(draft, "draft");
		lockOpportunity(draft.opportunityId());
		Optional<ExistingRevision> same = findSameObservation(draft.opportunityId(), draft.sourceNoticeOrder(),
			draft.inputHash());
		if (same.isPresent()) {
			return DraftOutcome.existing(same.get());
		}
		List<LatestRevision> latest = jdbc.query("""
			SELECT id, revision_no, revision_status, schema_version, structure_version, input_hash,
			       input_components_json -> 'components' -> 'list_item' ->> 'content_sha256' AS list_item_sha256
			FROM opportunity_revision
			WHERE opportunity_id = :opportunityId AND source_notice_order IS NOT DISTINCT FROM :order
			ORDER BY revision_no DESC LIMIT 1
			""", new MapSqlParameterSource().addValue("opportunityId", draft.opportunityId())
			.addValue("order", draft.sourceNoticeOrder()),
			(rs, n) -> new LatestRevision(rs.getObject("id", UUID.class), rs.getLong("revision_no"),
				rs.getString("revision_status"), rs.getString("schema_version"), rs.getString("structure_version"),
				rs.getString("input_hash"), rs.getString("list_item_sha256")));
		DraftOutcome outcome = !latest.isEmpty() && latest.getFirst().refreshableBy(draft)
			? refresh(latest.getFirst(), draft) : DraftOutcome.created(createDraft(draft));
		recordCorrectionDraftIfPublished(draft, outcome);
		return outcome;
	}

	/**
	 * 정정 DRAFT 관측 이벤트(139 {@code NOTICE_CORRECTION_DRAFTED}, BE3 11-07): 이 DRAFT보다 앞선 공개(FINALIZED) 버전이 있는
	 * 공고일 때만, DRAFT를 새로 만들었거나 입력을 갱신한 같은 트랜잭션에서 basis 두 행을 남긴다. 최초 공고의 첫 DRAFT·재관측은 남기지 않는다.
	 * 같은 (DRAFT, input_hash)는 한 번만이다(기록기 UNIQUE).
	 */
	private void recordCorrectionDraftIfPublished(DraftRevision draft, DraftOutcome outcome) {
		if (!outcome.created() && !outcome.refreshed()) {
			return;
		}
		Boolean published = jdbc.queryForObject("""
			SELECT EXISTS (SELECT 1 FROM opportunity_revision
			               WHERE opportunity_id = :opportunityId AND revision_status = 'FINALIZED' AND revision_no < :no)
			""", new MapSqlParameterSource("opportunityId", draft.opportunityId()).addValue("no", outcome.revisionNo()),
			Boolean.class);
		if (Boolean.TRUE.equals(published)) {
			outbox.recordCorrectionDrafted(new NoticeOutboxWriter.CorrectionDrafted(draft.opportunityId(),
				outcome.revisionId(), outcome.revisionNo(), draft.inputHash(), draft.occurredAt()));
		}
	}

	private DraftOutcome refresh(LatestRevision current, DraftRevision draft) {
		int updated = jdbc.update("""
			UPDATE opportunity_revision
			SET input_components_json = CAST(:components AS jsonb), input_hash = :inputHash,
			    input_source_refs_json = CAST(:sourceRefs AS jsonb)
			WHERE id = :id AND revision_status = 'DRAFT' AND input_hash = :previousHash
			""", new MapSqlParameterSource().addValue("id", current.id())
			.addValue("components", jsonMapper.writeValueAsString(draft.inputComponents().toJson()))
			.addValue("inputHash", draft.inputHash())
			.addValue("sourceRefs", jsonMapper.writeValueAsString(draft.inputSourceRefs()))
			.addValue("previousHash", current.inputHash()));
		if (updated != 1) {
			throw new IllegalStateException("DRAFT 입력 갱신 대상이 바뀌었습니다: " + current.id());
		}
		String[] stored = jdbc.queryForObject(
			"SELECT input_components_json::text AS components, input_hash FROM opportunity_revision WHERE id = :id",
			new MapSqlParameterSource("id", current.id()),
			(rs, n) -> new String[] {rs.getString("components"), rs.getString("input_hash")});
		@SuppressWarnings("unchecked")
		Map<String, Object> components = jsonMapper.readValue(stored[0], Map.class);
		if (!NoticeCanonicalJson.sha256Hex(components).equals(stored[1])) {
			throw new IllegalStateException("저장한 input_components_json과 input_hash가 맞지 않습니다: " + current.id());
		}
		return DraftOutcome.refreshed(current.id(), current.revisionNo());
	}

	private record LatestRevision(UUID id, long revisionNo, String status, String schemaVersion,
								  String structureVersion, String inputHash, String listItemSha256) {

		boolean refreshableBy(DraftRevision draft) {
			return "DRAFT".equals(status) && draft.schemaVersion().equals(schemaVersion)
				&& draft.structureVersion().equals(structureVersion)
				&& Objects.equals(draft.inputComponents().listItem().contentSha256(), listItemSha256);
		}
	}

	private void lockOpportunity(UUID opportunityId) {
		List<UUID> locked = jdbc.queryForList("SELECT id FROM opportunity WHERE id = :id FOR UPDATE",
			new MapSqlParameterSource("id", opportunityId), UUID.class);
		if (locked.isEmpty()) {
			throw new IllegalArgumentException("공고가 없습니다: " + opportunityId);
		}
	}

	/**
	 * 정기 수집 재관측 기준: 같은 공고·차수·입력 해시의 기존 버전(구조 버전 무관, 가장 큰 revision_no).
	 */
	@Transactional(readOnly = true)
	public Optional<ExistingRevision> findSameObservation(UUID opportunityId, String sourceNoticeOrder, String inputHash) {
		return jdbc.query("""
			SELECT id, revision_no, revision_status FROM opportunity_revision
			WHERE opportunity_id = :opportunityId AND source_notice_order IS NOT DISTINCT FROM :order
			  AND input_hash = :inputHash
			ORDER BY revision_no DESC LIMIT 1
			""", new MapSqlParameterSource().addValue("opportunityId", opportunityId).addValue("order", sourceNoticeOrder)
			.addValue("inputHash", inputHash),
			(rs, n) -> new ExistingRevision(rs.getObject("id", UUID.class), rs.getLong("revision_no"),
				rs.getString("revision_status"))).stream().findFirst();
	}

	/**
	 * 같은 공고·차수·입력 해시·구조 버전의 기존 버전(UNIQUE NULLS NOT DISTINCT 기준). 재정규화 경로의 중복 판정에 쓴다.
	 */
	@Transactional(readOnly = true)
	public Optional<ExistingRevision> findSameInput(UUID opportunityId, String sourceNoticeOrder, String inputHash,
		String structureVersion) {
		return jdbc.query("""
			SELECT id, revision_no, revision_status FROM opportunity_revision
			WHERE opportunity_id = :opportunityId AND source_notice_order IS NOT DISTINCT FROM :order
			  AND input_hash = :inputHash AND structure_version = :structureVersion
			""", new MapSqlParameterSource().addValue("opportunityId", opportunityId).addValue("order", sourceNoticeOrder)
			.addValue("inputHash", inputHash).addValue("structureVersion", structureVersion),
			(rs, n) -> new ExistingRevision(rs.getObject("id", UUID.class), rs.getLong("revision_no"),
				rs.getString("revision_status"))).stream().findFirst();
	}

	/**
	 * 신규 DRAFT 입력. schema_version·input_hash는 {@code inputComponents}에서 나온다.
	 *
	 * @param sourceNoticeOrder 원천 차수(bidNtceOrd) 원문. 없으면 null
	 * @param inputSourceRefs   {@code input_source_refs_json} 원소(041 참조 형식)
	 */
	public record DraftRevision(UUID opportunityId, String sourceNoticeOrder, String unifiedNoticeNo,
								String businessDivisionName, String noticeTitle, Instant noticePublishedAt,
								NoticeInputComponents inputComponents, String structureVersion, String canonicalHash,
								Map<String, Object> canonicalPayload, List<Map<String, Object>> inputSourceRefs,
								QualityState initialQuality, Instant occurredAt) {

		public DraftRevision {
			Objects.requireNonNull(opportunityId, "opportunityId");
			requireText(noticeTitle, "noticeTitle");
			Objects.requireNonNull(inputComponents, "inputComponents");
			requireText(structureVersion, "structureVersion");
			requireText(canonicalHash, "canonicalHash");
			Objects.requireNonNull(canonicalPayload, "canonicalPayload");
			Objects.requireNonNull(initialQuality, "initialQuality");
			Objects.requireNonNull(occurredAt, "occurredAt");
			if (sourceNoticeOrder != null && sourceNoticeOrder.isBlank()) {
				throw new IllegalArgumentException("sourceNoticeOrder는 null이거나 비어 있지 않아야 합니다.");
			}
			canonicalPayload = Map.copyOf(canonicalPayload);
			inputSourceRefs = inputSourceRefs == null ? List.of() : List.copyOf(inputSourceRefs);
		}

		/** 003 schema_version = input_components_json.schema. */
		public String schemaVersion() {
			return inputComponents.schema();
		}

		/** 003 input_hash = input_components_json의 정규 JSON SHA-256. */
		public String inputHash() {
			return inputComponents.inputHash();
		}

		private static void requireText(String value, String name) {
			if (value == null || value.isBlank()) {
				throw new IllegalArgumentException(name + "은(는) 비어 있을 수 없습니다.");
			}
		}
	}

	/**
	 * @param transitionRunId 015 seq=1 초기 전이 행 id. 139는 이 단계에서 만들지 않는다
	 */
	public record CreatedRevision(UUID revisionId, long revisionNo, UUID transitionRunId) {
	}

	public record ExistingRevision(UUID revisionId, long revisionNo, String revisionStatus) {
	}

	/**
	 * {@link #createDraftIfAbsent}·{@link #createRenormalizedDraftIfAbsent} 결과. 139 등록 여부는 담지 않는다
	 * (DRAFT 단계에는 139가 없고, 최종화 결과 {@link NoticeRevisionFinalizer.Finalized}가 담는다).
	 *
	 * @param created         새로 만들었으면 true. 같은 입력이 이미 있으면 false(003·015 추가 없음)
	 * @param transitionRunId 새로 만든 경우의 015 seq=1 행 id. 기존 버전이면 null
	 * @param refreshed       기존 DRAFT의 입력 구성·input_hash·원천 위치를 갱신했으면 true({@link #createOrRefreshDraft})
	 */
	public record DraftOutcome(boolean created, UUID revisionId, long revisionNo, String revisionStatus,
							   UUID transitionRunId, boolean refreshed) {

		static DraftOutcome created(CreatedRevision revision) {
			return new DraftOutcome(true, revision.revisionId(), revision.revisionNo(), "DRAFT",
				revision.transitionRunId(), false);
		}

		static DraftOutcome existing(ExistingRevision revision) {
			return new DraftOutcome(false, revision.revisionId(), revision.revisionNo(), revision.revisionStatus(), null,
				false);
		}

		static DraftOutcome refreshed(UUID revisionId, long revisionNo) {
			return new DraftOutcome(false, revisionId, revisionNo, "DRAFT", null, true);
		}
	}
}
