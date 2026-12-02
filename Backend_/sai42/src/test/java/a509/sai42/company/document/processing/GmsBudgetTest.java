package a509.sai42.company.document.processing;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.document.processing.DocumentProcessingRepository.ClaimedRun;
import a509.sai42.company.document.processing.GmsBudget.Decision;
import a509.sai42.company.document.processing.GmsBudgetProperties.Price;
import a509.sai42.integration.ai.gms.GmsResponsesClient.Failure;
import a509.sai42.integration.ai.gms.GmsResponsesClient.Outcome;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 기업 문서 값 추출 GMS 예산: 호출 전 예상 비용 예약(하루·누적·호출 1번·문서 버전 한도, 단가 없으면 보내지 않음)과 usage 정산.
 * 날짜마다 장부 행이 달라 테스트마다 먼 미래의 서로 다른 날을 쓴다.
 */
@IntegrationTest
class GmsBudgetTest {

	private static final java.util.function.BooleanSupplier COUNTED = () -> true;
	private static final Price SOL = new Price("gpt-6.1-sol", new BigDecimal("0.02"), new BigDecimal("0.1"));

	@Autowired
	GmsBudgetRepository ledger;

	@Autowired
	DocumentProcessingRepository runs;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	JsonMapper jsonMapper;

	@Autowired
	CompanyRepository companies;

	@Autowired
	UserRepository users;

	private Instant now;
	private ClaimedRun run;

	@BeforeEach
	void setUp() {
		now = ZonedDateTime.of(unusedDay().atTime(12, 0), GmsBudget.KST).toInstant();
		run = claimedRun();
	}

	@Test
	void 예상_비용을_예약하고_usage로_정산하며_추론_토큰은_따로_더하지_않는다() {
		GmsBudget budget = budget(new BigDecimal("32000"), null, BigDecimal.ZERO);

		Decision decision = budget.reserve(run, request(100, 4000), now, COUNTED);
		// 예상: 요청 글자 수(× 1) × 0.02 + 4000 × 0.1
		BigDecimal estimate = new BigDecimal(request(100, 4000).toString().length()).multiply(new BigDecimal("0.02"))
			.add(new BigDecimal("400")).setScale(3);
		assertThat(decision.reservation().credits()).isEqualByComparingTo(estimate);
		assertThat(day()).containsEntry("call_count", 1);
		assertThat((BigDecimal)day().get("reserved_credits")).isEqualByComparingTo(estimate);

		budget.settle(decision.reservation(), responded(1000, 2000, 1500));

		// 1000 × 0.02 + 2000 × 0.1 = 220(추론 1500은 출력 2000에 이미 포함)
		assertThat((BigDecimal)day().get("reserved_credits")).isEqualByComparingTo("0");
		assertThat((BigDecimal)day().get("used_credits")).isEqualByComparingTo("220");
		assertThat(events(decision)).containsExactly("RESERVED", "SETTLED");
		assertThat(jdbc.queryForMap("""
			SELECT input_tokens, output_tokens, reasoning_tokens, price_version FROM be1_gms_usage_events
			WHERE call_id = ? AND event_type = 'SETTLED'
			""", decision.reservation().callId())).containsEntry("input_tokens", 1000L)
			.containsEntry("output_tokens", 2000L).containsEntry("reasoning_tokens", 1500L)
			.containsEntry("price_version", "test-v1");
	}

	@Test
	void 하루_한도를_넘으면_보내지_않고_다음_날_0시까지_기다린다() {
		GmsBudget budget = budget(new BigDecimal("500"), null, BigDecimal.ZERO);
		assertThat(budget.reserve(run, request(10, 4000), now, COUNTED).reservation()).isNotNull();

		Decision second = budget.reserve(claimedRun(), request(10, 4000), now, COUNTED);

		assertThat(second.reservation()).isNull();
		assertThat(second.waitReason()).isEqualTo(DocumentProcessingReasons.GMS_DAILY_LIMIT);
		assertThat(second.retryAt()).isEqualTo(GmsBudget.nextDay(now));
		assertThat(ZonedDateTime.ofInstant(second.retryAt(), GmsBudget.KST).toLocalTime()).hasHour(0).hasMinute(0);
		assertThat(day()).containsEntry("call_count", 1);
	}

