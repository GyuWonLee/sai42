package a509.sai42.notice.outbox;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.outbox.ReanalysisRequest;
import a509.sai42.common.outbox.ReanalysisRequest.ChangedResource;
import a509.sai42.common.outbox.ReanalysisRequest.SourceVersions;
import tools.jackson.databind.json.JsonMapper;

/**
 * 공고 버전 생성 재분석 요청 기록(ERD 139 {@code notice_outbox_events}, API 10.1·10.3·10.5, service-rules BE2 9절).
 *
 * <ul>
 *   <li>신규 공고 버전(003)의 <b>DRAFT→FINALIZED 전이와 같은 트랜잭션</b>에서 {@code PUBLIC_ONLY}·{@code COMPANY_SHARED} 두 행을
 *       만든다(BE3 회신 2026-11-04: ERD 139 "버전 커밋"은 FINALIZED 커밋. DRAFT 생성 시에는 만들지 않는다. BE3 접수는 대상
 *       스냅샷을 FINALIZED 003으로만 받으므로 DRAFT 중 발송하면 원인 버전보다 오래된 대상으로 거절된다)
 *       (전달 방식 확정: 두 행 id는 서로 다른 dispatchRequestId, 같은 {@code source_notice_version_no} = 003 revision_no).
 *       트랜잭션 밖에서 부르면 거절한다(한 행만 남는 커밋 방지).</li>
 *   <li>같은 버전·같은 basis의 재요청은 UNIQUE({@code uqx_ntc_outbox_revision_basis})로 기존 행을 돌려준다(새 id 발급 없음).</li>
 *   <li>{@code payload_json}은 발송기가 BE3에 넘기는 10.1 요청 본문({@link ReanalysisRequest})과 같은 타입이다.
 *       trigger {@code NOTICE_VERSION_CREATED}, changeType {@code ADDED}(10.1 표), {@code companyId} 없음(공고 변경은 전 기업 대상),
 *       {@code sourceVersions.noticeVersionId/No} = 003 id/revision_no, {@code affectedNoticeIds} = [공고 id].</li>
 * </ul>
 *
 * <p><b>BE3 수용(2026-11-03)</b>: {@code changedResource.type}·{@code aggregate_type} = {@value #CHANGED_RESOURCE_TYPE},
 * {@code changedResource.id} = 003 id, {@code changedResource.version} = 003 revision_no. BE3는 접수 시 이 값으로 원인 버전의 소속을
 * 검증한다({@link ChangedNoticeResolver}). 10.5의 "문서 목록"은 10.1 본문 타입에 칸이 없어 넣지 않는다(BE3가 006 조회).
 * 정정 버전({@code NOTICE_CORRECTED}·{@code MODIFIED})은 정정 판정(동일 차수 input_hash) 합의 후 추가한다. 매핑 오류 수정으로
 * 같은 입력을 새 구조로 다시 정규화한 새 버전도 {@code NOTICE_VERSION_CREATED}/{@code ADDED}를 쓴다(BE3 회신 2026-11-04,
 * revision_no가 달라 UNIQUE와 충돌하지 않음).</p>
 *
 * <p>호출: {@code NoticeRevisionFinalizer.finalizeDraft}(003 FINALIZED 전이 + 139, 한 트랜잭션). 2026-11-04 현재 최종화 조건이
 * 미합의라 그 전이를 부르는 운영 경로는 없다.</p>
 */
@Component
public class NoticeOutboxWriter {

	public static final String EVENT_TYPE_VERSION_CREATED = "notice.version.created.v1";
	public static final String TRIGGER_VERSION_CREATED = "NOTICE_VERSION_CREATED";
	public static final String CHANGE_TYPE_ADDED = "ADDED";
	/** 10.1 changedResource.type의 공고 버전 값(BE3 수용 2026-11-03). id = 003 id, version = 003 revision_no. */
	public static final String CHANGED_RESOURCE_TYPE = "NOTICE_VERSION";

	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper jsonMapper;

