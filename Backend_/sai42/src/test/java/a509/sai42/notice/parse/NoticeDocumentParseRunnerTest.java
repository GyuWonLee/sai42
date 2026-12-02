package a509.sai42.notice.parse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ResponseCreator;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.integration.ai.parse.DocumentParseApiClient;
import a509.sai42.integration.ai.parse.DocumentProcessContract.DocumentStatus;
import a509.sai42.integration.ai.parse.DocumentProcessContract.FileFormat;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.VerifiedResult;
import a509.sai42.integration.ai.parse.JsonCanonicalization;
import a509.sai42.integration.ai.parse.ParsedDocumentLocations.Parsed;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StorageArea;
import a509.sai42.notice.parse.NoticeDocumentParseRunner.PollOutcome;
import a509.sai42.notice.parse.NoticeDocumentParseRunner.SkipReason;
import a509.sai42.notice.parse.NoticeDocumentParseRunner.SubmitOutcome;
import a509.sai42.notice.quality.DocumentProcessingRunRecorder;
import a509.sai42.notice.quality.DocumentProcessingRunRecorder.Terminal;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.json.JsonMapper;

/**
 * AI 파싱 접수·폴링 실행기 검증(실제 PostgreSQL + Mock HTTP AI). 실제 AI·S3 호출 없음.
 *
 * <p>설정값(URL 5분·폴링 30초·점유 2분)은 테스트 전용이며 운영값이 아니다. AI 응답은 AI 전달 예시(합성)를 이 테스트의 015 행·문서·003 id로
 * 바꾸고 결과 지문을 JCS로 다시 계산해 만든다.</p>
 */
@IntegrationTest
class NoticeDocumentParseRunnerTest {

	private static final String BASE = "https://ai.example.test";
	private static final String SIGNED_URL = "https://storage.example.test/signed?sig=TEST_ONLY";
	private static final String SHA = "21b8bf56e4bb082b749bc4400c8d54b7d27bf41968aba5e8f31546f6b37bed91";
	private static final long SIZE = 2494;
	private static final String AI_JOB = "apj-8262594ff6674cdd";
	private static final String EXAMPLE_SERVICE_JOB = "7febabb8-ba3e-481a-8325-e7e3c38a4798";
	private static final String EXAMPLE_DOCUMENT = "de1e9dc3-a575-43c2-9be5-a7b68d6296c1";
	private static final String EXAMPLE_REVISION = "07ccb023-e935-4e7e-b39b-c2d90a2557d0";
	private static final Instant T0 = Instant.parse("2026-11-04T09:00:00Z");
	private static final NoticeDocumentParseSettings SETTINGS = new NoticeDocumentParseSettings("notice-parse/test",
		Duration.ofMinutes(5), Duration.ofSeconds(30), Duration.ofMinutes(2), Duration.ofMinutes(3));

	@Autowired
	DocumentProcessingRunRecorder recorder;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	NoticeParseResultStore resultStore;

	@Autowired
	JsonMapper jsonMapper;

	@Autowired
	PlatformTransactionManager transactionManager;

	private MockRestServiceServer server;
	private FileStorage storage;
	private MutableClock clock;
	private NoticeDocumentParseRunner runner;
	private final List<Received> received = new ArrayList<>();
	private final List<UUID> documents = new ArrayList<>();
	private boolean sinkFails;
	private Map<String, Object> lastSubmitted;

	@BeforeEach
	void setUp() {
		RestClient.Builder builder = RestClient.builder().baseUrl(BASE);
		server = MockRestServiceServer.bindTo(builder).build();
		storage = mock(FileStorage.class);
		when(storage.createSignedReadUrl(eq(StorageArea.NOTICE_ATTACHMENTS), anyString(), any()))
			.thenReturn(URI.create(SIGNED_URL));
		clock = new MutableClock(T0);
		ParseResultSink sink = (runId, result, locations) -> {
			if (sinkFails) {
				throw new IllegalStateException("보존 실패(테스트)");
			}
			received.add(new Received(runId, result, locations));
		};
		runner = new NoticeDocumentParseRunner(recorder, jdbc, storage,
			new DocumentParseApiClient(builder.build(), null, jsonMapper), jsonMapper, sink, SETTINGS, clock);
	}

	@AfterEach
	void leaveNothingToPoll() {
		// 다른 테스트의 폴링 대상이 되지 않도록 이 테스트 문서의 015 폴링 칸을 비운다
		for (UUID documentId : documents) {
			jdbc.update("UPDATE processing_run SET next_poll_at = NULL, lease_token = NULL, lease_expires_at = NULL "
				+ "WHERE document_id = ?", documentId);
		}
	}

	@Test
	void 저장된_문서를_서명_URL로_접수하고_처리_중이면_재예약한_뒤_성공_결과를_검증해_수신자에_넘기고_015를_SUCCEEDED로_닫는다()
		throws IOException {
		Doc doc = storedDocument("DRAFT");
		expectSubmitAccepted();
		expectStatus(() -> statusBody(doc, "PROCESSING", null));
		Envelope envelope = new Envelope();
		expectStatus(() -> statusBody(doc, "SUCCEEDED", envelope.hash(doc)));
		expectResult(() -> envelope.bytes(doc));

		SubmitOutcome submitted = runner.submit(doc.documentId(), 1, FileFormat.PDF);

		assertThat(submitted).isInstanceOf(SubmitOutcome.Submitted.class);
		var ok = (SubmitOutcome.Submitted) submitted;
		doc.runId = ok.runId();
		assertThat(ok.attemptNo()).isEqualTo(1);
		assertThat(ok.aiJobId()).isEqualTo(AI_JOB);
		assertThat(ok.newExecution()).isTrue();
		verify(storage).createSignedReadUrl(StorageArea.NOTICE_ATTACHMENTS, doc.key(), SETTINGS.signedUrlTtl());
		assertThat(lastSubmitted).containsEntry("serviceJobId", ok.runId().toString())
			.containsEntry("documentId", doc.documentId().toString())
			.containsEntry("noticeVersionId", doc.revisionId().toString());
		assertThat(lastSubmitted.get("file")).isEqualTo(Map.of("downloadUrl", SIGNED_URL, "expiresAt",
			"2026-11-04T09:05:00Z", "fileFormat", "PDF", "fileName", "규격서.pdf", "sizeBytes", (int) SIZE, "sha256", SHA));
		assertThat(run(ok.runId())).containsEntry("run_status", "PROCESSING").containsEntry("ai_job_id", AI_JOB)
			.containsEntry("next_poll_at", Timestamp.from(T0.plusSeconds(30)));

		// 조회 시각 전에는 고르지 않는다
		clock.set(T0.plusSeconds(10));
		assertThat(mine(runner.pollDue(10), ok.runId())).isEmpty();

		clock.set(T0.plusSeconds(30));
		assertThat(mine(runner.pollDue(10), ok.runId())).singleElement().isEqualTo(
			new PollOutcome.Waiting(ok.runId(), "PROCESSING", T0.plusSeconds(60)));
		assertThat(run(ok.runId())).containsEntry("run_status", "PROCESSING").containsEntry("lease_token", null)
			.containsEntry("next_poll_at", Timestamp.from(T0.plusSeconds(60)));

		clock.set(T0.plusSeconds(60));
		assertThat(mine(runner.pollDue(10), ok.runId())).singleElement().isEqualTo(
			new PollOutcome.Completed(ok.runId(), "prs-d11838d63ecc408184ec2a849044d863", DocumentStatus.PARSED));
		assertThat(received).singleElement().satisfies(r -> {
			assertThat(r.runId()).isEqualTo(ok.runId());
			assertThat(r.result().rawBody()).isEqualTo(envelope.bytes(doc));
			assertThat(r.locations().blocks()).hasSize(7).allSatisfy(b -> assertThat(b.locationKind()).isEqualTo("PDF_BLOCK"));
		});
		assertThat(run(ok.runId())).containsEntry("run_status", "SUCCEEDED").containsEntry("next_poll_at", null)
			.containsEntry("completed_at", Timestamp.from(T0.plusSeconds(60)));
		server.verify();
	}