	@Test
	void 누적_한도는_이전_사용액을_더해_검사한다() {
		GmsBudget budget = budget(new BigDecimal("32000"), new BigDecimal("1000000"), new BigDecimal("1000000"));

		Decision decision = budget.reserve(run, request(10, 4000), now, COUNTED);

		assertThat(decision.waitReason()).isEqualTo(DocumentProcessingReasons.GMS_TOTAL_LIMIT);
	}

	@Test
	void 단가가_없는_모델은_보내지_않고_기다린다() {
		GmsBudget budget = budget(new BigDecimal("32000"), null, BigDecimal.ZERO);

		Decision decision = budget.reserve(run,
			jsonMapper.readTree("{\"model\":\"gpt-unknown\",\"input\":\"문서\",\"max_output_tokens\":4000}"), now, COUNTED);

		assertThat(decision.waitReason()).isEqualTo(DocumentProcessingReasons.GMS_PRICE_NOT_SET);
		assertThat(decision.refuseCode()).isNull();
	}

	@Test
	void 호출_1번_예상액이_상한을_넘거나_문서_버전_누적이_한도에_닿으면_그_문서는_보내지_않는다() {
		GmsBudget budget = budget(new BigDecimal("32000"), null, BigDecimal.ZERO);
		// 최대 출력 12000 × 0.1 = 1200 + 입력 → 1200 초과
		assertThat(budget.reserve(run, request(10, 12000), now, COUNTED).refuseCode())
			.isEqualTo(DocumentProcessingReasons.GMS_CALL_ESTIMATE_OVER_LIMIT);
		assertThat(budget.reserve(run, jsonMapper.readTree("{\"model\":\"gpt-6.1-sol\",\"input\":\"x\"}"), now, COUNTED)
			.refuseCode()).isEqualTo(DocumentProcessingReasons.GMS_ESTIMATE_UNAVAILABLE);

		// 같은 파일에 1100씩 세 번 = 3300. 지우고 다시 올린 같은 파일(다른 문서)도 이어서 세어 네 번째는 3600 초과
		for (int i = 0; i < 3; i++) {
			assertThat(budget.reserve(run, request(10, 10900), now, COUNTED).reservation()).isNotNull();
		}
		assertThat(budget.reserve(sameFileAgain(run, "hash"), request(10, 10900), now, COUNTED).refuseCode())
			.isEqualTo(DocumentProcessingReasons.GMS_DOCUMENT_BUDGET_REACHED);
		// 같은 기업이라도 다른 파일은 따로 센다
		assertThat(budget.reserve(sameFileAgain(run, "other-hash"), request(10, 10900), now, COUNTED).reservation()).isNotNull();
	}

	@Test
	void usage가_없거나_결과를_모르면_예약을_유지하고_요청이_가지_않은_실패만_돌려준다() {
		GmsBudget budget = budget(new BigDecimal("32000"), null, BigDecimal.ZERO);
		Decision noUsage = budget.reserve(run, request(10, 4000), now, COUNTED);
		Decision timeout = budget.reserve(claimedRun(), request(10, 4000), now, COUNTED);
		Decision notSent = budget.reserve(claimedRun(), request(10, 4000), now, COUNTED);
		BigDecimal each = noUsage.reservation().credits();

		budget.settle(noUsage.reservation(), new Outcome(jsonMapper.readTree("{\"id\":\"r\"}"), null, null, false, null));
		budget.settle(timeout.reservation(), new Outcome(null, Failure.TIMEOUT, null, false, null));
		budget.settle(notSent.reservation(), new Outcome(null, Failure.HTTP_ERROR, 429, true, null));

		assertThat(events(noUsage)).containsExactly("RESERVED", "UNCONFIRMED");
		assertThat(events(timeout)).containsExactly("RESERVED", "UNCONFIRMED");
		assertThat(events(notSent)).containsExactly("RESERVED", "RELEASED");
		// 확인 대기 두 건은 예약 그대로 남는다
		assertThat((BigDecimal)day().get("reserved_credits")).isEqualByComparingTo(each.multiply(BigDecimal.TWO));
		assertThat((BigDecimal)day().get("used_credits")).isEqualByComparingTo("0");
	}

