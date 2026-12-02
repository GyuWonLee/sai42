package a509.sai42.notice.version;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.entity.IdGenerator;

/**
 * 공고(ERD 002 opportunity) 등록·관측 갱신.
 *
 * <ul>
 *   <li>처음 보는 식별 키는 {@code record_status = ACTIVE}를 명시해 만든다(ERD 002: DB DEFAULT 없음, 정상 공고 최초 저장은 ACTIVE).
 *       {@code first_seen_at = last_seen_at = 관측 시각}.</li>
 *   <li>이미 있으면 {@code last_seen_at}만 더 늦은 관측 시각으로 올린다. 식별 키·종류·단위·공고번호·{@code record_status}는 바꾸지 않는다
 *       (ERD 002 식별 키 INSERT 후 변경 금지). 그래서 CANCELLED 공고를 다시 관측해도 ACTIVE로 되돌리지 않는다.</li>
 *   <li>조회에서 빠진 공고를 취소로 바꾸는 경로는 없다(ERD 002·API: SOURCE_MISSING 미도입, 조회 누락은 취소 아님).</li>
 *   <li>동시에 같은 키를 등록하면 UNIQUE {@code (source_system, source_record_key, source_unit_key)}와
 *       {@code ON CONFLICT}로 한 행만 남는다.</li>
 * </ul>
 *
 * <p><b>진입점 제한</b>: 공개 진입점은 {@link #register(CancellationJudgment, Instant)}뿐이고 {@link CancellationJudgment}는
 * {@link NoticeCancellationJudge}만 만들 수 있다. {@link CancellationJudgment.Kind#NORMAL}만 ACTIVE로 등록하고,
 * CANCELLED·UNDETERMINED는 DB를 건드리지 않고 {@link RegistrationOutcome.NotRegistered}로 돌려준다.
 * {@link #registerObservation(NoticeIdentity, Instant)}는 패키지 안(같은 공고 적재 트랜잭션의 후속 단계·테스트)에서만 쓴다.</p>
 *
 * <p>하지 않는 것(추가 계약 필요):
 * 최초 관측부터 취소 근거가 있는 공고의 CANCELLED 저장, 판정 보류 공고의 보류 기록,
 * ACTIVE→CANCELLED 전환(공통 {@code AnalysisInvalidator}로 BE3 동기 무효화와 같은 트랜잭션, 대상은 002 신청 단위 id),
 * 003 버전 생성(canonical·input_hash·015 seq=1 품질 전이 미정), 재확인 조회(inqryDiv=2).
 * 2026-11-03 현재 운영 코드에서 {@link #register}를 부르는 곳은 없다(수집기 연결 전).</p>
 *
 * <p>호출자 트랜잭션에 참여한다(REQUIRED). 003 버전 생성이 붙으면 같은 공고 적재 트랜잭션 안에서 부른다.</p>
 */
@Component
public class OpportunityRegistry {

	private final JdbcTemplate jdbcTemplate;

	public OpportunityRegistry(JdbcTemplate jdbcTemplate) {
		this.jdbcTemplate = jdbcTemplate;
	}

	/**
	 * 취소 판정이 끝난 관측을 등록한다. 정상 판정만 ACTIVE로 만들거나 관측 시각을 갱신한다.
	 *
	 * @return 등록했으면 {@link RegistrationOutcome.Registered}, 취소·보류라 등록하지 않았으면
	 *         {@link RegistrationOutcome.NotRegistered}(DB 변경 없음)
	 */
	@Transactional(propagation = Propagation.REQUIRED)
	public RegistrationOutcome register(CancellationJudgment judgment, Instant observedAt) {
		Objects.requireNonNull(judgment, "judgment");
		Objects.requireNonNull(observedAt, "observedAt");
		return switch (judgment) {
			case NormalJudgment normal ->
				new RegistrationOutcome.Registered(registerObservation(normal.notice().identity(), observedAt));
			case CancelledJudgment cancelled -> new RegistrationOutcome.NotRegistered(cancelled);
			case UndeterminedJudgment undetermined -> new RegistrationOutcome.NotRegistered(undetermined);
		};
	}