	public NoticeOutboxWriter(NamedParameterJdbcTemplate jdbc, JsonMapper jsonMapper) {
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
	}

	/**
	 * 신규 공고 버전의 두 basis 행을 기록한다. 호출 트랜잭션(버전 커밋)에 참여하며, 트랜잭션이 없으면 예외다.
	 *
	 * @return basis별 행 id(= dispatchRequestId). 이미 있던 버전이면 기존 id와 {@code created = false}
	 */
	public Recorded recordVersionCreated(VersionCreated event) {
		Objects.requireNonNull(event, "event");
		if (!TransactionSynchronizationManager.isActualTransactionActive()) {
			throw new IllegalStateException("공고 outbox는 버전 커밋과 같은 트랜잭션에서 기록해야 합니다.");
		}
		Row publicOnly = upsert(event, DataBasis.PUBLIC_ONLY);
		Row companyShared = upsert(event, DataBasis.COMPANY_SHARED);
		return new Recorded(publicOnly.id(), companyShared.id(), publicOnly.created() && companyShared.created());
	}

	private Row upsert(VersionCreated event, DataBasis basis) {
		UUID id = IdGenerator.newId();
		ReanalysisRequest payload = new ReanalysisRequest(id, null, basis.name(), TRIGGER_VERSION_CREATED,
			CHANGE_TYPE_ADDED, new ChangedResource(CHANGED_RESOURCE_TYPE, event.revisionId().toString(),
			event.revisionNo()), new SourceVersions(null, event.revisionId(), event.revisionNo()),
			List.of(event.opportunityId()), event.occurredAt());
		MapSqlParameterSource params = new MapSqlParameterSource().addValue("id", id)
			.addValue("eventType", EVENT_TYPE_VERSION_CREATED).addValue("aggregateType", CHANGED_RESOURCE_TYPE)
			.addValue("aggregateId", event.revisionId()).addValue("opportunityId", event.opportunityId())
			.addValue("dataBasis", basis.name()).addValue("trigger", TRIGGER_VERSION_CREATED)
			.addValue("changeType", CHANGE_TYPE_ADDED).addValue("versionNo", event.revisionNo())
			.addValue("payload", jsonMapper.writeValueAsString(payload))
			.addValue("occurredAt", Timestamp.from(event.occurredAt()));
		List<UUID> inserted = jdbc.queryForList("""
			INSERT INTO notice_outbox_events (id, producer, event_type, aggregate_type, aggregate_id, opportunity_id,
			    company_id, data_basis, requested_by_user_id, trigger_type, change_type, source_notice_version_no,
			    payload_json, occurred_at)
			VALUES (:id, 'BE2', :eventType, :aggregateType, :aggregateId, :opportunityId, NULL, :dataBasis, NULL,
			        :trigger, :changeType, :versionNo, CAST(:payload AS jsonb), :occurredAt)
			ON CONFLICT (opportunity_id, source_notice_version_no, event_type, data_basis)
			    WHERE trigger_type IN ('NOTICE_VERSION_CREATED', 'NOTICE_CORRECTED') AND company_id IS NULL
			    DO NOTHING
			RETURNING id
			""", params, UUID.class);
		if (!inserted.isEmpty()) {
			return new Row(inserted.getFirst(), true);
		}
		UUID existing = jdbc.queryForObject("""
			SELECT id FROM notice_outbox_events
			WHERE opportunity_id = :opportunityId AND source_notice_version_no = :versionNo
			  AND event_type = :eventType AND data_basis = :dataBasis
			  AND trigger_type IN ('NOTICE_VERSION_CREATED', 'NOTICE_CORRECTED') AND company_id IS NULL
			""", params, UUID.class);
		return new Row(existing, false);
	}

	private record Row(UUID id, boolean created) {
	}

	public static final String EVENT_TYPE_CORRECTION_DRAFTED = "notice.correction.drafted.v1";
	public static final String TRIGGER_CORRECTION_DRAFTED = "NOTICE_CORRECTION_DRAFTED";
	public static final String CHANGE_TYPE_MODIFIED_DRAFT = "MODIFIED";