	@Test
	void 동시에_예약해도_하루_한도를_넘지_않는다() {
		// 한 번(약 400)만 들어가는 한도
		GmsBudget budget = budget(new BigDecimal("600"), null, BigDecimal.ZERO);
		List<CompletableFuture<Decision>> calls = List.of(
			CompletableFuture.supplyAsync(() -> budget.reserve(claimedRun(), request(10, 4000), now, COUNTED)),
			CompletableFuture.supplyAsync(() -> budget.reserve(claimedRun(), request(10, 4000), now, COUNTED)),
			CompletableFuture.supplyAsync(() -> budget.reserve(claimedRun(), request(10, 4000), now, COUNTED)));

		long reserved = calls.stream().map(CompletableFuture::join).filter(d -> d.reservation() != null).count();

		assertThat(reserved).isEqualTo(1);
		assertThat(day()).containsEntry("call_count", 1);
	}

	@Test
	void 호출_수를_못_세면_예약도_남지_않는다() {
		GmsBudget budget = budget(new BigDecimal("32000"), null, BigDecimal.ZERO);

		Decision decision = budget.reserve(run, request(10, 4000), now, () -> false);

		assertThat(decision.reservation()).isNull();
		assertThat(decision.waitReason()).isNull();
		assertThat(decision.refuseCode()).isNull();
		// 트랜잭션 전체가 취소되어 그날 장부 행도 생기지 않는다
		assertThat(jdbc.queryForObject("SELECT count(*) FROM be1_gms_daily_usage WHERE usage_date = ?", Integer.class,
			LocalDate.ofInstant(now, GmsBudget.KST))).isZero();
		assertThat(jdbc.queryForObject("SELECT count(*) FROM be1_gms_usage_events WHERE extraction_run_id = ?",
			Integer.class, run.runId())).isZero();
	}

