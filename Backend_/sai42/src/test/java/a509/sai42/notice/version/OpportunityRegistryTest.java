package a509.sai42.notice.version;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;

import a509.sai42.integration.procurement.notice.dto.ServiceNoticeItem;
import a509.sai42.support.IntegrationTest;

/**
 * 실제 마이그레이션(002 opportunity)에 대해 등록·관측 갱신 규칙과 공개 진입점(취소 판정 결과만 등록)을 검증한다.
 */
@IntegrationTest
class OpportunityRegistryTest {

	private static final Instant T1 = Instant.parse("2026-10-30T01:00:00Z");
	private static final Instant T2 = Instant.parse("2026-10-30T02:00:00Z");
	private static final ObjectMapper MAPPER = new ObjectMapper();

	@Autowired
	OpportunityRegistry registry;

	@Autowired
	JdbcTemplate jdbcTemplate;

	@Test
	void 처음_보는_공고는_ACTIVE와_관측_시각으로_만든다() {
		NoticeIdentity identity = identity();

		var registration = registry.registerObservation(identity, T1);

		assertThat(registration.created()).isTrue();
		Map<String, Object> row = row(registration.id());
		assertThat(row.get("record_status")).isEqualTo("ACTIVE");
		assertThat(row.get("source_unit_key")).isEqualTo("");
		assertThat(row.get("notice_no")).isEqualTo(identity.noticeNo());
		assertThat(((Timestamp) row.get("first_seen_at")).toInstant()).isEqualTo(T1);
		assertThat(((Timestamp) row.get("last_seen_at")).toInstant()).isEqualTo(T1);
	}

	@Test
	void 다시_관측하면_같은_행에서_last_seen_at만_늦은_값으로_올린다() {
		NoticeIdentity identity = identity();
		UUID id = registry.registerObservation(identity, T1).id();

		var later = registry.registerObservation(identity, T2);
		var earlier = registry.registerObservation(identity, T1.minusSeconds(3600));

		assertThat(later.created()).isFalse();
		assertThat(later.id()).isEqualTo(id);
		assertThat(earlier.id()).isEqualTo(id);
		Map<String, Object> row = row(id);
		assertThat(((Timestamp) row.get("first_seen_at")).toInstant()).isEqualTo(T1);
		assertThat(((Timestamp) row.get("last_seen_at")).toInstant()).isEqualTo(T2);
		assertThat(count(identity)).isEqualTo(1);
	}

	@Test
	void 다시_관측해도_record_status를_바꾸지_않는다() {
		NoticeIdentity identity = identity();
		UUID id = registry.registerObservation(identity, T1).id();
		jdbcTemplate.update("UPDATE opportunity SET record_status = 'CANCELLED' WHERE id = ?", id);

		var again = registry.registerObservation(identity, T2);

		assertThat(again.recordStatus()).isEqualTo("CANCELLED");
		assertThat(row(id).get("record_status")).isEqualTo("CANCELLED");
	}

	@Test
	void 관측되지_않은_공고는_건드리지_않는다() {
		NoticeIdentity absent = identity();
		UUID id = registry.registerObservation(absent, T1).id();

		registry.registerObservation(identity(), T2);

		Map<String, Object> row = row(id);
		assertThat(row.get("record_status")).isEqualTo("ACTIVE");
		assertThat(((Timestamp) row.get("last_seen_at")).toInstant()).isEqualTo(T1);
	}

	@Test
	void 같은_식별_키인데_저장된_공고번호가_다르면_덮어쓰지_않고_거절한다() {
		NoticeIdentity identity = identity();
		UUID id = registry.registerObservation(identity, T1).id();
		NoticeIdentity mismatched = new NoticeIdentity(identity.sourceSystem(), identity.sourceRecordKey(), "",
				identity.opportunityKind(), identity.unitType(), "OTHER-NO");

		assertThatThrownBy(() -> registry.registerObservation(mismatched, T2))
				.isInstanceOf(IllegalStateException.class);
		assertThat(row(id).get("notice_no")).isEqualTo(identity.noticeNo());
	}