	/**
	 * 정정 DRAFT 관측 이벤트 두 basis 행(BE3 11-07 합의). 공개 버전이 있는 공고에 정정 DRAFT가 처음 생기거나 같은 DRAFT의
	 * 입력(input_hash)이 바뀔 때 DRAFT 기록과 같은 트랜잭션에서 부른다. 같은 (DRAFT, input_hash, basis)면 기존 행을 돌려준다.
	 * BE3는 작업을 만들지 않고 OBSERVED(작업 ID 없음)로 응답한다. 트랜잭션 밖이면 거절.
	 */
	public Recorded recordCorrectionDrafted(CorrectionDrafted event) {
		Objects.requireNonNull(event, "event");
		if (!TransactionSynchronizationManager.isActualTransactionActive()) {
			throw new IllegalStateException("공고 outbox는 DRAFT 기록과 같은 트랜잭션에서 기록해야 합니다.");
		}
		Row publicOnly = upsertCorrectionDrafted(event, DataBasis.PUBLIC_ONLY);
		Row companyShared = upsertCorrectionDrafted(event, DataBasis.COMPANY_SHARED);
		return new Recorded(publicOnly.id(), companyShared.id(), publicOnly.created() && companyShared.created());
	}

	private Row upsertCorrectionDrafted(CorrectionDrafted event, DataBasis basis) {
		UUID id = IdGenerator.newId();
		ReanalysisRequest payload = new ReanalysisRequest(id, null, basis.name(), TRIGGER_CORRECTION_DRAFTED,
			CHANGE_TYPE_MODIFIED_DRAFT, new ChangedResource(CHANGED_RESOURCE_TYPE, event.draftRevisionId().toString(),
			event.draftRevisionNo()), new SourceVersions(null, event.draftRevisionId(), event.draftRevisionNo()),
			List.of(event.opportunityId()), event.occurredAt());
		MapSqlParameterSource params = new MapSqlParameterSource().addValue("id", id)
			.addValue("eventType", EVENT_TYPE_CORRECTION_DRAFTED).addValue("aggregateType", CHANGED_RESOURCE_TYPE)
			.addValue("aggregateId", event.draftRevisionId()).addValue("opportunityId", event.opportunityId())
			.addValue("dataBasis", basis.name()).addValue("trigger", TRIGGER_CORRECTION_DRAFTED)
			.addValue("changeType", CHANGE_TYPE_MODIFIED_DRAFT).addValue("versionNo", event.draftRevisionNo())
			.addValue("inputHash", event.inputHash()).addValue("payload", jsonMapper.writeValueAsString(payload))
			.addValue("occurredAt", Timestamp.from(event.occurredAt()));
		List<UUID> inserted = jdbc.queryForList("""
			INSERT INTO notice_outbox_events (id, producer, event_type, aggregate_type, aggregate_id, opportunity_id,
			    company_id, data_basis, requested_by_user_id, trigger_type, change_type, source_notice_version_no,
			    source_input_hash, payload_json, occurred_at)
			VALUES (:id, 'BE2', :eventType, :aggregateType, :aggregateId, :opportunityId, NULL, :dataBasis, NULL,
			        :trigger, :changeType, :versionNo, :inputHash, CAST(:payload AS jsonb), :occurredAt)
			ON CONFLICT (aggregate_id, source_input_hash, data_basis)
			    WHERE trigger_type = 'NOTICE_CORRECTION_DRAFTED'
			    DO NOTHING
			RETURNING id
			""", params, UUID.class);
		if (!inserted.isEmpty()) {
			return new Row(inserted.getFirst(), true);
		}
		return new Row(jdbc.queryForObject("""
			SELECT id FROM notice_outbox_events
			WHERE aggregate_id = :aggregateId AND source_input_hash = :inputHash AND data_basis = :dataBasis
			  AND trigger_type = 'NOTICE_CORRECTION_DRAFTED'
			""", params, UUID.class), false);
	}