	@Test
	void 자정_앞뒤로_동시에_예약해도_누적_한도를_넘지_않는다() {
		// 한 번(약 400)만 더 들어가는 누적 한도. 자정 앞뒤 두 예약은 서로 다른 날짜 행을 잠근다
		BigDecimal used = tx.execute(s -> ledger.total());
		GmsBudget budget = budget(new BigDecimal("32000"), used.add(new BigDecimal("600")), BigDecimal.ZERO);
		Instant beforeMidnight = GmsBudget.nextDay(now).minusMillis(100);
		Instant afterMidnight = GmsBudget.nextDay(now).plusMillis(100);
		ClaimedRun first = claimedRun(), second = claimedRun();
		// 호출 수를 세는 동안 트랜잭션을 잡고 있어 두 예약이 겹치게 한다
		java.util.function.BooleanSupplier slow = () -> {
			try {
				Thread.sleep(300);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			return true;
		};
		List<CompletableFuture<Decision>> calls = List.of(
			CompletableFuture.supplyAsync(() -> budget.reserve(first, request(10, 4000), beforeMidnight, slow)),
			CompletableFuture.supplyAsync(() -> budget.reserve(second, request(10, 4000), afterMidnight, slow)));

		List<Decision> decisions = calls.stream().map(CompletableFuture::join).toList();

		assertThat(decisions).filteredOn(d -> d.reservation() != null).hasSize(1);
		assertThat(decisions).filteredOn(d -> DocumentProcessingReasons.GMS_TOTAL_LIMIT.equals(d.waitReason())).hasSize(1);
	}

	@Test
	void 같은_시도를_다시_예약하면_결과_없이_남은_예약을_확인_대기로_닫고_금액은_그대로다() {
		GmsBudget budget = budget(new BigDecimal("32000"), null, BigDecimal.ZERO);
		// 응답 전에 종료돼 결과 없이 남은 예약
		Decision orphan = budget.reserve(run, request(10, 4000), now, COUNTED);
		BigDecimal each = orphan.reservation().credits();

		Decision again = budget.reserve(run, request(10, 4000), now, COUNTED);

		assertThat(events(orphan)).containsExactly("RESERVED", "UNCONFIRMED");
		assertThat(events(again)).containsExactly("RESERVED");
		assertThat((BigDecimal)day().get("reserved_credits")).isEqualByComparingTo(each.multiply(BigDecimal.TWO));
		// 다른 시도의 예약은 건드리지 않는다
		Decision other = budget.reserve(claimedRun(), request(10, 4000), now, COUNTED);
		budget.reserve(run, request(10, 4000), now, COUNTED);
		assertThat(events(other)).containsExactly("RESERVED");
	}

	@Test
	void 같은_호출을_두_번_정산해도_한_번만_남는다() {
		GmsBudget budget = budget(new BigDecimal("32000"), null, BigDecimal.ZERO);
		Decision decision = budget.reserve(run, request(10, 4000), now, COUNTED);

		budget.settle(decision.reservation(), responded(1000, 2000, 0));
		budget.settle(decision.reservation(), responded(1000, 2000, 0));
		budget.settleSaved(decision.reservation().callId(), responded(1000, 2000, 0).response());

		assertThat(events(decision)).containsExactly("RESERVED", "SETTLED");
		assertThat((BigDecimal)day().get("used_credits")).isEqualByComparingTo("220");
		assertThat((BigDecimal)day().get("reserved_credits")).isEqualByComparingTo("0");
	}

	@Test
	void 같은_파일의_다른_문서_두_건이_동시에_호출_수를_세도_3번을_넘지_않는다() {
		GmsBudget budget = budget(new BigDecimal("32000"), null, BigDecimal.ZERO);
		// 같은 파일로 이미 2번 불렀다. 지우고 다시 올린 같은 파일 문서 두 건이 마지막 1번을 동시에 센다
		jdbc.update("UPDATE company_document_extraction_runs SET model_attempt_count = 2 WHERE id = ?", run.runId());
		ClaimedRun first = leased(sameFileAgain(run, "hash")), second = leased(sameFileAgain(run, "hash"));
		List<CompletableFuture<Decision>> calls = List.of(
			CompletableFuture.supplyAsync(() -> budget.reserve(first, request(10, 4000), now, slowly(first))),
			CompletableFuture.supplyAsync(() -> budget.reserve(second, request(10, 4000), now, slowly(second))));

		long reserved = calls.stream().map(CompletableFuture::join).filter(d -> d.reservation() != null).count();

		assertThat(reserved).isEqualTo(1);
		assertThat(jdbc.queryForObject("""
			SELECT sum(model_attempt_count) FROM company_document_extraction_runs WHERE id IN (?, ?, ?)
			""", Integer.class, run.runId(), first.runId(), second.runId())).isEqualTo(3);
	}

	// 호출 수 세기(최대 3번)를 하면서 트랜잭션을 잠시 잡고 있어 두 예약이 겹치게 한다
	private java.util.function.BooleanSupplier slowly(ClaimedRun claimed) {
		return () -> {
			boolean counted = runs.reserveModelCall(claimed, 3);
			try {
				Thread.sleep(300);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			return counted;
		};
	}

	// 처리 중인 것처럼 점유를 건다(호출 수 세기는 점유한 시도만 한다)
	private ClaimedRun leased(ClaimedRun claimed) {
		jdbc.update("""
			UPDATE company_document_extraction_runs SET run_status = 'PROCESSING', lease_token = ?,
			    lease_expires_at = now() + interval '1 hour' WHERE id = ?
			""", claimed.leaseToken(), claimed.runId());
		return claimed;
	}

	// 장부에 아직 없는 날(그다음 날도 비어 있게: 자정 넘김 시험이 다음 날 행을 쓴다). 하루 행은 모든 시험이 함께 쓰므로
	// 테스트마다 겹치지 않는 먼 미래의 날을 고른다
	private LocalDate unusedDay() {
		while (true) {
			LocalDate day = LocalDate.of(2100, 1, 1).plusDays(ThreadLocalRandom.current().nextInt(300_000));
			Integer used = jdbc.queryForObject(
				"SELECT count(*) FROM be1_gms_daily_usage WHERE usage_date BETWEEN ? AND ?", Integer.class,
				day.minusDays(1), day.plusDays(1));
			if (used == 0) {
				return day;
			}
		}
	}

	private GmsBudget budget(BigDecimal daily, BigDecimal total, BigDecimal prior) {
		return new GmsBudget(new GmsBudgetProperties(daily, total, prior, new BigDecimal("1200"), new BigDecimal("3600"),
			BigDecimal.ONE, "test-v1", List.of(SOL)), ledger, tx);
	}

	// 입력 글자 수를 inputChars로 맞춘 요청
	private JsonNode request(int inputChars, int maxOutput) {
		return jsonMapper.readTree("{\"model\":\"gpt-6.1-sol\",\"input\":\"%s\",\"max_output_tokens\":%d}"
			.formatted("가".repeat(inputChars), maxOutput));
	}

	private Outcome responded(long input, long output, long reasoning) {
		return new Outcome(jsonMapper.readTree("""
			{"id":"r","usage":{"input_tokens":%d,"output_tokens":%d,"output_tokens_details":{"reasoning_tokens":%d}}}
			""".formatted(input, output, reasoning)), null, null, false, null);
	}

	private Map<String, Object> day() {
		return jdbc.queryForMap("SELECT reserved_credits, used_credits, call_count FROM be1_gms_daily_usage WHERE usage_date = ?",
			LocalDate.ofInstant(now, GmsBudget.KST));
	}

	private List<String> events(Decision decision) {
		return jdbc.queryForList("""
			SELECT event_type FROM be1_gms_usage_events WHERE call_id = ?
			ORDER BY CASE event_type WHEN 'RESERVED' THEN 0 ELSE 1 END
			""", String.class, decision.reservation().callId());
	}

	// 같은 기업에 새 문서(지우고 다시 올린 경우)와 그 추출 시도를 만든다
	private ClaimedRun sameFileAgain(ClaimedRun base, String fileHash) {
		UUID userId = users.save(User.signUp("gms-" + UUID.randomUUID() + "@sai42.co.kr", "회원", "hash", Instant.now()))
			.getId();
		UUID documentId = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_documents (id, company_id, uploaded_by_user_id, document_type, original_name, uploaded_at,
			    document_status)
			VALUES (?, ?, ?, 'PROJECT_EVIDENCE', '실적.pdf', now(), 'PROCESSED')
			""", documentId, base.companyId(), userId);
		UUID runId = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_document_extraction_runs (id, company_document_id, run_status, attempt_no, content_version,
			    file_hash, extraction_version)
			VALUES (?, ?, 'CANCELLED', 1, 1, ?, 1)
			""", runId, documentId, fileHash);
		return new ClaimedRun(runId, UUID.randomUUID(), documentId, base.companyId(), "PROJECT_EVIDENCE", null, 1, 1L,
			fileHash, "실적.pdf", "local://x", 1L, "PDF", Instant.now(), null, "PARSED", 0, 0, null, false, null);
	}

	// 장부의 외래 키를 맞추는 실제 문서·추출 시도
	private ClaimedRun claimedRun() {
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		tx.executeWithoutResult(s -> companies.insertIfAbsent(IdGenerator.newId(), brn, "테스트"));
		UUID companyId = companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
		UUID userId = users.save(User.signUp("gms-" + UUID.randomUUID() + "@sai42.co.kr", "회원", "hash", Instant.now()))
			.getId();
		UUID documentId = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_documents (id, company_id, uploaded_by_user_id, document_type, original_name, uploaded_at,
			    document_status)
			VALUES (?, ?, ?, 'PROJECT_EVIDENCE', '실적.pdf', now(), 'PROCESSED')
			""", documentId, companyId, userId);
		UUID runId = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_document_extraction_runs (id, company_document_id, run_status, attempt_no, content_version,
			    file_hash, extraction_version)
			VALUES (?, ?, 'CANCELLED', 1, 1, 'hash', 1)
			""", runId, documentId);
		return new ClaimedRun(runId, UUID.randomUUID(), documentId, companyId, "PROJECT_EVIDENCE", null, 1, 1L, "hash",
			"실적.pdf", "local://x", 1L, "PDF", Instant.now(), null, "PARSED", 0, 0, null, false, null);
	}
}