	@Test
	void AI가_FAILED와_retryable_true를_주면_015를_FAILED로_닫고_새_시도를_만들지_않는다() {
		Doc doc = submitted();
		expectStatus(() -> failedStatusBody(doc, "SIGNED_URL_EXPIRED", true));

		clock.set(T0.plusSeconds(30));
		var outcomes = mine(runner.pollDue(10), doc.runId);

		assertThat(outcomes).singleElement()
			.isEqualTo(new PollOutcome.Finished(doc.runId, Terminal.FAILED, "SIGNED_URL_EXPIRED", true));
		assertThat(run(doc.runId)).containsEntry("run_status", "FAILED").containsEntry("error_code", "SIGNED_URL_EXPIRED");
		assertThat(attempts(doc)).isEqualTo(1);
		server.verify();
	}

	@Test
	void 결과_보관이_만료돼_410이면_015를_FAILED_RESULT_EXPIRED로_닫고_수신자를_부르지_않는다() {
		Doc doc = submitted();
		Envelope envelope = new Envelope();
		expectStatus(() -> statusBody(doc, "SUCCEEDED", envelope.hash(doc)));
		server.expect(requestTo(BASE + "/internal/v1/document-processes/" + AI_JOB + "/result"))
			.andRespond(withStatus(HttpStatus.GONE).contentType(MediaType.APPLICATION_JSON).body(error("RESULT_EXPIRED", false)));

		clock.set(T0.plusSeconds(30));
		var outcomes = mine(runner.pollDue(10), doc.runId);

		assertThat(outcomes).singleElement()
			.isEqualTo(new PollOutcome.Finished(doc.runId, Terminal.FAILED, "RESULT_EXPIRED", false));
		assertThat(run(doc.runId)).containsEntry("run_status", "FAILED").containsEntry("error_code", "RESULT_EXPIRED");
		assertThat(received).isEmpty();
	}

	@Test
	void 지문이_맞지_않는_결과는_받지_않고_AI_RESPONSE_REJECTED로_닫는다() {
		Doc doc = submitted();
		Envelope envelope = new Envelope();
		expectStatus(() -> statusBody(doc, "SUCCEEDED", envelope.hash(doc)));
		expectResult(() -> new String(envelope.bytes(doc), StandardCharsets.UTF_8)
			.replace("계약실적증명서", "계약실적증명셔").getBytes(StandardCharsets.UTF_8));

		clock.set(T0.plusSeconds(30));
		var outcomes = mine(runner.pollDue(10), doc.runId);

		assertThat(outcomes).singleElement().isEqualTo(
			new PollOutcome.Finished(doc.runId, Terminal.FAILED, NoticeDocumentParseRunner.AI_RESPONSE_REJECTED, null));
		assertThat(received).isEmpty();
	}

	@Test
	void 수신자가_보존에_실패하면_015는_PROCESSING으로_두고_다음_조회에서_결과를_다시_받는다() {
		Doc doc = submitted();
		Envelope envelope = new Envelope();
		for (int i = 0; i < 2; i++) {
			expectStatus(() -> statusBody(doc, "SUCCEEDED", envelope.hash(doc)));
			expectResult(() -> envelope.bytes(doc));
		}

		sinkFails = true;
		clock.set(T0.plusSeconds(30));
		assertThat(mine(runner.pollDue(10), doc.runId)).singleElement()
			.isEqualTo(new PollOutcome.Waiting(doc.runId, "RESULT_SINK_FAILED", T0.plusSeconds(60)));
		assertThat(run(doc.runId)).containsEntry("run_status", "PROCESSING");

		sinkFails = false;
		clock.set(T0.plusSeconds(60));
		assertThat(mine(runner.pollDue(10), doc.runId)).singleElement().isInstanceOf(PollOutcome.Completed.class);
		assertThat(received).hasSize(1);
		assertThat(run(doc.runId)).containsEntry("run_status", "SUCCEEDED");
		server.verify();
	}

	@Test
	void 전송_오류와_결과_미완료_409는_새_시도_없이_같은_작업을_다시_조회한다() {
		Doc doc = submitted();
		server.expect(requestTo(BASE + "/internal/v1/document-processes/" + AI_JOB))
			.andRespond(withException(new IOException("connection reset")));
		Envelope envelope = new Envelope();
		expectStatus(() -> statusBody(doc, "SUCCEEDED", envelope.hash(doc)));
		server.expect(requestTo(BASE + "/internal/v1/document-processes/" + AI_JOB + "/result"))
			.andRespond(withStatus(HttpStatus.CONFLICT).contentType(MediaType.APPLICATION_JSON)
				.body(error("AI_JOB_NOT_COMPLETED", true)));

		clock.set(T0.plusSeconds(30));
		assertThat(mine(runner.pollDue(10), doc.runId)).singleElement()
			.isEqualTo(new PollOutcome.Waiting(doc.runId, "TRANSPORT_ERROR", T0.plusSeconds(60)));
		clock.set(T0.plusSeconds(60));
		assertThat(mine(runner.pollDue(10), doc.runId)).singleElement()
			.isEqualTo(new PollOutcome.Waiting(doc.runId, "AI_JOB_NOT_COMPLETED", T0.plusSeconds(90)));
		assertThat(attempts(doc)).isEqualTo(1);
		assertThat(run(doc.runId)).containsEntry("run_status", "PROCESSING");
		server.verify();
	}

