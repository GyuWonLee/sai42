package a509.sai42.notice.version;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.integration.procurement.notice.dto.ServiceNoticeItem;
import a509.sai42.support.IntegrationTest;

/**
 * 공고 취소 반영(102, 기본 꺼짐)을 실제 002·003 행으로 검증한다. BE3 무효화 함수는 backend에 없으므로 가짜 Gateway를 쓴다.
 */
@IntegrationTest
class NoticeCancellationServiceTest {

	private static final ObjectMapper MAPPER = new ObjectMapper();
	private static final Instant T = Instant.parse("2026-11-05T01:00:00Z");
	private static final Instant OBSERVED = Instant.parse("2026-11-05T08:00:00Z");

	@Autowired
	NamedParameterJdbcTemplate namedJdbc;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	PlatformTransactionManager transactionManager;

	@Test
	void 꺼져_있으면_아무것도_바꾸지_않고_무효화도_부르지_않는다() {
		Fixture f = announcementWithUnits(2);
		Recording gateway = new Recording();

		NoticeCancellationService.Outcome outcome = cancel(service(false, gateway), f.noticeNo());

		assertThat(outcome.status()).isEqualTo(NoticeCancellationService.Status.DISABLED);
		assertThat(statuses(f)).containsOnly("ACTIVE");
		assertThat(gateway.calls).isEmpty();
	}