	/**
	 * @param opportunityId   002 공고 id(= affectedNoticeIds)
	 * @param draftRevisionId 정정 DRAFT 003(= changedResource.id, sourceVersions.noticeVersionId)
	 * @param draftRevisionNo DRAFT revision_no(= source_notice_version_no)
	 * @param inputHash       그때의 DRAFT input_hash(같은 DRAFT의 입력 변경 구분)
	 * @param occurredAt      DRAFT 생성·갱신 시각
	 */
	public record CorrectionDrafted(UUID opportunityId, UUID draftRevisionId, long draftRevisionNo, String inputHash,
									Instant occurredAt) {

		public CorrectionDrafted {
			Objects.requireNonNull(opportunityId, "opportunityId");
			Objects.requireNonNull(draftRevisionId, "draftRevisionId");
			Objects.requireNonNull(inputHash, "inputHash");
			Objects.requireNonNull(occurredAt, "occurredAt");
			if (draftRevisionNo <= 0) {
				throw new IllegalArgumentException("draftRevisionNo는 1 이상이어야 합니다.");
			}
		}
	}

	public static final String EVENT_TYPE_INPUT_CHANGED = "notice.analysis-input.changed.v1";
	public static final String TRIGGER_INPUT_CHANGED = "NOTICE_ANALYSIS_INPUT_CHANGED";

	/**
	 * 채택 변경 이벤트 두 basis 행(DB-03 2부 4.2, B4·B5). 같은 단위 버전·같은 pointerSeq·같은 basis면 기존 행.
	 * 부모 공고가 READY일 때만 호출한다(서비스). 트랜잭션 밖이면 거절.
	 */
	public Recorded recordAnalysisInputChanged(AnalysisInputChanged event) {
		Objects.requireNonNull(event, "event");
		if (!TransactionSynchronizationManager.isActualTransactionActive()) {
			throw new IllegalStateException("채택 변경 outbox는 채택 TX와 같은 트랜잭션에서 기록해야 합니다.");
		}
		Row publicOnly = upsertInputChanged(event, DataBasis.PUBLIC_ONLY);
		Row companyShared = upsertInputChanged(event, DataBasis.COMPANY_SHARED);
		return new Recorded(publicOnly.id(), companyShared.id(), publicOnly.created() && companyShared.created());
	}

	private Row upsertInputChanged(AnalysisInputChanged event, DataBasis basis) {
		UUID id = IdGenerator.newId();
		ReanalysisRequest payload = new ReanalysisRequest(id, null, basis.name(), TRIGGER_INPUT_CHANGED,
			"MODIFIED", new ChangedResource(CHANGED_RESOURCE_TYPE, event.unitRevisionId().toString(),
			event.unitRevisionNo()), new SourceVersions(null, event.unitRevisionId(), event.unitRevisionNo()),
			List.of(event.unitId()), event.occurredAt());
		MapSqlParameterSource params = new MapSqlParameterSource().addValue("id", id)
			.addValue("eventType", EVENT_TYPE_INPUT_CHANGED).addValue("aggregateType", CHANGED_RESOURCE_TYPE)
			.addValue("aggregateId", event.unitRevisionId()).addValue("opportunityId", event.unitId())
			.addValue("dataBasis", basis.name()).addValue("trigger", TRIGGER_INPUT_CHANGED)
			.addValue("versionNo", event.unitRevisionNo()).addValue("pointerSeq", event.pointerSeq())
			.addValue("payload", jsonMapper.writeValueAsString(payload))
			.addValue("occurredAt", Timestamp.from(event.occurredAt()));
		List<UUID> inserted = jdbc.queryForList("""
			INSERT INTO notice_outbox_events (id, producer, event_type, aggregate_type, aggregate_id, opportunity_id,
			    company_id, data_basis, requested_by_user_id, trigger_type, change_type, source_notice_version_no,
			    source_pointer_seq, payload_json, occurred_at)
			VALUES (:id, 'BE2', :eventType, :aggregateType, :aggregateId, :opportunityId, NULL, :dataBasis, NULL,
			        :trigger, 'MODIFIED', :versionNo, :pointerSeq, CAST(:payload AS jsonb), :occurredAt)
			ON CONFLICT (opportunity_id, source_notice_version_no, source_pointer_seq, data_basis)
			    WHERE trigger_type = 'NOTICE_ANALYSIS_INPUT_CHANGED' AND company_id IS NULL
			    DO NOTHING
			RETURNING id
			""", params, UUID.class);
		if (!inserted.isEmpty()) {
			return new Row(inserted.getFirst(), true);
		}
		return new Row(jdbc.queryForObject("""
			SELECT id FROM notice_outbox_events
			WHERE opportunity_id = :opportunityId AND source_notice_version_no = :versionNo
			  AND source_pointer_seq = :pointerSeq AND data_basis = :dataBasis
			  AND trigger_type = 'NOTICE_ANALYSIS_INPUT_CHANGED' AND company_id IS NULL
			""", params, UUID.class), false);
	}

