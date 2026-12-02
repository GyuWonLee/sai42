package a509.sai42.notice.version;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 공식 취소 공고를 반영한다(<b>기본 꺼짐</b>). 수집 페이지 트랜잭션 안에서 취소 판정(CANCELLED) 공고마다 부른다.
 *
 * <ol>
 *   <li>공고(ANNOUNCEMENT, 식별 키 = 공고번호) 002를 {@code FOR UPDATE}. 없으면 아무것도 하지 않는다(최초 CANCELLED 저장은 범위 밖).
 *       이미 CANCELLED면 {@link #cancelAgain}(같은 사건이면 아무것도 안 함, 새 차수면 새 사건 + 잔여 단위만 무효화).</li>
 *   <li>그 공고의 <b>하위 신청 단위 전체</b>(어느 버전이든 부모 버전이 이 공고의 버전인 APPLICATION_UNIT)를 id 순으로 {@code FOR UPDATE}.</li>
 *   <li>공고와 ACTIVE 신청 단위를 CANCELLED로 바꾼다.</li>
 *   <li>신청 단위마다 BE3 무효화를 확정 호출값으로 부른다({@link NoticeInvalidationGateway.Invalidation#forCancelledUnit}).</li>
 * </ol>
 *
 * <p><b>사건 식별(BE3 11-05 확정)</b>: 원천 목록 항목 지문(041 항목 1건을 {@code [item]}으로 감싼 정규 JSON의 SHA-256,
 * {@link NoticeInputComponents#listItemSha256} — 정규화 규칙 변경은 계약 변경)은 <b>재시도 멱등 키</b>이고, 사건의 <b>의미 식별</b>은
 * 공고 + 공식 취소 공고 차수({@code source_notice_order})다. 전체 롤백 뒤 재시도는 새 사건 ID가 되지만 BE3에 커밋된 것이 없어 충돌하지
 * 않으며, 지문 UNIQUE가 이중 커밋을 막는다. 원장 재사용 분기는 방어용이다.</p>
 *
 * <p>모두 호출자의 같은 트랜잭션이다. 무효화가 하나라도 실패하면 예외가 그대로 올라가 취소 전환 전체가 롤백된다. 켜져 있는데 무효화
 * 구현이 없으면 취소하지 않고 예외로 막는다 — 무효화 없이 취소만 커밋하는 경로는 없다(BE3 합의 11-05).</p>
 *
 * <p>활성화 조건(BE3 11-05): 신청 단위 생성 경로, 전체 잠금·멱등 처리, BE3 함수·권한, 취소/무효화 원자성·경합 검증 완료. 그전까지
 * {@code sai42.notice.cancellation.enabled=false}이고, 수집은 취소 공고를 지금처럼 기록만 한다.</p>
 */
@Service
public class NoticeCancellationService {

	private static final Logger log = LoggerFactory.getLogger(NoticeCancellationService.class);

	private final NamedParameterJdbcTemplate jdbc;
	private final ObjectProvider<NoticeInvalidationGateway> gateways;
	private final boolean enabled;

	public NoticeCancellationService(NamedParameterJdbcTemplate jdbc, ObjectProvider<NoticeInvalidationGateway> gateways,
		@Value("${sai42.notice.cancellation.enabled:false}") boolean enabled) {
		this.jdbc = jdbc;
		this.gateways = gateways;
		this.enabled = enabled;
	}

	public boolean enabled() {
		return enabled;
	}

	/**
	 * 취소 판정 공고가 ACTIVE로 저장돼 있는지(취소 반영이 꺼져 있을 때 수집 완료를 막는 "반영 안 된 취소"인지 판단용). 잠그지 않는다.
	 */
	public boolean isActiveRegistered(CancellationJudgment judgment) {
		Objects.requireNonNull(judgment, "judgment");
		NoticeIdentity identity = judgment.notice().identity();
		return Boolean.TRUE.equals(jdbc.queryForObject("""
			SELECT EXISTS (SELECT 1 FROM opportunity
			               WHERE source_system = :system AND source_record_key = :recordKey AND source_unit_key = ''
			                 AND unit_type = 'ANNOUNCEMENT' AND record_status = 'ACTIVE')
			""", new MapSqlParameterSource().addValue("system", identity.sourceSystem())
			.addValue("recordKey", identity.sourceRecordKey()), Boolean.class));
	}

	/**
	 * @param judgment   취소 판정(CANCELLED)이어야 한다
	 * @param observedAt 취소 공고 관측 시각(새 사건이면 최초 발생 시각 = 무효화 occurred_at)
	 * @param source     취소 항목 원천(041 호출·응답 안 위치·목록 항목 지문) — 사건 식별에 쓴다
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public Outcome cancel(CancellationJudgment judgment, Instant observedAt, Source source) {
		Objects.requireNonNull(judgment, "judgment");
		Objects.requireNonNull(observedAt, "observedAt");
		Objects.requireNonNull(source, "source");
		if (judgment.kind() != CancellationJudgment.Kind.CANCELLED) {
			throw new IllegalArgumentException("취소 판정이 아닙니다: " + judgment.kind());
		}
		if (!enabled) {
			return Outcome.disabled();
		}
		NoticeInvalidationGateway gateway = gateways.getIfAvailable();
		if (gateway == null) {
			throw new IllegalStateException("공고 취소가 켜져 있지만 BE3 무효화 연결이 없습니다. 취소만 커밋하지 않습니다.");
		}
		NoticeIdentity identity = judgment.notice().identity();
		MapSqlParameterSource key = new MapSqlParameterSource().addValue("system", identity.sourceSystem())
			.addValue("recordKey", identity.sourceRecordKey());
		Optional<Locked> announcement = jdbc.query("""
			SELECT id, record_status FROM opportunity
			WHERE source_system = :system AND source_record_key = :recordKey AND source_unit_key = ''
			  AND unit_type = 'ANNOUNCEMENT'
			FOR UPDATE
			""", key, (rs, i) -> new Locked(rs.getObject("id", UUID.class), rs.getString("record_status"))).stream()
			.findFirst();
		if (announcement.isEmpty()) {
			return Outcome.of(Status.NOT_REGISTERED, null, null, List.of());
		}
		if ("CANCELLED".equals(announcement.get().recordStatus())) {
			return cancelAgain(announcement.get().id(), judgment, observedAt, source, gateway);
		}
		UUID noticeId = announcement.get().id();
		Event event = recordEvent(noticeId, judgment, observedAt, source);
		List<UUID> units = lockUnits(noticeId).stream().map(Unit::id).toList();
		Timestamp seen = Timestamp.from(observedAt);
		jdbc.update("""
			UPDATE opportunity SET record_status = 'CANCELLED', last_seen_at = GREATEST(last_seen_at, :seen)
			WHERE id = :notice
			""", new MapSqlParameterSource("notice", noticeId).addValue("seen", seen));
		if (!units.isEmpty()) {
			jdbc.update("""
				UPDATE opportunity SET record_status = 'CANCELLED', last_seen_at = GREATEST(last_seen_at, :seen)
				WHERE id IN (:units) AND record_status = 'ACTIVE'
				""", new MapSqlParameterSource("units", units).addValue("seen", seen));
		}
		int invalidated = 0;
		for (UUID unit : units) {
			UUID invalidationId = targetInvalidationId(event.id(), unit);
			invalidated += gateway.invalidate(
				NoticeInvalidationGateway.Invalidation.forCancelledUnit(invalidationId, unit, event.firstOccurredAt()));
		}
		log.info("공고 취소 반영 noticeId={} noticeNo={} 사건={} 신청 단위 {}건, 무효화된 분석 {}건", noticeId, identity.noticeNo(),
			event.id(), units.size(), invalidated);
		return Outcome.of(Status.CANCELLED, noticeId, event.id(), units);
	}

	/**
	 * 이미 취소된 공고에 취소 항목이 다시 왔을 때(BE3 11-05 확정). 사건의 의미 식별은 공고 + 공식 취소 공고 차수다.
	 * <ul>
	 *   <li>같은 지문의 사건이 있으면 재시도·재관측 → 아무것도 하지 않음({@link Status#ALREADY_CANCELLED}).</li>
	 *   <li>차수가 있고 같은 차수의 사건이 있으면 같은 취소의 재관측(취소와 무관한 필드만 바뀌어 지문이 다름) → 아무것도 하지 않음.</li>
	 *   <li>차수가 새롭거나 없으면 새 사건을 원장에 기록하고, 무효화 대상은 <b>잔여 단위</b>로 한정한다: 하위 단위를 잠근 뒤
	 *       아직 ACTIVE이거나 BE3 무효화 대상(게시 결과가 살아 있음)이 남은 단위만. 그 단위만 CANCELLED 전환·새 무효화 ID·
	 *       같은 TX 무효화. 잔여가 없으면 사건만 남고 대상 행·BE3 호출이 없다({@link Status#RECORDED_AGAIN}).</li>
	 * </ul>
	 */
	private Outcome cancelAgain(UUID noticeId, CancellationJudgment judgment, Instant observedAt, Source source,
		NoticeInvalidationGateway gateway) {
		String order = judgment.notice().sourceNoticeOrder();
		Optional<UUID> sameEvent = jdbc.queryForList("""
			SELECT id FROM notice_cancellation_events
			WHERE opportunity_id = :notice
			  AND (source_item_sha256 = :sha OR (CAST(:order AS text) IS NOT NULL AND source_notice_order = :order))
			ORDER BY first_occurred_at, id LIMIT 1
			""", new MapSqlParameterSource("notice", noticeId).addValue("sha", source.itemSha256())
			.addValue("order", order), UUID.class).stream().findFirst();
		if (sameEvent.isPresent()) {
			return Outcome.of(Status.ALREADY_CANCELLED, noticeId, sameEvent.get(), List.of());
		}
		Event event = recordEvent(noticeId, judgment, observedAt, source);
		List<UUID> residual = lockUnits(noticeId).stream()
			.filter(unit -> "ACTIVE".equals(unit.recordStatus()) || gateway.hasInvalidationTargets(unit.id()))
			.map(Unit::id).toList();
		if (!residual.isEmpty()) {
			jdbc.update("""
				UPDATE opportunity SET record_status = 'CANCELLED', last_seen_at = GREATEST(last_seen_at, :seen)
				WHERE id IN (:units) AND record_status = 'ACTIVE'
				""", new MapSqlParameterSource("units", residual).addValue("seen", Timestamp.from(observedAt)));
		}
		int invalidated = 0;
		for (UUID unit : residual) {
			invalidated += gateway.invalidate(NoticeInvalidationGateway.Invalidation.forCancelledUnit(
				targetInvalidationId(event.id(), unit), unit, event.firstOccurredAt()));
		}
		log.info("취소된 공고의 새 취소 사건 기록 noticeId={} 사건={} 차수={} 잔여 단위 {}건, 무효화된 분석 {}건", noticeId, event.id(),
			order, residual.size(), invalidated);
		return Outcome.of(Status.RECORDED_AGAIN, noticeId, event.id(), residual);
	}

	/** 공고의 하위 신청 단위 전체(어느 버전이든 부모 버전이 이 공고의 버전)를 id 순으로 잠근다. */
	private List<Unit> lockUnits(UUID noticeId) {
		return jdbc.query("""
			SELECT c.id, c.record_status FROM opportunity c
			WHERE c.unit_type = 'APPLICATION_UNIT'
			  AND EXISTS (SELECT 1 FROM opportunity_revision cr
			              JOIN opportunity_revision pr ON pr.id = cr.parent_opportunity_revision_id
			              WHERE cr.opportunity_id = c.id AND pr.opportunity_id = :notice)
			ORDER BY c.id
			FOR UPDATE OF c
			""", new MapSqlParameterSource("notice", noticeId),
			(rs, i) -> new Unit(rs.getObject("id", UUID.class), rs.getString("record_status")));
	}

	private record Unit(UUID id, String recordStatus) {
	}

	/** 사건 원장: 같은 공고 + 같은 원천 항목 지문이면 기존 사건(최초 ID·최초 발생 시각), 아니면 새 사건. */
	private Event recordEvent(UUID noticeId, CancellationJudgment judgment, Instant observedAt, Source source) {
		NoticeIdentity identity = judgment.notice().identity();
		jdbc.update("""
			INSERT INTO notice_cancellation_events (id, opportunity_id, source_system, notice_no, source_notice_order,
			    cancellation_basis, source_item_sha256, source_api_call_id, source_item_index, first_occurred_at)
			VALUES (:id, :notice, :system, :noticeNo, :order, :basis, :sha, :apiCall, :index, :occurred)
			ON CONFLICT (opportunity_id, source_item_sha256) DO NOTHING
			""", new MapSqlParameterSource().addValue("id", a509.sai42.common.entity.IdGenerator.newId())
			.addValue("notice", noticeId).addValue("system", identity.sourceSystem())
			.addValue("noticeNo", identity.noticeNo() == null ? identity.sourceRecordKey() : identity.noticeNo())
			.addValue("order", judgment.notice().sourceNoticeOrder())
			.addValue("basis", CANCELLATION_BASIS_PREFIX + judgment.observedKind())
			.addValue("sha", source.itemSha256()).addValue("apiCall", source.apiCallId())
			.addValue("index", source.itemIndex()).addValue("occurred", Timestamp.from(observedAt)));
		return jdbc.queryForObject("""
			SELECT id, first_occurred_at FROM notice_cancellation_events
			WHERE opportunity_id = :notice AND source_item_sha256 = :sha
			""", new MapSqlParameterSource("notice", noticeId).addValue("sha", source.itemSha256()),
			(rs, i) -> new Event(rs.getObject("id", UUID.class), rs.getTimestamp("first_occurred_at").toInstant()));
	}

	/** 사건 × 신청 단위의 무효화 ID. 처음이면 새로 발급해 원장에 고정, 있으면 그대로. */
	private UUID targetInvalidationId(UUID eventId, UUID unitId) {
		jdbc.update("""
			INSERT INTO notice_cancellation_targets (cancellation_event_id, application_unit_id, invalidation_id)
			VALUES (:event, :unit, :invalidation)
			ON CONFLICT (cancellation_event_id, application_unit_id) DO NOTHING
			""", new MapSqlParameterSource().addValue("event", eventId).addValue("unit", unitId)
			.addValue("invalidation", a509.sai42.common.entity.IdGenerator.newId()));
		return jdbc.queryForObject("""
			SELECT invalidation_id FROM notice_cancellation_targets
			WHERE cancellation_event_id = :event AND application_unit_id = :unit
			""", new MapSqlParameterSource().addValue("event", eventId).addValue("unit", unitId), UUID.class);
	}

	/** 공식 취소 근거 표기: 원천 필드 이름 = 관측 값(예: {@code ntceKindNm=취소공고}). */
	static final String CANCELLATION_BASIS_PREFIX = "ntceKindNm=";

	private record Locked(UUID id, String recordStatus) {
	}

	private record Event(UUID id, Instant firstOccurredAt) {
	}

	/**
	 * 취소 항목의 원천.
	 *
	 * @param apiCallId  취소 항목을 받은 목록 041 호출
	 * @param itemIndex  응답 items 안 위치
	 * @param itemSha256 목록 항목 원문 지문({@link NoticeInputComponents#listItemSha256}) — 같은 사건 판별 키
	 */
	public record Source(UUID apiCallId, int itemIndex, String itemSha256) {

		public Source {
			Objects.requireNonNull(apiCallId, "apiCallId");
			Objects.requireNonNull(itemSha256, "itemSha256");
		}
	}

	public enum Status {
		/** 꺼져 있어 아무것도 하지 않음 */
		DISABLED,
		/** 저장된 공고가 없음(최초 CANCELLED 저장은 범위 밖) */
		NOT_REGISTERED,
		/** 이미 취소됨 — 같은 사건(같은 지문 또는 같은 차수)의 재관측, 호출 없음 */
		ALREADY_CANCELLED,
		/** 이미 취소된 공고의 새 취소 사건(새 차수·차수 없음)을 기록하고 잔여 단위만 무효화(잔여 0이면 기록만) */
		RECORDED_AGAIN,
		/** 공고·신청 단위를 취소하고 무효화를 불렀음 */
		CANCELLED
	}

	/**
	 * @param noticeId 공고 id(없으면 null)
	 * @param eventId  취소 사건 원장 id(CANCELLED일 때만)
	 * @param unitIds  이번에 무효화를 부른 신청 단위
	 */
	public record Outcome(Status status, UUID noticeId, UUID eventId, List<UUID> unitIds) {

		public Outcome {
			unitIds = List.copyOf(unitIds);
		}

		static Outcome disabled() {
			return new Outcome(Status.DISABLED, null, null, List.of());
		}

		static Outcome of(Status status, UUID noticeId, UUID eventId, List<UUID> unitIds) {
			return new Outcome(status, noticeId, eventId, unitIds);
		}
	}
}