	@Test
	void 켜지면_공고와_하위_신청_단위_전체를_취소하고_단위마다_확정_호출값으로_무효화한다() {
		Fixture f = announcementWithUnits(2);
		Fixture other = announcementWithUnits(1);
		Recording gateway = new Recording();

		NoticeCancellationService.Outcome outcome = cancel(service(true, gateway), f.noticeNo());

		assertThat(outcome.status()).isEqualTo(NoticeCancellationService.Status.CANCELLED);
		assertThat(outcome.noticeId()).isEqualTo(f.noticeId());
		assertThat(outcome.unitIds()).containsExactlyInAnyOrderElementsOf(f.unitIds());
		assertThat(statuses(f)).containsOnly("CANCELLED");
		assertThat(statuses(other)).as("다른 공고는 그대로").containsOnly("ACTIVE");
		assertThat(gateway.calls).hasSize(2).allSatisfy(call -> {
			assertThat(call.reason()).isEqualTo("NOTICE_CANCELLED");
			assertThat(call.targetType()).isEqualTo("NOTICE");
			assertThat(call.companyId()).isNull();
			assertThat(call.producer()).isEqualTo("BE2");
			assertThat(call.dataBasis()).isNull();
			assertThat(call.occurredAt()).isEqualTo(OBSERVED);
		});
		assertThat(gateway.calls).extracting(NoticeInvalidationGateway.Invalidation::targetId)
			.containsExactlyInAnyOrderElementsOf(f.unitIds());
		// 원장: 사건 1건(근거·지문·최초 시각) + 단위마다 대상 1건, 무효화 ID는 원장 값 그대로 호출에 쓰였다
		Map<String, Object> event = jdbc.queryForMap("SELECT * FROM notice_cancellation_events WHERE id = ?",
			outcome.eventId());
		assertThat(event).containsEntry("opportunity_id", f.noticeId()).containsEntry("notice_no", f.noticeNo())
			.containsEntry("source_notice_order", "000").containsEntry("cancellation_basis", "ntceKindNm=취소공고")
			.containsEntry("source_item_sha256", sha(f.noticeNo()));
		assertThat(((Timestamp) event.get("first_occurred_at")).toInstant()).isEqualTo(OBSERVED);
		Map<UUID, UUID> targets = new LinkedHashMap<>();
		jdbc.query("SELECT application_unit_id, invalidation_id FROM notice_cancellation_targets WHERE cancellation_event_id = ?",
			rs -> {
				targets.put(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class));
			}, outcome.eventId());
		assertThat(targets.keySet()).containsExactlyInAnyOrderElementsOf(f.unitIds());
		assertThat(gateway.calls).allSatisfy(call ->
			assertThat(call.invalidationId()).isEqualTo(targets.get(call.targetId())));
		assertThat(new java.util.HashSet<>(targets.values())).as("단위마다 다른 무효화 ID").hasSize(2);
	}

	@Test
	void 같은_사건이_원장에_이미_있으면_최초_사건_ID_발생_시각_무효화_ID를_그대로_쓴다() {
		Fixture f = announcementWithUnits(1);
		UUID unit = f.unitIds().getFirst();
		// 같은 공고·같은 원천 항목 지문의 사건과 대상이 이미 원장에 있음(예: 이전 시도의 기록)
		UUID eventId = IdGenerator.newId();
		UUID invalidationId = IdGenerator.newId();
		Instant first = OBSERVED.minusSeconds(3600);
		jdbc.update("""
			INSERT INTO notice_cancellation_events (id, opportunity_id, source_system, notice_no, source_notice_order,
			    cancellation_basis, source_item_sha256, source_api_call_id, source_item_index, first_occurred_at)
			VALUES (?, ?, 'G2B', ?, '000', 'ntceKindNm=취소공고', ?, ?, 0, ?)
			""", eventId, f.noticeId(), f.noticeNo(), sha(f.noticeNo()), apiCall(), Timestamp.from(first));
		jdbc.update("""
			INSERT INTO notice_cancellation_targets (cancellation_event_id, application_unit_id, invalidation_id)
			VALUES (?, ?, ?)
			""", eventId, unit, invalidationId);
		Recording gateway = new Recording();

		NoticeCancellationService.Outcome outcome = cancel(service(true, gateway), f.noticeNo());

		assertThat(outcome.eventId()).isEqualTo(eventId);
		assertThat(gateway.calls).singleElement().satisfies(call -> {
			assertThat(call.invalidationId()).isEqualTo(invalidationId);
			assertThat(call.occurredAt()).as("최초 발생 시각").isEqualTo(first);
		});
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_cancellation_events WHERE opportunity_id = ?",
			Integer.class, f.noticeId())).isEqualTo(1);
	}

	@Test
	void 원장은_추가만_되고_수정_삭제는_거절된다() {
		Fixture f = announcementWithUnits(1);
		NoticeCancellationService.Outcome outcome = cancel(service(true, new Recording()), f.noticeNo());

		assertThatThrownBy(() -> jdbc.update("UPDATE notice_cancellation_events SET notice_no = 'X' WHERE id = ?",
			outcome.eventId())).hasMessageContaining("추가만");
		assertThatThrownBy(() -> jdbc.update("DELETE FROM notice_cancellation_targets WHERE cancellation_event_id = ?",
			outcome.eventId())).hasMessageContaining("추가만");
	}

	@Test
	void 무효화가_하나라도_실패하면_공고와_신청_단위_취소가_모두_롤백된다() {
		Fixture f = announcementWithUnits(2);
		Recording gateway = new Recording();
		gateway.failOnCall = 2;

		assertThatThrownBy(() -> cancel(service(true, gateway), f.noticeNo()))
			.isInstanceOf(IllegalStateException.class).hasMessageContaining("무효화 실패");

		assertThat(statuses(f)).containsOnly("ACTIVE");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_cancellation_events WHERE opportunity_id = ?",
			Integer.class, f.noticeId())).as("원장도 롤백").isZero();
	}

	@Test
	void 켜져_있는데_무효화_연결이_없으면_취소만_커밋하지_않는다() {
		Fixture f = announcementWithUnits(1);

		assertThatThrownBy(() -> cancel(service(true, null), f.noticeNo()))
			.isInstanceOf(IllegalStateException.class).hasMessageContaining("무효화 연결이 없습니다");

		assertThat(statuses(f)).containsOnly("ACTIVE");
	}

	@Test
	void 이미_취소됐거나_저장되지_않은_공고는_호출_없이_그대로_둔다() {
		Fixture f = announcementWithUnits(1);
		Recording gateway = new Recording();
		NoticeCancellationService service = service(true, gateway);
		cancel(service, f.noticeNo());
		gateway.calls.clear();

		assertThat(cancel(service, f.noticeNo()).status()).isEqualTo(NoticeCancellationService.Status.ALREADY_CANCELLED);
		assertThat(cancel(service, "R26NOTSTORED01").status())
			.isEqualTo(NoticeCancellationService.Status.NOT_REGISTERED);
		assertThat(gateway.calls).isEmpty();
	}

	@Test
	void 이미_취소된_공고에_같은_차수의_다른_지문이_오면_재관측이라_새_사건을_만들지_않는다() {
		Fixture f = announcementWithUnits(1);
		Recording gateway = new Recording();
		NoticeCancellationService service = service(true, gateway);
		NoticeCancellationService.Outcome first = cancel(service, f.noticeNo());
		gateway.calls.clear();

		// 취소와 무관한 필드만 바뀌어 지문이 다른 같은 차수(000) 취소 항목
		NoticeCancellationService.Outcome again = cancelAgain(service, f.noticeNo(), "000", "other-field-changed");

		assertThat(again.status()).isEqualTo(NoticeCancellationService.Status.ALREADY_CANCELLED);
		assertThat(again.eventId()).isEqualTo(first.eventId());
		assertThat(eventCount(f.noticeId())).isEqualTo(1);
		assertThat(gateway.calls).isEmpty();
	}

	@Test
	void 이미_취소된_공고에_새_차수가_오면_새_사건을_기록하고_잔여_단위만_새_무효화_ID로_무효화한다() {
		Fixture f = announcementWithUnits(2);
		Recording gateway = new Recording();
		NoticeCancellationService service = service(true, gateway);
		NoticeCancellationService.Outcome first = cancel(service, f.noticeNo());
		Map<UUID, UUID> firstIds = new LinkedHashMap<>();
		gateway.calls.forEach(c -> firstIds.put(c.targetId(), c.invalidationId()));
		gateway.calls.clear();
		// 잔여 1: 취소 뒤 경합으로 새로 생긴 ACTIVE 단위 / 잔여 2: 이미 CANCELLED지만 게시 결과가 살아 있는 단위
		UUID parent = jdbc.queryForObject("SELECT id FROM opportunity_revision WHERE opportunity_id = ?", UUID.class,
			f.noticeId());
		UUID lateUnit = opportunity(f.noticeNo() + "-late", "APPLICATION_UNIT", "9");
		revision(lateUnit, 1, "DRAFT", parent);
		UUID liveUnit = f.unitIds().get(1);
		gateway.liveTargets.add(liveUnit);

		NoticeCancellationService.Outcome again = cancelAgain(service, f.noticeNo(), "001", "order-001");

		assertThat(again.status()).isEqualTo(NoticeCancellationService.Status.RECORDED_AGAIN);
		assertThat(again.eventId()).isNotEqualTo(first.eventId());
		assertThat(eventCount(f.noticeId())).isEqualTo(2);
		assertThat(again.unitIds()).containsExactlyInAnyOrder(lateUnit, liveUnit);
		assertThat(jdbc.queryForObject("SELECT record_status FROM opportunity WHERE id = ?", String.class, lateUnit))
			.isEqualTo("CANCELLED");
		assertThat(gateway.calls).extracting(NoticeInvalidationGateway.Invalidation::targetId)
			.containsExactlyInAnyOrder(lateUnit, liveUnit);
		// 새 사건의 무효화 ID는 첫 사건의 같은 단위 ID와 다르다
		UUID liveAgainId = gateway.calls.stream().filter(c -> c.targetId().equals(liveUnit)).findFirst().orElseThrow()
			.invalidationId();
		assertThat(liveAgainId).isNotEqualTo(firstIds.get(liveUnit));
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_cancellation_targets WHERE cancellation_event_id = ?",
			Integer.class, again.eventId())).isEqualTo(2);
	}

	@Test
	void 이미_취소된_공고에_새_차수가_와도_잔여가_없으면_사건만_기록하고_호출하지_않는다() {
		Fixture f = announcementWithUnits(2);
		Recording gateway = new Recording();
		NoticeCancellationService service = service(true, gateway);
		cancel(service, f.noticeNo());
		gateway.calls.clear();

		NoticeCancellationService.Outcome again = cancelAgain(service, f.noticeNo(), "001", "order-001");

		assertThat(again.status()).isEqualTo(NoticeCancellationService.Status.RECORDED_AGAIN);
		assertThat(again.unitIds()).isEmpty();
		assertThat(eventCount(f.noticeId())).isEqualTo(2);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_cancellation_targets WHERE cancellation_event_id = ?",
			Integer.class, again.eventId())).isZero();
		assertThat(gateway.calls).isEmpty();
	}

	@Test
	void 신청_단위가_없는_공고도_취소되고_무효화는_부르지_않는다() {
		Fixture f = announcementWithUnits(0);
		Recording gateway = new Recording();

		NoticeCancellationService.Outcome outcome = cancel(service(true, gateway), f.noticeNo());

		assertThat(outcome.status()).isEqualTo(NoticeCancellationService.Status.CANCELLED);
		assertThat(statuses(f)).containsOnly("CANCELLED");
		assertThat(gateway.calls).isEmpty();
	}

	@Test
	void 취소_판정이_아니면_거절하고_트랜잭션_밖_호출도_거절한다() {
		Fixture f = announcementWithUnits(0);
		NoticeCancellationService service = service(true, new Recording());
		CancellationJudgment normal = NoticeCancellationJudge.judge(observed(f.noticeNo(), "등록공고"));

		assertThatThrownBy(() -> new TransactionTemplate(transactionManager)
			.executeWithoutResult(s -> service.cancel(normal, OBSERVED, source(f.noticeNo()))))
			.isInstanceOf(IllegalArgumentException.class);
	}

	// --- 준비 ---

	@Autowired
	a509.sai42.integration.support.ApiCallRecorder recorder;

	private NoticeCancellationService.Outcome cancel(NoticeCancellationService service, String noticeNo) {
		CancellationJudgment judgment = NoticeCancellationJudge.judge(observed(noticeNo, "취소공고"));
		assertThat(judgment.kind()).isEqualTo(CancellationJudgment.Kind.CANCELLED);
		NoticeCancellationService.Source source = source(noticeNo);
		return new TransactionTemplate(transactionManager).execute(s -> service.cancel(judgment, OBSERVED, source));
	}

	private NoticeCancellationService.Source source(String noticeNo) {
		return new NoticeCancellationService.Source(apiCall(), 0, sha(noticeNo));
	}

	/** 원장 FK용 041 행. */
	private UUID apiCall() {
		return recorder.start(new a509.sai42.integration.support.ApiCallRequest("G2B", "BidPublicInfoService",
			"getBidPblancListInfoServc", null, Map.of(), Map.of("test", "cancellation"), null));
	}

	/** 테스트용 목록 항목 지문(공고번호로 결정). */
	private static String sha(String noticeNo) {
		return NoticeCanonicalJson.sha256Hex(Map.of("cancel", noticeNo));
	}

	private NoticeCancellationService service(boolean enabled, NoticeInvalidationGateway gateway) {
		DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
		if (gateway != null) {
			factory.registerSingleton("gateway", gateway);
		}
		ObjectProvider<NoticeInvalidationGateway> provider = factory.getBeanProvider(NoticeInvalidationGateway.class);
		return new NoticeCancellationService(namedJdbc, provider, enabled);
	}

	/** 이미 취소된 공고에 차수·지문을 지정해 취소 항목을 다시 보낸다. */
	private NoticeCancellationService.Outcome cancelAgain(NoticeCancellationService service, String noticeNo, String order,
		String shaSeed) {
		CancellationJudgment judgment = NoticeCancellationJudge.judge(observed(noticeNo, "취소공고", order));
		NoticeCancellationService.Source source = new NoticeCancellationService.Source(apiCall(), 0,
			NoticeCanonicalJson.sha256Hex(Map.of("cancel", noticeNo, "seed", shaSeed)));
		return new TransactionTemplate(transactionManager).execute(s -> service.cancel(judgment, OBSERVED, source));
	}

	private int eventCount(UUID noticeId) {
		return jdbc.queryForObject("SELECT count(*) FROM notice_cancellation_events WHERE opportunity_id = ?",
			Integer.class, noticeId);
	}

	private static ObservedServiceNotice observed(String noticeNo, String kind) {
		return observed(noticeNo, kind, "000");
	}

	private static ObservedServiceNotice observed(String noticeNo, String kind, String order) {
		Map<String, Object> fields = new LinkedHashMap<>();
		fields.put("bidNtceNo", noticeNo);
		fields.put("bidNtceOrd", order);
		fields.put("bidNtceNm", "취소 테스트");
		fields.put("ntceKindNm", kind);
		return ObservedServiceNotice.from(MAPPER.convertValue(fields, ServiceNoticeItem.class));
	}

	private Fixture announcementWithUnits(int units) {
		String noticeNo = "C26" + UUID.randomUUID().toString().replace("-", "").substring(0, 10).toUpperCase();
		UUID noticeId = opportunity(noticeNo, "ANNOUNCEMENT", "");
		UUID parent = revision(noticeId, 1, "FINALIZED", null);
		List<UUID> unitIds = new ArrayList<>();
		for (int i = 0; i < units; i++) {
			UUID unit = opportunity(noticeNo + "-" + i, "APPLICATION_UNIT", String.valueOf(i + 1));
			// 첫 단위는 DRAFT 버전만 연결돼 있어도 하위 단위다(어느 버전이든 부모 연결)
			revision(unit, 1, i == 0 ? "DRAFT" : "FINALIZED", parent);
			unitIds.add(unit);
		}
		return new Fixture(noticeNo, noticeId, unitIds);
	}

	private UUID opportunity(String key, String unitType, String unitKey) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', ?, ?, ?)
			""", id, key, Timestamp.from(T), Timestamp.from(T), unitType,
			"ANNOUNCEMENT".equals(unitType) ? key : key.substring(0, key.indexOf('-')), unitKey);
		return id;
	}

	private UUID revision(UUID opportunityId, long revisionNo, String status, UUID parentRevisionId) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    notice_published_at, schema_version, structure_version, input_hash, canonical_hash, canonical_payload,
			    input_source_refs_json, input_components_json, quality_state_json, overall_status, current_transition_seq,
			    history_completeness, revision_status, finalized_at, parent_opportunity_revision_id)
			VALUES (?, ?, ?, '000', '취소 테스트', ?, 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', ?, ?, ?)
			""", id, opportunityId, revisionNo, Timestamp.from(T), "in-" + id, "cn-" + id, status,
			"FINALIZED".equals(status) ? Timestamp.from(T) : null, parentRevisionId);
		return id;
	}

	private List<String> statuses(Fixture f) {
		List<UUID> ids = new ArrayList<>(f.unitIds());
		ids.add(f.noticeId());
		return ids.stream().map(id -> jdbc.queryForObject("SELECT record_status FROM opportunity WHERE id = ?",
			String.class, id)).toList();
	}

	private record Fixture(String noticeNo, UUID noticeId, List<UUID> unitIds) {
	}

	/** 호출을 기록하는 가짜 Gateway. failOnCall번째 호출에서 실패한다(0이면 실패 없음). */
	private static final class Recording implements NoticeInvalidationGateway {

		final List<Invalidation> calls = new ArrayList<>();
		/** BE3 무효화 대상(게시 결과)이 아직 남아 있는 단위 */
		final java.util.Set<UUID> liveTargets = new java.util.HashSet<>();
		int failOnCall;

		@Override
		public int invalidate(Invalidation request) {
			calls.add(request);
			if (calls.size() == failOnCall) {
				throw new IllegalStateException("무효화 실패(테스트)");
			}
			return 1;
		}

		@Override
		public boolean hasInvalidationTargets(UUID unitId) {
			return liveTargets.contains(unitId);
		}
	}
}
