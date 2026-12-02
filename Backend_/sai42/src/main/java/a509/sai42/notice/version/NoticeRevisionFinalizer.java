package a509.sai42.notice.version;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import a509.sai42.notice.classification.NoticeClassificationWriter;
import a509.sai42.notice.outbox.NoticeOutboxWriter;
import a509.sai42.notice.preparation.PreparationRevisionSync;

/**
 * 공고 버전 DRAFT→FINALIZED 전이와 139 두 basis 행 기록을 <b>한 트랜잭션</b>으로 묶는 전이 단위(BE3 회신 2026-11-04:
 * ERD 139 "버전 커밋과 같은 TX"는 FINALIZED 커밋으로 읽음). 호출자 트랜잭션에 참여한다(REQUIRED).
 *
 * <ul>
 *   <li>잠금 순서는 003 생성과 같다: 002 공고 행 {@code FOR UPDATE} → 003 행 {@code FOR UPDATE}.</li>
 *   <li>DRAFT면 {@code revision_status = FINALIZED}·{@code finalized_at}을 쓰고 같은 트랜잭션에서
 *       {@link NoticeOutboxWriter#recordVersionCreated}(trigger NOTICE_VERSION_CREATED, changeType ADDED,
 *       occurredAt = finalized_at)로 두 행을 만든다. 둘 중 하나라도 실패하면 FINALIZED도 남지 않는다.</li>
 *   <li>이미 FINALIZED면(재시도) 상태·finalized_at을 바꾸지 않고, 저장된 finalized_at으로 139를 다시 요청해 UNIQUE로 기존 두 행을
 *       돌려받는다(새 id·payload 변경 없음).</li>
 * </ul>
 *
 * <p><b>신청 단위 A안(2026-11-05, BE3 조건부 확정)</b>: 부모 FINALIZED와 같은 트랜잭션에서 {@link ApplicationUnitWriter}로 단위 002·단위
 * 003·004를 만들고, 139 {@code NOTICE_VERSION_CREATED}는 <b>단위 003 기준으로만</b> 등록한다(BE3 101·135는 APPLICATION_UNIT 003만 받음).
 * 부모 003 기준 행은 만들지 않는다. 재시도는 단위·139 모두 멱등이다.</p>
 *
 * <p><b>최종화 조건은 판정하지 않는다.</b> 필수 입력 구성 요소 확보·품질 조건 등 FINALIZED 조건은 미합의(2026-11-04)라 이 클래스는
 * 전이와 139 기록의 원자성만 맡는다. 조건 없이 운영 경로에서 불리지 않도록 클래스와 메서드를 패키지 내부로 두며, 2026-11-04 현재
 * 호출자는 없다(테스트 제외). 조건이 합의되면 그 판정을 가진 서비스가 같은 패키지에서 이 전이를 부른다.</p>
 */
@Component
class NoticeRevisionFinalizer {

	private final NamedParameterJdbcTemplate jdbc;
	private final ApplicationUnitWriter units;
	private final PreparationRevisionSync preparations;
	private final NoticeClassificationWriter classifications;

	NoticeRevisionFinalizer(NamedParameterJdbcTemplate jdbc, ApplicationUnitWriter units,
		PreparationRevisionSync preparations, NoticeClassificationWriter classifications) {
		this.jdbc = jdbc;
		this.units = units;
		this.preparations = preparations;
		this.classifications = classifications;
	}

	@Transactional(propagation = Propagation.REQUIRED)
	Finalized finalizeDraft(UUID revisionId, Instant finalizedAt) {
		Objects.requireNonNull(revisionId, "revisionId");
		Objects.requireNonNull(finalizedAt, "finalizedAt");
		// 프록시 우회 호출(같은 객체 내부 호출 등)에서 FINALIZED만 자동 커밋되고 139가 빠지는 일이 없도록 먼저 확인한다
		// (프록시를 거치면 REQUIRED가 트랜잭션을 열거나 호출자 트랜잭션에 참여하므로 이 검사를 통과한다)
		if (!TransactionSynchronizationManager.isActualTransactionActive()) {
			throw new IllegalStateException("공고 버전 최종화는 139 기록과 같은 트랜잭션에서 해야 합니다.");
		}
		List<UUID> owner = jdbc.queryForList("SELECT opportunity_id FROM opportunity_revision WHERE id = :id",
			new MapSqlParameterSource("id", revisionId), UUID.class);
		if (owner.isEmpty()) {
			throw new IllegalArgumentException("공고 버전이 없습니다: " + revisionId);
		}
		UUID opportunityId = owner.getFirst();
		jdbc.queryForList("SELECT id FROM opportunity WHERE id = :id FOR UPDATE",
			new MapSqlParameterSource("id", opportunityId), UUID.class);
		Locked locked = jdbc.queryForObject("""
			SELECT revision_no, revision_status, finalized_at FROM opportunity_revision WHERE id = :id FOR UPDATE
			""", new MapSqlParameterSource("id", revisionId), (rs, n) -> new Locked(rs.getLong("revision_no"),
			rs.getString("revision_status"), rs.getTimestamp("finalized_at")));
		boolean alreadyFinalized = "FINALIZED".equals(locked.status());
		Instant effectiveAt = finalizedAt;
		if (alreadyFinalized) {
			effectiveAt = locked.finalizedAt().toInstant();
		} else {
			int updated = jdbc.update("""
				UPDATE opportunity_revision SET revision_status = 'FINALIZED', finalized_at = :at
				WHERE id = :id AND revision_status = 'DRAFT'
				""", new MapSqlParameterSource().addValue("id", revisionId).addValue("at", Timestamp.from(finalizedAt)));
			if (updated != 1) {
				throw new IllegalStateException("DRAFT 공고 버전만 최종화할 수 있습니다: " + revisionId);
			}
		}
		List<ApplicationUnitWriter.Unit> created = units.ensureUnits(revisionId, true);
		// 공고 범위·TECH 분류(NTC-002 v1): 공고 버전과 단위 버전마다 한 행(이미 있으면 그대로, 같은 TX)
		classifications.classify(revisionId);
		created.forEach(unit -> classifications.classify(unit.revisionId()));
		if (!alreadyFinalized) {
			// 공고 정정(15.6): 이 공고·신청 단위를 준비 중인 체크리스트를 새 버전으로 맞춘다(같은 TX)
			List<UUID> targets = new ArrayList<>(List.of(opportunityId));
			created.forEach(unit -> targets.add(unit.unitId()));
			preparations.syncActive(targets, effectiveAt);
		}
		return new Finalized(revisionId, locked.revisionNo(), effectiveAt, alreadyFinalized, created);
	}

	private record Locked(long revisionNo, String status, Timestamp finalizedAt) {
	}

	/**
	 * @param alreadyFinalized 이미 FINALIZED였으면 true(상태·단위·139 변경 없음)
	 * @param units            이 버전의 신청 단위와 단위 버전, 단위 버전별 139 두 basis 행
	 */
	record Finalized(UUID revisionId, long revisionNo, Instant finalizedAt, boolean alreadyFinalized,
					 List<ApplicationUnitWriter.Unit> units) {

		/** 모든 단위 버전에 139 두 basis 행이 있으면 true — 이 공고 버전의 required outbox 등록 여부. */
		boolean outboxRegistered() {
			return !units.isEmpty() && units.stream().allMatch(u -> u.outbox() != null && u.outbox().registered());
		}
	}
}