	@Test
	void 점유한_행은_점유가_끝나기_전까지_다시_고르지_않는다() {
		Doc doc = submitted();
		Instant due = T0.plusSeconds(30);

		var first = recorder.claimDuePolls(due, SETTINGS.leaseDuration(), 10);
		var second = recorder.claimDuePolls(due.plusSeconds(60), SETTINGS.leaseDuration(), 10);
		var afterLease = recorder.claimDuePolls(due.plus(SETTINGS.leaseDuration()), SETTINGS.leaseDuration(), 10);

		assertThat(first).extracting(DocumentProcessingRunRecorder.ClaimedPoll::runId).contains(doc.runId);
		assertThat(second).extracting(DocumentProcessingRunRecorder.ClaimedPoll::runId).doesNotContain(doc.runId);
		assertThat(afterLease).extracting(DocumentProcessingRunRecorder.ClaimedPoll::runId).contains(doc.runId);
		var stale = first.stream().filter(c -> c.runId().equals(doc.runId)).findFirst().orElseThrow();
		// 예전 점유 토큰으로는 재예약하지 못한다
		assertThat(recorder.reschedulePoll(doc.runId, stale.leaseToken(), due.plusSeconds(600))).isFalse();
	}

	@Test
	void 저장되지_않았거나_DRAFT가_아니거나_진행_중인_시도가_있으면_015를_만들지_않고_건너뛴다() {
		Doc notStored = document("DRAFT", false);
		Doc finalized = storedDocument("FINALIZED");
		Doc open = submitted();

		assertThat(runner.submit(notStored.documentId(), 1, FileFormat.PDF))
			.isEqualTo(new SubmitOutcome.Skipped(notStored.documentId(), SkipReason.NOT_STORED));
		assertThat(runner.submit(finalized.documentId(), 1, FileFormat.PDF))
			.isEqualTo(new SubmitOutcome.Skipped(finalized.documentId(), SkipReason.NOT_DRAFT));
		assertThat(runner.submit(open.documentId(), 1, FileFormat.PDF))
			.isEqualTo(new SubmitOutcome.Skipped(open.documentId(), SkipReason.OPEN_ATTEMPT));
		assertThat(attempts(notStored)).isZero();
		assertThat(attempts(finalized)).isZero();
		assertThat(attempts(open)).isEqualTo(1);
		verify(storage, never()).createSignedReadUrl(StorageArea.NOTICE_ATTACHMENTS, finalized.key(),
			SETTINGS.signedUrlTtl());
	}

	@Test
	void 접수_오류_응답은_015를_FAILED로_닫고_전송_오류는_접수_여부를_모르므로_QUEUED로_둔다() {
		Doc rejected = storedDocument("DRAFT");
		Doc uncertain = storedDocument("DRAFT");
		server.expect(requestTo(BASE + "/internal/v1/document-processes")).andExpect(method(HttpMethod.POST))
			.andRespond(withStatus(HttpStatus.UNPROCESSABLE_ENTITY).contentType(MediaType.APPLICATION_JSON)
				.body(error("PARSE_SCHEMA_UNSUPPORTED", false)));
		server.expect(requestTo(BASE + "/internal/v1/document-processes")).andExpect(method(HttpMethod.POST))
			.andRespond(withException(new IOException("timeout")));

		var first = runner.submit(rejected.documentId(), 1, FileFormat.PDF);
		var second = runner.submit(uncertain.documentId(), 1, FileFormat.PDF);

		assertThat(first).isInstanceOf(SubmitOutcome.Rejected.class);
		var failed = (SubmitOutcome.Rejected) first;
		assertThat(failed.errorCode()).isEqualTo("PARSE_SCHEMA_UNSUPPORTED");
		assertThat(run(failed.runId())).containsEntry("run_status", "FAILED")
			.containsEntry("error_code", "PARSE_SCHEMA_UNSUPPORTED").containsEntry("ai_job_id", null);
		assertThat(second).isInstanceOf(SubmitOutcome.Uncertain.class);
		assertThat(run(((SubmitOutcome.Uncertain) second).runId())).containsEntry("run_status", "QUEUED")
			.containsEntry("ai_job_id", null);
		server.verify();
	}

	@Test
	void 접수_응답을_확인하지_못한_시도는_시간이_지난_뒤_같은_키로_다시_보내_EXISTING_JOB의_aiJobId를_되찾는다() {
		Doc doc = storedDocument("DRAFT");
		var uncertain = uncertainSubmit(doc);

		// 시간이 지나기 전에는 다시 보내지 않고 새 접수도 막는다
		clock.set(T0.plus(SETTINGS.submitTimeout()).minusSeconds(1));
		assertThat(runner.submit(doc.documentId(), 1, FileFormat.PDF))
			.isEqualTo(new SubmitOutcome.Skipped(doc.documentId(), SkipReason.OPEN_ATTEMPT));

		clock.set(T0.plus(SETTINGS.submitTimeout()));
		server.expect(requestTo(BASE + "/internal/v1/document-processes")).andExpect(method(HttpMethod.POST))
			.andRespond(acceptedEcho("EXISTING_JOB"));
		var recovered = (SubmitOutcome.Submitted) runner.submit(doc.documentId(), 1, FileFormat.PDF);
		doc.runId = recovered.runId();

		assertThat(recovered).isEqualTo(new SubmitOutcome.Submitted(uncertain.runId(), uncertain.attemptNo(), AI_JOB,
			false, true));
		assertThat(lastSubmitted).containsEntry("serviceJobId", uncertain.runId().toString())
			.containsEntry("attemptNo", uncertain.attemptNo());
		assertThat(run(uncertain.runId())).containsEntry("run_status", "PROCESSING").containsEntry("ai_job_id", AI_JOB)
			.containsEntry("next_poll_at", Timestamp.from(T0.plus(SETTINGS.submitTimeout()).plus(SETTINGS.pollInterval())));
		assertThat(attempts(doc)).isEqualTo(1);
		server.verify();
	}