	/**
	 * @param unitId         신청 단위 002
	 * @param unitRevisionId 단위 003(부모 공고 버전의 채택을 따름, B7)
	 * @param pointerSeq     새 pointerSeq
	 * @param occurredAt     채택 시각
	 */
	public record AnalysisInputChanged(UUID unitId, UUID unitRevisionId, long unitRevisionNo, long pointerSeq,
									   Instant occurredAt) {
	}

	public static final String EVENT_TYPE_VERSION_READY = "notice.version.ready.v1";
	public static final String TRIGGER_VERSION_READY = "NOTICE_VERSION_READY";
	public static final String CHANGE_TYPE_MODIFIED = "MODIFIED";

	/**
	 * READY 이벤트 두 basis 행(READY 3판). 같은 단위 버전·같은 전이 seq·같은 basis면 기존 행을 돌려준다.
	 * {@code requestedAt}은 READY 015 발생 시각으로 고정(재발송에도 그대로, R4). 트랜잭션 밖이면 거절.
	 */
	public Recorded recordVersionReady(VersionReady event) {
		Objects.requireNonNull(event, "event");
		if (!TransactionSynchronizationManager.isActualTransactionActive()) {
			throw new IllegalStateException("READY outbox는 품질 전이와 같은 트랜잭션에서 기록해야 합니다.");
		}
		Row publicOnly = upsertReady(event, DataBasis.PUBLIC_ONLY);
		Row companyShared = upsertReady(event, DataBasis.COMPANY_SHARED);
		return new Recorded(publicOnly.id(), companyShared.id(), publicOnly.created() && companyShared.created());
	}