	@Transactional(propagation = Propagation.REQUIRED)
	Registration registerObservation(NoticeIdentity identity, Instant observedAt) {
		Objects.requireNonNull(identity, "identity");
		Objects.requireNonNull(observedAt, "observedAt");
		UUID newId = IdGenerator.newId();
		Timestamp seen = Timestamp.from(observedAt);
		// xmax = 0이면 이번 문장에서 INSERT된 행이다(PostgreSQL). 충돌이면 last_seen_at만 더 늦은 값으로 올린다.
		List<Registration> rows = jdbcTemplate.query("""
				INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
				                         opportunity_kind, unit_type, source_record_key, source_unit_key)
				VALUES (?, ?, ?, ?, ?, 'ACTIVE', ?, ?, ?, ?)
				ON CONFLICT (source_system, source_record_key, source_unit_key)
				DO UPDATE SET last_seen_at = GREATEST(opportunity.last_seen_at, EXCLUDED.last_seen_at)
				RETURNING id, (xmax = 0) AS created, record_status, opportunity_kind, unit_type, notice_no
				""",
				(rs, rowNum) -> new Registration(
						rs.getObject("id", UUID.class),
						rs.getBoolean("created"),
						rs.getString("record_status"),
						rs.getString("opportunity_kind"),
						rs.getString("unit_type"),
						rs.getString("notice_no")),
				newId, identity.sourceSystem(), identity.noticeNo(), seen, seen,
				identity.opportunityKind().name(), identity.unitType().name(),
				identity.sourceRecordKey(), identity.sourceUnitKey());
		Registration registration = rows.getFirst();
		if (!registration.created()) {
			verifyStoredAttributes(identity, registration);
		}
		return registration;
	}

	@Transactional(readOnly = true)
	public Optional<UUID> findId(NoticeIdentity identity) {
		Objects.requireNonNull(identity, "identity");
		return jdbcTemplate.query("""
				SELECT id FROM opportunity
				WHERE source_system = ? AND source_record_key = ? AND source_unit_key = ?
				""", (rs, rowNum) -> rs.getObject("id", UUID.class),
				identity.sourceSystem(), identity.sourceRecordKey(), identity.sourceUnitKey()).stream().findFirst();
	}

	/**
	 * 같은 식별 키인데 저장된 종류·단위·공고번호가 다르면 식별 규칙이 어긋난 것이다. 덮어쓰지 않고 거절한다
	 * (식별 키·종류·단위는 INSERT 후 변경 금지).
	 */
	private static void verifyStoredAttributes(NoticeIdentity identity, Registration stored) {
		if (!identity.opportunityKind().name().equals(stored.opportunityKind())
				|| !identity.unitType().name().equals(stored.unitType())
				|| !Objects.equals(identity.noticeNo(), stored.noticeNo())) {
			throw new IllegalStateException("같은 식별 키의 기존 공고와 종류·단위·공고번호가 다릅니다: " + stored.id());
		}
	}

	/**
	 * @param created      이번 호출로 새로 만들었는지
	 * @param recordStatus 저장된 record_status(ACTIVE·CANCELLED). 이 클래스는 바꾸지 않는다
	 */
	public record Registration(UUID id, boolean created, String recordStatus, String opportunityKind, String unitType,
							   String noticeNo) {
	}

	/** {@link #register} 결과. */
	public sealed interface RegistrationOutcome {

		/** 정상 판정이라 등록(생성 또는 관측 갱신)했다. */
		record Registered(Registration registration) implements RegistrationOutcome {
		}

		/**
		 * 취소 또는 판정 보류라 등록하지 않았다. DB 변경 없음.
		 *
		 * @param judgment 원래 판정(종류·원문 값·보류 사유)
		 */
		record NotRegistered(CancellationJudgment judgment) implements RegistrationOutcome {

			public NotRegistered {
				Objects.requireNonNull(judgment, "judgment");
				if (judgment.kind() == CancellationJudgment.Kind.NORMAL) {
					throw new IllegalArgumentException("정상 판정은 등록 대상이다.");
				}
			}

			public CancellationJudgment.Kind kind() {
				return judgment.kind();
			}
		}
	}
}