	@Test
	void 처음_요청이_닿지_않았으면_같은_키_재전송이_CREATED로_접수되고_409면_시도를_FAILED로_닫는다() {
		Doc created = storedDocument("DRAFT");
		Doc reused = storedDocument("DRAFT");
		var first = uncertainSubmit(created);
		var second = uncertainSubmit(reused);
		clock.set(T0.plus(SETTINGS.submitTimeout()));
		server.expect(requestTo(BASE + "/internal/v1/document-processes")).andExpect(method(HttpMethod.POST))
			.andRespond(acceptedEcho("CREATED"));
		server.expect(requestTo(BASE + "/internal/v1/document-processes")).andExpect(method(HttpMethod.POST))
			.andRespond(withStatus(HttpStatus.CONFLICT).contentType(MediaType.APPLICATION_JSON)
				.body(error("IDEMPOTENCY_KEY_REUSED", false)));

		var ok = (SubmitOutcome.Submitted) runner.submit(created.documentId(), 1, FileFormat.PDF);
		created.runId = ok.runId();
		var rejected = (SubmitOutcome.Rejected) runner.submit(reused.documentId(), 1, FileFormat.PDF);

		assertThat(ok).isEqualTo(new SubmitOutcome.Submitted(first.runId(), first.attemptNo(), AI_JOB, true, true));
		assertThat(rejected.runId()).isEqualTo(second.runId());
		assertThat(rejected.errorCode()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
		assertThat(run(second.runId())).containsEntry("run_status", "FAILED")
			.containsEntry("error_code", "IDEMPOTENCY_KEY_REUSED");
		assertThat(attempts(created)).isEqualTo(1);
		assertThat(attempts(reused)).isEqualTo(1);
		server.verify();
	}

	@Test
	void 응답_미확인_시도와_내용_버전이_다르면_같은_키로_보내지_않고_이전_시도를_닫은_뒤_새_시도로_접수한다() {
		Doc doc = storedDocument("DRAFT");
		var uncertain = uncertainSubmit(doc);
		clock.set(T0.plus(SETTINGS.submitTimeout()));
		expectSubmitAccepted();

		var next = (SubmitOutcome.Submitted) runner.submit(doc.documentId(), 2, FileFormat.PDF);
		doc.runId = next.runId();

		assertThat(next.runId()).isNotEqualTo(uncertain.runId());
		assertThat(next.attemptNo()).isEqualTo(uncertain.attemptNo() + 1);
		assertThat(next.resent()).isFalse();
		assertThat(lastSubmitted).containsEntry("serviceJobId", next.runId().toString()).containsEntry("contentVersion", 2);
		assertThat(run(uncertain.runId())).containsEntry("run_status", "FAILED")
			.containsEntry("error_code", NoticeDocumentParseRunner.AI_SUBMIT_UNCONFIRMED);
		server.verify();
	}

	@Test
	void 다시_접수되지_않는_응답_미확인_시도는_정리_작업이_오래된_것만_FAILED로_닫는다() {
		Doc processing = submitted();
		Doc doc = storedDocument("DRAFT");
		var uncertain = uncertainSubmit(doc);
		Duration olderThan = Duration.ofMinutes(10);

		assertThatThrownBy(() -> runner.closeUnconfirmedSubmissions(SETTINGS.submitTimeout(), 100))
			.isInstanceOf(IllegalArgumentException.class);
		clock.set(T0.plus(olderThan).minusSeconds(1));
		assertThat(runner.closeUnconfirmedSubmissions(olderThan, 100)).doesNotContain(uncertain.runId());

		clock.set(T0.plus(olderThan));
		assertThat(runner.closeUnconfirmedSubmissions(olderThan, 100)).contains(uncertain.runId());
		assertThat(run(uncertain.runId())).containsEntry("run_status", "FAILED")
			.containsEntry("error_code", NoticeDocumentParseRunner.AI_SUBMIT_UNCONFIRMED).containsEntry("ai_job_id", null)
			.containsEntry("completed_at", Timestamp.from(T0.plus(olderThan)));
		assertThat(runner.closeUnconfirmedSubmissions(olderThan, 100)).doesNotContain(uncertain.runId());
		// 접수가 확인된 PROCESSING 시도는 건드리지 않는다
		assertThat(run(processing.runId)).containsEntry("run_status", "PROCESSING").containsEntry("ai_job_id", AI_JOB);
	}

	@Test
	void 접수_응답이_늦게_와서_그_사이_시도가_닫혔으면_PROCESSING으로_되돌리지_않고_Abandoned를_돌려준다() {
		Doc doc = storedDocument("DRAFT");
		ResponseCreator accepted = acceptedEcho();
		server.expect(requestTo(BASE + "/internal/v1/document-processes")).andExpect(method(HttpMethod.POST))
			.andRespond(request -> {
				// 응답이 오기 전에 정리 작업이 이 시도를 닫는다
				clock.set(T0.plus(Duration.ofMinutes(10)));
				runner.closeUnconfirmedSubmissions(Duration.ofMinutes(10), 100);
				return accepted.createResponse(request);
			});

		SubmitOutcome outcome = runner.submit(doc.documentId(), 1, FileFormat.PDF);

		assertThat(outcome).isInstanceOf(SubmitOutcome.Abandoned.class);
		var abandoned = (SubmitOutcome.Abandoned) outcome;
		assertThat(abandoned.aiJobId()).isEqualTo(AI_JOB);
		assertThat(run(abandoned.runId())).containsEntry("run_status", "FAILED")
			.containsEntry("error_code", NoticeDocumentParseRunner.AI_SUBMIT_UNCONFIRMED).containsEntry("ai_job_id", null)
			.containsEntry("next_poll_at", null);
		assertThat(mine(runner.pollDue(100), abandoned.runId())).isEmpty();
		server.verify();
	}

	@Test
	void 트랜잭션_안에서_부르면_외부_호출_전에_거절한다() {
		TransactionTemplate tx = new TransactionTemplate(transactionManager);
		Doc doc = storedDocument("DRAFT");

		assertThatThrownBy(() -> tx.executeWithoutResult(s -> runner.submit(doc.documentId(), 1, FileFormat.PDF)))
			.isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> tx.executeWithoutResult(s -> runner.pollDue(10)))
			.isInstanceOf(IllegalStateException.class);
		assertThat(attempts(doc)).isZero();
		verify(storage, never()).createSignedReadUrl(any(), anyString(), any());
	}

	// ---- 도우미 ----