	private Row upsertReady(VersionReady event, DataBasis basis) {
		UUID id = IdGenerator.newId();
		ReanalysisRequest payload = new ReanalysisRequest(id, null, basis.name(), TRIGGER_VERSION_READY,
			CHANGE_TYPE_MODIFIED, new ChangedResource(CHANGED_RESOURCE_TYPE, event.unitRevisionId().toString(),
			event.unitRevisionNo()), new SourceVersions(null, event.unitRevisionId(), event.unitRevisionNo()),
			List.of(event.unitId()), event.occurredAt(),
			new ReanalysisRequest.Ready(event.transitionId(), new ReanalysisRequest.Transition(event.transitionId(),
				event.transitionSeq(), event.parentRevisionId()), new ReanalysisRequest.Bundle(event.bundleId(),
				event.pointerSeq())));
		MapSqlParameterSource params = new MapSqlParameterSource().addValue("id", id)
			.addValue("eventType", EVENT_TYPE_VERSION_READY).addValue("aggregateType", CHANGED_RESOURCE_TYPE)
			.addValue("aggregateId", event.unitRevisionId()).addValue("opportunityId", event.unitId())
			.addValue("dataBasis", basis.name()).addValue("trigger", TRIGGER_VERSION_READY)
			.addValue("changeType", CHANGE_TYPE_MODIFIED).addValue("versionNo", event.unitRevisionNo())
			.addValue("transitionId", event.transitionId()).addValue("transitionSeq", event.transitionSeq())
			.addValue("payload", jsonMapper.writeValueAsString(payload))
			.addValue("occurredAt", Timestamp.from(event.occurredAt()));
		List<UUID> inserted = jdbc.queryForList("""
			INSERT INTO notice_outbox_events (id, producer, event_type, aggregate_type, aggregate_id, opportunity_id,
			    company_id, data_basis, requested_by_user_id, trigger_type, change_type, source_notice_version_no,
			    source_transition_id, source_transition_seq, payload_json, occurred_at)
			VALUES (:id, 'BE2', :eventType, :aggregateType, :aggregateId, :opportunityId, NULL, :dataBasis, NULL,
			        :trigger, :changeType, :versionNo, :transitionId, :transitionSeq, CAST(:payload AS jsonb), :occurredAt)
			ON CONFLICT (opportunity_id, source_notice_version_no, source_transition_seq, data_basis)
			    WHERE trigger_type = 'NOTICE_VERSION_READY' AND company_id IS NULL
			    DO NOTHING
			RETURNING id
			""", params, UUID.class);
		if (!inserted.isEmpty()) {
			return new Row(inserted.getFirst(), true);
		}
		return new Row(jdbc.queryForObject("""
			SELECT id FROM notice_outbox_events
			WHERE opportunity_id = :opportunityId AND source_notice_version_no = :versionNo
			  AND source_transition_seq = :transitionSeq AND data_basis = :dataBasis
			  AND trigger_type = 'NOTICE_VERSION_READY' AND company_id IS NULL
			""", params, UUID.class), false);
	}

	/**
	 * @param unitId           신청 단위 002(= opportunity_id, affectedNoticeIds)
	 * @param unitRevisionId   단위 003(= changedResource.id, sourceVersions.noticeVersionId)
	 * @param parentRevisionId 부모 공고 003(READY 전이가 기록된 버전)
	 * @param transitionId     READY 015 id(= eventId)
	 * @param transitionSeq    부모 READY 전이 seq
	 * @param bundleId         그때의 채택 묶음(S0)
	 * @param pointerSeq       그때의 pointerSeq
	 * @param occurredAt       READY 015 발생 시각(= requestedAt, 139 occurred_at)
	 */
	public record VersionReady(UUID unitId, UUID unitRevisionId, long unitRevisionNo, UUID parentRevisionId,
							   UUID transitionId, long transitionSeq, UUID bundleId, long pointerSeq, Instant occurredAt) {
	}

	/**
	 * @param opportunityId 002 공고 id
	 * @param revisionId    003 버전 id(= changedResource.id, sourceVersions.noticeVersionId)
	 * @param revisionNo    003 revision_no(= source_notice_version_no, sourceVersions.noticeVersionNo)
	 * @param occurredAt    버전 최종화 시각(003 finalized_at, 이벤트 봉투 occurredAt, 요청 requestedAt)
	 */
	public record VersionCreated(UUID opportunityId, UUID revisionId, long revisionNo, Instant occurredAt) {

		public VersionCreated {
			Objects.requireNonNull(opportunityId, "opportunityId");
			Objects.requireNonNull(revisionId, "revisionId");
			Objects.requireNonNull(occurredAt, "occurredAt");
			if (revisionNo <= 0) {
				throw new IllegalArgumentException("revisionNo는 1 이상이어야 합니다.");
			}
		}
	}

	/**
	 * @param created 두 행을 이번에 새로 만들었으면 true. 하나라도 기존 행이면 false(기존 id 반환)
	 */
	public record Recorded(UUID publicOnlyDispatchId, UUID companySharedDispatchId, boolean created) {

		/** 두 basis 행이 모두 있으면 true — 이 버전(최종화된 버전)의 required outbox 등록 여부. */
		public boolean registered() {
			return publicOnlyDispatchId != null && companySharedDispatchId != null;
		}
	}
}