	@Test
	void 같은_식별_키를_동시에_등록해도_한_행만_만들고_한_번만_생성으로_보고한다() throws Exception {
		int threads = 8;
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		try {
			for (int round = 0; round < 5; round++) {
				NoticeIdentity identity = identity();
				CountDownLatch start = new CountDownLatch(1);
				List<Future<OpportunityRegistry.Registration>> futures = new ArrayList<>();
				for (int t = 0; t < threads; t++) {
					Instant observedAt = T1.plusSeconds(t);
					futures.add(pool.submit(() -> {
						start.await();
						return registry.registerObservation(identity, observedAt);
					}));
				}
				start.countDown();
				List<OpportunityRegistry.Registration> results = new ArrayList<>();
				for (Future<OpportunityRegistry.Registration> future : futures) {
					results.add(future.get(30, TimeUnit.SECONDS));
				}

				assertThat(count(identity)).isEqualTo(1);
				assertThat(results).extracting(OpportunityRegistry.Registration::id).containsOnly(results.getFirst().id());
				assertThat(results).filteredOn(OpportunityRegistry.Registration::created).hasSize(1);
				Map<String, Object> row = row(results.getFirst().id());
				assertThat(((Timestamp) row.get("last_seen_at")).toInstant()).isEqualTo(T1.plusSeconds(threads - 1));
				assertThat(row.get("record_status")).isEqualTo("ACTIVE");
			}
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void 식별_키로_공고를_찾는다() {
		NoticeIdentity identity = identity();
		UUID id = registry.registerObservation(identity, T1).id();

		assertThat(registry.findId(identity)).contains(id);
		assertThat(registry.findId(identity())).isEmpty();
	}

	// ---- 공개 진입점: 취소 판정이 끝난 관측만 받는다 ----

	@Test
	void 정상_판정_공고는_ACTIVE로_등록하고_다시_관측하면_시각만_갱신한다() {
		ObservedServiceNotice notice = observed(newNoticeNo(), "등록공고");

		var first = registry.register(NoticeCancellationJudge.judge(notice), T1);
		var again = registry.register(NoticeCancellationJudge.judge(notice), T2);

		assertThat(first).isInstanceOf(OpportunityRegistry.RegistrationOutcome.Registered.class);
		var registration = ((OpportunityRegistry.RegistrationOutcome.Registered) first).registration();
		assertThat(registration.created()).isTrue();
		assertThat(row(registration.id()).get("record_status")).isEqualTo("ACTIVE");
		var second = ((OpportunityRegistry.RegistrationOutcome.Registered) again).registration();
		assertThat(second.created()).isFalse();
		assertThat(second.id()).isEqualTo(registration.id());
		assertThat(((Timestamp) row(registration.id()).get("last_seen_at")).toInstant()).isEqualTo(T2);
		assertThat(count(notice.identity())).isEqualTo(1);
	}

	@Test
	void 최초_관측부터_취소공고인_공고는_등록하지_않는다() {
		ObservedServiceNotice notice = observed(newNoticeNo(), "취소공고");

		var outcome = registry.register(NoticeCancellationJudge.judge(notice), T1);

		assertThat(outcome).isInstanceOf(OpportunityRegistry.RegistrationOutcome.NotRegistered.class);
		var notRegistered = (OpportunityRegistry.RegistrationOutcome.NotRegistered) outcome;
		assertThat(notRegistered.kind()).isEqualTo(CancellationJudgment.Kind.CANCELLED);
		assertThat(notRegistered.judgment().observedKind()).isEqualTo("취소공고");
		assertThat(count(notice.identity())).isZero();
		assertThat(registry.findId(notice.identity())).isEmpty();
	}

	@ParameterizedTest
	@NullAndEmptySource
	@ValueSource(strings = {"재입찰", " 등록공고", "취소 공고"})
	void 미지_값이나_누락은_판정_보류라_등록하지_않는다(String ntceKindNm) {
		ObservedServiceNotice notice = observed(newNoticeNo(), ntceKindNm);

		var outcome = registry.register(NoticeCancellationJudge.judge(notice), T1);

		assertThat(outcome).isInstanceOf(OpportunityRegistry.RegistrationOutcome.NotRegistered.class);
		var notRegistered = (OpportunityRegistry.RegistrationOutcome.NotRegistered) outcome;
		assertThat(notRegistered.kind()).isEqualTo(CancellationJudgment.Kind.UNDETERMINED);
		assertThat(notRegistered.judgment().undeterminedReason()).isPresent();
		assertThat(count(notice.identity())).isZero();
	}

	@Test
	void 재확인_실패로_보류된_공고는_등록하지_않는다() {
		ObservedServiceNotice notice = observed(newNoticeNo(), "등록공고");
		var judgment = NoticeCancellationJudge.undetermined(notice, CancellationJudgment.UndeterminedReason.RECHECK_FAILED);

		var outcome = registry.register(judgment, T1);

		assertThat(outcome).isInstanceOf(OpportunityRegistry.RegistrationOutcome.NotRegistered.class);
		assertThat(((OpportunityRegistry.RegistrationOutcome.NotRegistered) outcome).judgment().undeterminedReason())
				.contains(CancellationJudgment.UndeterminedReason.RECHECK_FAILED);
		assertThat(count(notice.identity())).isZero();
	}

	@Test
	void 이미_등록된_공고를_취소나_보류로_다시_관측해도_행을_바꾸지_않는다() {
		String noticeNo = newNoticeNo();
		UUID id = ((OpportunityRegistry.RegistrationOutcome.Registered) registry.register(
				NoticeCancellationJudge.judge(observed(noticeNo, "등록공고")), T1)).registration().id();

		var cancelled = registry.register(NoticeCancellationJudge.judge(observed(noticeNo, "취소공고")), T2);
		var undetermined = registry.register(NoticeCancellationJudge.judge(observed(noticeNo, "재입찰")), T2);

		assertThat(cancelled).isInstanceOf(OpportunityRegistry.RegistrationOutcome.NotRegistered.class);
		assertThat(undetermined).isInstanceOf(OpportunityRegistry.RegistrationOutcome.NotRegistered.class);
		Map<String, Object> row = row(id);
		assertThat(row.get("record_status")).isEqualTo("ACTIVE");
		assertThat(((Timestamp) row.get("last_seen_at")).toInstant()).isEqualTo(T1);
	}

	private static String newNoticeNo() {
		return "R26BK" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
	}

	private static ObservedServiceNotice observed(String noticeNo, String ntceKindNm) {
		Map<String, Object> fields = new LinkedHashMap<>();
		fields.put("bidNtceNo", noticeNo);
		fields.put("bidNtceOrd", "000");
		fields.put("bidNtceNm", "제목");
		fields.put("ntceKindNm", ntceKindNm);
		return ObservedServiceNotice.from(MAPPER.convertValue(fields, ServiceNoticeItem.class));
	}

	private static NoticeIdentity identity() {
		String no = "R26BK" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		return new NoticeIdentity("G2B", no, "", NoticeIdentity.OpportunityKind.PROCUREMENT,
				NoticeIdentity.UnitType.ANNOUNCEMENT, no);
	}

	private Map<String, Object> row(UUID id) {
		return jdbcTemplate.queryForMap("SELECT * FROM opportunity WHERE id = ?", id);
	}

	private int count(NoticeIdentity identity) {
		return jdbcTemplate.queryForObject("""
				SELECT count(*) FROM opportunity WHERE source_system = ? AND source_record_key = ? AND source_unit_key = ?
				""", Integer.class, identity.sourceSystem(), identity.sourceRecordKey(), identity.sourceUnitKey());
	}
}