	/** 접수까지 마친 문서(015 PROCESSING, 다음 조회 T0+30초). */
	@Test
	void 지정_DRAFT_한건만_접수하고_실제_P저장과_현재포인터_갱신후_중복접수하지_않는다() {
		Doc doc = storedDocument("DRAFT");
		jdbc.update("UPDATE document SET original_name='입찰공고서' WHERE id=?", doc.documentId());
		Doc other = storedDocument("DRAFT");
		RestClient.Builder builder = RestClient.builder().baseUrl(BASE);
		server = MockRestServiceServer.bindTo(builder).build();
		runner = new NoticeDocumentParseRunner(recorder, jdbc, storage,
			new DocumentParseApiClient(builder.build(), null, jsonMapper), jsonMapper, resultStore, SETTINGS, clock);
		NoticeDocumentParseScheduler scheduler = scheduler(doc);
		expectSubmitAccepted();
		Envelope envelope = new Envelope();
		expectStatus(() -> statusBody(doc, "SUCCEEDED", envelope.hash(doc)));
		expectResult(() -> envelope.bytes(doc));
		assertThat(scheduler.runOnce().submitted()).isEqualTo(1);
		doc.runId = UUID.fromString((String) lastSubmitted.get("serviceJobId"));
		assertThat(attempts(other)).isZero();
		clock.set(T0.plusSeconds(30));
		assertThat(scheduler.runOnce().polled()).isEqualTo(1);
		assertThat(run(doc.runId)).containsEntry("run_status", "SUCCEEDED");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_document_current_parse WHERE document_id = ?",
			Integer.class, doc.documentId())).isEqualTo(1);
		assertThat(scheduler.runOnce().submitted()).isZero();
		assertThat(attempts(doc)).isEqualTo(1);
		server.verify();
	}

	@Test
	void 확정버전과_종료실패_문서는_자동접수_대상이_아니다() {
		Doc finalized = storedDocument("FINALIZED");
		assertThat(scheduler(finalized).candidates()).isEmpty();
		Doc draft = storedDocument("DRAFT");
		var started = recorder.start(draft.revisionId(), draft.documentId(), 1, SHA, "test", T0);
		recorder.finish(started.runId(), Terminal.FAILED, T0, "TEST_FAILED", "test");
		assertThat(scheduler(draft).candidates()).isEmpty();
		assertThat(scheduler(draft).runOnce().submitted()).isZero();
		assertThat(attempts(draft)).isEqualTo(1);
	}

	@Test
	void 응답미확인_재접수는_대기시간_뒤에만_같은_시도를_선택한다() {
		Doc doc = storedDocument("DRAFT");
		recorder.start(doc.revisionId(), doc.documentId(), 1, SHA, "test", T0);
		assertThat(scheduler(doc).candidates()).isEmpty();
		clock.set(T0.plus(SETTINGS.submitTimeout()));
		assertThat(scheduler(doc).candidates()).extracting(NoticeDocumentParseScheduler.Candidate::documentId)
			.containsExactly(doc.documentId());
	}

	@Test
	void 확정공고모드는_현재_확정버전_문서를_명시허용으로_접수하고_DRAFT_접수는_그대로_막는다() {
		Doc finalized = latestFinalized();
		Doc draft = storedDocument("DRAFT");

		assertThat(backfill().finalizedCandidates()).extracting(NoticeDocumentParseScheduler.Candidate::documentId)
			.contains(finalized.documentId()).doesNotContain(draft.documentId());
		assertThat(backfill().finalizedCandidates()).filteredOn(c -> c.documentId().equals(finalized.documentId()))
			.allSatisfy(c -> assertThat(c.finalized()).isTrue());

		// 기본 접수는 DRAFT만(지정 DRAFT 모드 동작 보존), 확정 공고 모드만 FINALIZED를 받는다
		assertThat(runner.submit(finalized.documentId(), 1, FileFormat.PDF))
			.isEqualTo(new SubmitOutcome.Skipped(finalized.documentId(), SkipReason.NOT_DRAFT));
		expectSubmitAccepted();
		assertThat(runner.submit(finalized.documentId(), 1, FileFormat.PDF, true)).isInstanceOf(SubmitOutcome.Submitted.class);
		server.verify();
		// 진행 중 시도가 생기면 다시 고르지 않는다
		assertThat(backfill().finalizedCandidates()).extracting(NoticeDocumentParseScheduler.Candidate::documentId)
			.doesNotContain(finalized.documentId());
		// 003 확정 내용은 그대로(접수는 015만 만든다)
		assertThat(jdbc.queryForObject("SELECT revision_status FROM opportunity_revision WHERE id = ?", String.class,
			finalized.revisionId())).isEqualTo("FINALIZED");
	}

	@Test
	void 확정공고모드는_종료실패_뒤_대기시간이_지나야_다시_고르고_최대횟수에_닿으면_고르지_않는다() {
		Doc doc = latestFinalized();
		failedAttempt(doc, T0.minusSeconds(60));
		assertThat(backfill().finalizedCandidates()).extracting(NoticeDocumentParseScheduler.Candidate::documentId)
			.doesNotContain(doc.documentId());

		clock.set(T0.plus(java.time.Duration.ofMinutes(10)));
		assertThat(backfill().finalizedCandidates()).extracting(NoticeDocumentParseScheduler.Candidate::documentId)
			.contains(doc.documentId());

		failedAttempt(doc, T0.minusSeconds(30));
		failedAttempt(doc, T0.minusSeconds(10));
		assertThat(backfill().finalizedCandidates()).extracting(NoticeDocumentParseScheduler.Candidate::documentId)
			.doesNotContain(doc.documentId());
	}

	@Test
	void 확정공고모드는_서명URL_만료_실패를_시도수에_세지_않고_따로_세번까지_다시_고른다() {
		Doc doc = latestFinalized();
		// 일반 실패 2번 + 만료 2번: 일반 시도 수(2)가 상한(3) 밑이고 만료도 상한(3) 밑이라 대기 뒤 다시 고른다
		failedAttempt(doc, T0.minusSeconds(80), "AI_UNAVAILABLE");
		failedAttempt(doc, T0.minusSeconds(70), "AI_UNAVAILABLE");
		failedAttempt(doc, T0.minusSeconds(60), "SIGNED_URL_EXPIRED");
		failedAttempt(doc, T0.minusSeconds(50), "SIGNED_URL_EXPIRED");
		clock.set(T0.plus(java.time.Duration.ofMinutes(10)));
		assertThat(backfill().finalizedCandidates()).extracting(NoticeDocumentParseScheduler.Candidate::documentId)
			.contains(doc.documentId());
		// 만료가 세 번째면 따로 둔 상한에 닿아 고르지 않는다
		failedAttempt(doc, T0.minusSeconds(40), "SIGNED_URL_EXPIRED");
		assertThat(backfill().finalizedCandidates()).extracting(NoticeDocumentParseScheduler.Candidate::documentId)
			.doesNotContain(doc.documentId());
	}

	@Test
	void 확정공고모드는_서비스범위_안이고_마감이_12시간_넘게_남은_공고_문서를_먼저_고른다() {
		Doc recent = latestFinalized();
		Doc inScope = storedDocument("FINALIZED");
		jdbc.update("""
			INSERT INTO opportunity_classifications(id, opportunity_revision_id, scope_status, business_field_codes_json,
			    classification_reason, basis_refs_json, rules_version, canonical_path)
			VALUES (?, ?, 'IN_SERVICE_SCOPE', '[]'::jsonb, 'test', '[]'::jsonb, 'scope-rules/v1+tech-fields/V202611031500_02', '/classification')
			""", IdGenerator.newId(), inScope.revisionId());
		jdbc.update("""
			INSERT INTO opportunity_deadlines (id, opportunity_revision_id, item_id, source_schedule_key, schedule_type,
			    ends_at, timezone_name, is_required, requirement_policy_version, source_field, canonical_path,
			    schedule_raw, interpretation_status)
			VALUES (?, ?, 'schedule/BID_CLOSE', 'bidClseDt', 'APPLICATION', ?, 'Asia/Seoul', true,
			        'notice-deadline/v1', '/bidClseDt', '/schedule/BID_CLOSE', '2026-12-01 10:00:00', 'SUCCEEDED')
			""", IdGenerator.newId(), inScope.revisionId(), java.sql.Timestamp.from(T0.plus(java.time.Duration.ofDays(3))));

		List<UUID> ids = backfill().finalizedCandidates().stream().map(NoticeDocumentParseScheduler.Candidate::documentId).toList();

		// 범위 안 공고가 확정 시각이 더 늦은(2099) 범위 밖 공고보다 앞에 온다
		assertThat(ids).contains(inScope.documentId(), recent.documentId());
		assertThat(ids.indexOf(inScope.documentId())).isLessThan(ids.indexOf(recent.documentId()));
		// 마감까지 12시간이 안 남으면 우선순위에서 빠진다(파싱 대상에서는 빠지지 않음)
		jdbc.update("UPDATE opportunity_deadlines SET ends_at = ? WHERE opportunity_revision_id = ?",
			java.sql.Timestamp.from(T0.plus(java.time.Duration.ofHours(6))), inScope.revisionId());
		ids = backfill().finalizedCandidates().stream().map(NoticeDocumentParseScheduler.Candidate::documentId).toList();
		assertThat(ids).contains(inScope.documentId());
		assertThat(ids.indexOf(recent.documentId())).isLessThan(ids.indexOf(inScope.documentId()));
		// 공유 DB: 이 시험의 공고가 다른 시험의 후보 순서를 앞지르지 않게 대상에서 뺀다
		jdbc.update("UPDATE opportunity SET record_status = 'CANCELLED' WHERE id IN (SELECT opportunity_id FROM opportunity_revision WHERE id = ?)",
			inScope.revisionId());
	}

	@Test
	void 확정공고모드만_켜면_지정_DRAFT없이_시작하고_둘다_없으면_시작에_실패한다() {
		var only = new NoticeDocumentParseConfiguration.Properties(null, "p", SETTINGS.signedUrlTtl(), SETTINGS.pollInterval(),
			SETTINGS.leaseDuration(), SETTINGS.submitTimeout(), java.time.Duration.ofMinutes(30), 1, false, true, 0, null);
		assertThat(only.maxAttempts()).isEqualTo(3);
		assertThat(only.retryBackoff()).isEqualTo(java.time.Duration.ofMinutes(10));
		assertThatThrownBy(() -> new NoticeDocumentParseConfiguration.Properties(null, "p", SETTINGS.signedUrlTtl(),
			SETTINGS.pollInterval(), SETTINGS.leaseDuration(), SETTINGS.submitTimeout(), java.time.Duration.ofMinutes(30), 1))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 폴링_한도는_따로_정할_수_있고_0이면_접수_한도와_같다() {
		var same = new NoticeDocumentParseConfiguration.Properties(null, "p", SETTINGS.signedUrlTtl(), SETTINGS.pollInterval(),
			SETTINGS.leaseDuration(), SETTINGS.submitTimeout(), java.time.Duration.ofMinutes(30), 2, false, true, 3, null, 0);
		assertThat(same.pollBatchSize()).isEqualTo(2);
		var split = new NoticeDocumentParseConfiguration.Properties(null, "p", SETTINGS.signedUrlTtl(), SETTINGS.pollInterval(),
			SETTINGS.leaseDuration(), SETTINGS.submitTimeout(), java.time.Duration.ofMinutes(30), 1, false, true, 3, null, 50);
		assertThat(split.pollBatchSize()).isEqualTo(50);
		assertThat(split.batchSize()).isEqualTo(1);
		for (int invalid : new int[] {-1, 51}) {
			assertThatThrownBy(() -> new NoticeDocumentParseConfiguration.Properties(null, "p", SETTINGS.signedUrlTtl(),
				SETTINGS.pollInterval(), SETTINGS.leaseDuration(), SETTINGS.submitTimeout(), java.time.Duration.ofMinutes(30), 1,
				false, true, 3, null, invalid)).isInstanceOf(IllegalArgumentException.class);
		}
	}

	@Test
	void 스케줄러는_폴링에_폴링_한도를_쓰고_미확인_정리에는_접수_한도를_쓴다() {
		NoticeDocumentParseRunner stub = mock(NoticeDocumentParseRunner.class);
		UUID revision = UUID.randomUUID();
		var properties = new NoticeDocumentParseConfiguration.Properties(revision, SETTINGS.policyVersion(),
			SETTINGS.signedUrlTtl(), SETTINGS.pollInterval(), SETTINGS.leaseDuration(), SETTINGS.submitTimeout(),
			java.time.Duration.ofMinutes(30), 1, false, false, 3, null, 10);
		new NoticeDocumentParseScheduler(stub, jdbc, clock, properties).runOnce();
		verify(stub).pollDue(10, revision);
		verify(stub).closeUnconfirmedSubmissions(java.time.Duration.ofMinutes(30), 1, revision);
	}

	/** 공유 DB에서 이 문서가 확정 공고 모드 대상의 맨 앞(가장 늦은 확정)에 오도록 확정 시각을 미래로 둔다. */
	private Doc latestFinalized() {
		Doc doc = storedDocument("FINALIZED");
		jdbc.update("UPDATE opportunity_revision SET finalized_at = TIMESTAMPTZ '2099-01-01T00:00:00Z' WHERE id = ?",
			doc.revisionId());
		return doc;
	}

	private void failedAttempt(Doc doc, Instant completedAt) {
		failedAttempt(doc, completedAt, "AI_UNAVAILABLE");
	}

	private void failedAttempt(Doc doc, Instant completedAt, String errorCode) {
		var started = recorder.start(doc.revisionId(), doc.documentId(), 1, SHA, "test", completedAt.minusSeconds(5));
		recorder.finish(started.runId(), Terminal.FAILED, completedAt, errorCode, "test");
	}

	private NoticeDocumentParseScheduler backfill() {
		return new NoticeDocumentParseScheduler(runner, jdbc, clock, new NoticeDocumentParseConfiguration.Properties(
			null, SETTINGS.policyVersion(), SETTINGS.signedUrlTtl(), SETTINGS.pollInterval(), SETTINGS.leaseDuration(),
			SETTINGS.submitTimeout(), java.time.Duration.ofMinutes(30), 20, false, true, 3, java.time.Duration.ofMinutes(10)));
	}

	private NoticeDocumentParseScheduler scheduler(Doc doc) {
		return new NoticeDocumentParseScheduler(runner, jdbc, clock, new NoticeDocumentParseConfiguration.Properties(
			doc.revisionId(), SETTINGS.policyVersion(), SETTINGS.signedUrlTtl(), SETTINGS.pollInterval(),
			SETTINGS.leaseDuration(), SETTINGS.submitTimeout(), java.time.Duration.ofMinutes(30), 1));
	}

	@Test
	void 지정밖_공고의_폴링과_미확인시도를_가져오거나_닫지_않는다() {
		Doc selected = storedDocument("FINALIZED");
		Doc queued = storedDocument("DRAFT");
		var waiting = recorder.start(queued.revisionId(), queued.documentId(), 1, SHA, "test", T0.minusSeconds(3600));
		Doc processing = storedDocument("DRAFT");
		var active = recorder.start(processing.revisionId(), processing.documentId(), 1, SHA, "test", T0);
		recorder.markProcessing(active.runId(), "outside-scope", T0, T0);
		assertThat(scheduler(selected).runOnce()).isEqualTo(new NoticeDocumentParseScheduler.Summary(0, 0, 0, 0));
		assertThat(run(waiting.runId())).containsEntry("run_status", "QUEUED");
		assertThat(run(active.runId())).containsEntry("run_status", "PROCESSING")
			.containsEntry("next_poll_at", Timestamp.from(T0));
	}

	private Doc submitted() {
		Doc doc = storedDocument("DRAFT");
		expectSubmitAccepted();
		var outcome = (SubmitOutcome.Submitted) runner.submit(doc.documentId(), 1, FileFormat.PDF);
		doc.runId = outcome.runId();
		// 요청이 나간 뒤에는 기대 응답을 더 붙일 수 없으므로 접수 확인 후 초기화한다
		server.verify();
		server.reset();
		return doc;
	}

	private static List<PollOutcome> mine(List<PollOutcome> outcomes, UUID runId) {
		return outcomes.stream().filter(o -> runId.equals(switch (o) {
			case PollOutcome.Waiting w -> w.runId();
			case PollOutcome.Completed c -> c.runId();
			case PollOutcome.Finished f -> f.runId();
			case PollOutcome.Lost l -> l.runId();
		})).toList();
	}

	private void expectSubmitAccepted() {
		server.expect(requestTo(BASE + "/internal/v1/document-processes")).andExpect(method(HttpMethod.POST))
			.andRespond(acceptedEcho());
	}

	/** 전송 오류로 접수 응답을 받지 못한 시도(015 QUEUED, T0). */
	private SubmitOutcome.Uncertain uncertainSubmit(Doc doc) {
		server.expect(requestTo(BASE + "/internal/v1/document-processes")).andExpect(method(HttpMethod.POST))
			.andRespond(withException(new IOException("timeout")));
		var uncertain = (SubmitOutcome.Uncertain) runner.submit(doc.documentId(), 1, FileFormat.PDF);
		server.verify();
		server.reset();
		return uncertain;
	}

	private ResponseCreator acceptedEcho() {
		return acceptedEcho(null);
	}

	@SuppressWarnings("unchecked")
	private ResponseCreator acceptedEcho(String requestDisposition) {
		return request -> {
			Map<String, Object> body = jsonMapper.readValue(((MockClientHttpRequest) request).getBodyAsBytes(), Map.class);
			lastSubmitted = body;
			Map<String, Object> accepted = json("02-accepted.json");
			for (String key : List.of("serviceJobId", "attemptNo", "documentId", "contentVersion", "noticeVersionId")) {
				accepted.put(key, body.get(key));
			}
			accepted.put("fileHash", ((Map<String, Object>) body.get("file")).get("sha256"));
			if (requestDisposition != null) {
				accepted.put("requestDisposition", requestDisposition);
			}
			return withStatus(HttpStatus.ACCEPTED).contentType(MediaType.APPLICATION_JSON)
				.body(jsonMapper.writeValueAsBytes(accepted)).createResponse(request);
		};
	}

	private void expectStatus(BodySupplier body) {
		server.expect(requestTo(BASE + "/internal/v1/document-processes/" + AI_JOB)).andExpect(method(HttpMethod.GET))
			.andRespond(request -> withSuccess(body.get(), MediaType.APPLICATION_JSON).createResponse(request));
	}

	private void expectResult(BodySupplier body) {
		server.expect(requestTo(BASE + "/internal/v1/document-processes/" + AI_JOB + "/result"))
			.andExpect(method(HttpMethod.GET))
			.andRespond(request -> withSuccess(body.get(), MediaType.APPLICATION_JSON).createResponse(request));
	}

	private byte[] statusBody(Doc doc, String status, String resultHash) {
		Map<String, Object> body = json("03-status.json");
		correlate(body, doc);
		body.put("status", status);
		if (resultHash == null) {
			body.put("stage", "PARSING");
			body.put("resultAvailable", false);
			body.put("parseResultId", null);
			body.put("resultContentSha256", null);
			body.put("documentStatus", null);
			body.put("resultExpiresAt", null);
		} else {
			body.put("resultContentSha256", resultHash);
		}
		return jsonMapper.writeValueAsBytes(body);
	}

	private byte[] failedStatusBody(Doc doc, String code, boolean retryable) {
		Map<String, Object> body = json("03-status.json");
		correlate(body, doc);
		body.put("status", "FAILED");
		body.put("stage", "DOWNLOADING");
		body.put("resultAvailable", false);
		body.put("parseResultId", null);
		body.put("resultContentSha256", null);
		body.put("documentStatus", null);
		body.put("resultExpiresAt", null);
		body.put("error", Map.of("code", code, "message", code, "stage", "DOWNLOADING", "retryable", retryable,
			"details", Map.of()));
		return jsonMapper.writeValueAsBytes(body);
	}

	private static void correlate(Map<String, Object> body, Doc doc) {
		body.put("serviceJobId", doc.runId.toString());
		body.put("attemptNo", 1);
		body.put("documentId", doc.documentId().toString());
		body.put("noticeVersionId", doc.revisionId().toString());
	}

	private byte[] error(String code, boolean retryable) {
		return jsonMapper.writeValueAsBytes(Map.of("success", false, "error", Map.of("code", code, "message", code,
			"stage", "WRITING_RESULT", "retryable", retryable, "details", Map.of()), "meta", Map.of()));
	}

	/** AI 예시 결과 봉투를 이 테스트의 id로 바꾸고 지문을 다시 계산한다. */
	private final class Envelope {

		@SuppressWarnings("unchecked")
		Map<String, Object> map(Doc doc) {
			String text = new String(fixture("04-result.json"), StandardCharsets.UTF_8)
				.replace(EXAMPLE_SERVICE_JOB, doc.runId.toString())
				.replace(EXAMPLE_DOCUMENT, doc.documentId().toString())
				.replace(EXAMPLE_REVISION, doc.revisionId().toString());
			Map<String, Object> envelope = new LinkedHashMap<>(jsonMapper.readValue(text, Map.class));
			envelope.remove("resultContentSha256");
			envelope.put("resultContentSha256", JsonCanonicalization.sha256Hex(envelope));
			return envelope;
		}

		String hash(Doc doc) {
			return (String) map(doc).get("resultContentSha256");
		}

		byte[] bytes(Doc doc) {
			return jsonMapper.writeValueAsBytes(map(doc));
		}
	}

	private Map<String, Object> run(UUID runId) {
		return jdbc.queryForMap("SELECT run_status, ai_job_id, error_code, next_poll_at, lease_token, completed_at "
			+ "FROM processing_run WHERE id = ?", runId);
	}

	private int attempts(Doc doc) {
		return jdbc.queryForObject("SELECT count(*) FROM processing_run WHERE document_id = ?", Integer.class,
			doc.documentId());
	}

	private Doc storedDocument(String revisionStatus) {
		return document(revisionStatus, true);
	}

	private Doc document(String revisionStatus, boolean stored) {
		UUID opportunityId = IdGenerator.newId();
		String noticeNo = "R26RUN" + UUID.randomUUID().toString().substring(0, 8);
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", opportunityId, noticeNo, Timestamp.from(T0), Timestamp.from(T0), noticeNo);
		UUID revisionId = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, notice_title, schema_version,
			    structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status)
			VALUES (?, ?, 1, '테스트', 'test', 'test', ?, 'cn', '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"RUNNING","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', 'DRAFT')
			""", revisionId, opportunityId, "in-" + revisionId);
		String key = "2026/11/" + IdGenerator.newId() + ".pdf";
		UUID objectId = null;
		if (stored) {
			objectId = IdGenerator.newId();
			jdbc.update("""
				INSERT INTO stored_object (id, storage_uri, content_hash, hash_algorithm, byte_size, mime_type,
				                           storage_status, retention_class)
				VALUES (?, ?, ?, 'SHA-256', ?, 'application/pdf', 'STORED', 'TEST_ONLY_RETENTION')
				""", objectId, "notice-attachments/" + key, SHA, SIZE);
		}
		UUID documentId = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO document (id, opportunity_revision_id, source_document_key, document_role, original_name, source_url,
			                      source_refs_json, download_status, extraction_status, document_status,
			                      stored_object_id, content_hash)
			VALUES (?, ?, 'ntceSpecDocUrl1', 'SPECIFICATION_ATTACHMENT', '규격서.pdf', 'https://www.g2b.go.kr/x',
			        '[]'::jsonb, ?, 'NOT_STARTED', 'ACTIVE', ?, ?)
			""", documentId, revisionId, stored ? "DOWNLOADED" : "PENDING", objectId, stored ? SHA : null);
		if (!"DRAFT".equals(revisionStatus)) {
			jdbc.update("UPDATE opportunity_revision SET revision_status = ?, finalized_at = now() WHERE id = ?",
				revisionStatus, revisionId);
		}
		documents.add(documentId);
		return new Doc(revisionId, documentId, key);
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> json(String name) {
		return new LinkedHashMap<>(jsonMapper.readValue(fixture(name), Map.class));
	}

	private static byte[] fixture(String name) {
		try (InputStream in = NoticeDocumentParseRunnerTest.class.getResourceAsStream("/ai/parse/" + name)) {
			return in.readAllBytes();
		} catch (IOException e) {
			throw new IllegalStateException(e);
		}
	}

	@FunctionalInterface
	private interface BodySupplier {
		byte[] get();
	}

	private static final class Doc {
		private final UUID revisionId;
		private final UUID documentId;
		private final String key;
		private UUID runId;

		Doc(UUID revisionId, UUID documentId, String key) {
			this.revisionId = revisionId;
			this.documentId = documentId;
			this.key = key;
		}

		UUID revisionId() {
			return revisionId;
		}

		UUID documentId() {
			return documentId;
		}

		String key() {
			return key;
		}
	}

	private record Received(UUID runId, VerifiedResult result, Parsed locations) {
	}

	private static final class MutableClock extends Clock {
		private Instant now;

		MutableClock(Instant now) {
			this.now = now;
		}

		void set(Instant instant) {
			this.now = instant;
		}

		@Override
		public ZoneId getZone() {
			return ZoneOffset.UTC;
		}

		@Override
		public Clock withZone(ZoneId zone) {
			return this;
		}

		@Override
		public Instant instant() {
			return now;
		}
	}
}
