package a509.sai42.notice.structuring;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import a509.sai42.integration.ai.structuring.StructuringApiException;
import a509.sai42.integration.ai.structuring.StructuringPostprocessApiClient;
import a509.sai42.notice.structuring.PostprocessRequest.Extraction;
import a509.sai42.notice.structuring.PostprocessRequest.StageInput;
import a509.sai42.notice.structuring.PostprocessRequest.Stages;
import a509.sai42.notice.structuring.PostprocessResponseValidator.Phase;
import a509.sai42.notice.structuring.PostprocessResponseValidator.Validated;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 구조화 실행기 가운데 구간(AI v2 흐름: 준비 → stage1 → 후처리 → (조건부) stage2 → FINAL).
 *
 * <ol>
 *   <li>요청: S1·P로 {@link PostprocessRequestBuilder}가 만든다. 그 뒤 요청은 같고 {@code stages}에 직전 모델 호출(RESPONDED, AI가 준
 *       requestSha256, GMS 응답 원문)만 채운다(계약 표본 normal/01→02→03과 같음).</li>
 *   <li>AI 후처리 호출마다 159에 PREPARED(보낸 바이트 SHA) → SENDING(커밋) → 결과를 남긴다. 보낸 바이트는 다시 직렬화하지 않는다.</li>
 *   <li>응답 검증({@link PostprocessResponseValidator}). PREPARING이면 다음 모델 요청을 {@link StructuringModelRequest#prepare}로 검증해
 *       159 MODEL PREPARED → SENDING → {@link NoticeModelSender}로 그 바이트 그대로 송신 → 결과. FINAL이면 R을 저장·봉인한다.</li>
 *   <li>호출 전마다 임대를 늘린다. 어느 단계든 실패하면 그 사유로 끝낸다({@link Outcome#failed}). 유료 모델 호출(GMS)은 UNKNOWN이어도
 *       다시 보내지 않는다.</li>
 *   <li>지정 공고 복구({@link StructuringRecovery})에서만: 같은 공고 버전의 이전 시도(AI 후처리가 응답하지 못해 닫힌 시도)가 같은 모델 요청
 *       (단계·AI 요청 SHA·송신 SHA)에 끝까지 받은 성공 응답이 있으면 GMS를 다시 부르지 않고 그 응답을 쓴다
 *       ({@link NoticeStructuringCallStore#reusableModelResponse}). 이번 시도에는 MODEL 159 행을 만들지 않고, 원 호출·원 시도 id를 로그에 남긴다.</li>
 *   <li>AI 후처리 호출은 무료이고 같은 요청에 같은 답을 주므로, 응답을 받지 못했거나(연결·시간 초과) 5xx면 같은 바이트로
 *       {@value #POSTPROCESS_RETRIES}번까지 다시 부른다(부를 때마다 159 행을 새로 남긴다). 이미 받은 유료 stage1 결과를 AI 서버의
 *       잠깐의 장애로 버리지 않기 위해서다. 그래도 실패하면 {@value #AI_UNAVAILABLE}로 끝내고, 실행기는 그 바퀴를 멈추고 잠시
 *       쉰다(다른 버전의 시도 횟수를 같은 장애로 소진하지 않게). 4xx는 다시 부르지 않는다.</li>
 * </ol>
 * GMS 송신기({@link NoticeModelSender})·추출 버전({@link StructuringExtractionSource})·AI 후처리 클라이언트가 모두 있어야
 * {@link #available()}이 true다. 또 DB 연결 역할이 159 호출 기록 함수를 실행할 수 있어야 한다({@link NoticeStructuringCallStore#writable()},
 * 배포 권한 스크립트 반영 전에는 false) — 하나라도 빠지면 실행기는 새 시도를 시작하지 않는다(버전당 시도 3회를 소진하지 않게).
 */
@Component
@org.springframework.boot.context.properties.EnableConfigurationProperties(StructuringRecovery.class)
public class PostprocessModelStage implements NoticeStructuringModelStage {

	private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(PostprocessModelStage.class);

	/** 한 시도의 AI 후처리 호출 상한(준비·stage1 뒤·stage2 뒤). */
	static final int MAX_POSTPROCESS_CALLS = 3;
	static final Duration LEASE = Duration.ofMinutes(15);
	/** AI 후처리 호출 한 번이 일시 장애(응답 없음·5xx)일 때 다시 부르는 횟수. */
	static final int POSTPROCESS_RETRIES = 2;
	/** 다시 불러도 AI 후처리가 답하지 않을 때의 실패 사유 접두부(실행기가 이 사유를 보면 그 바퀴를 멈춘다). */
	public static final String AI_UNAVAILABLE = "AI_POSTPROCESS_UNAVAILABLE";
	private static final long[] RETRY_WAIT_MILLIS = {2_000, 5_000};

	/** AI 후처리 호출(보낸 바이트 그대로). */
	@FunctionalInterface
	public interface PostprocessCaller {
		StructuringPostprocessApiClient.Raw call(byte[] body);
	}

	/** 첫 후처리 요청(운영: {@link PostprocessRequestBuilder}). */
	@FunctionalInterface
	public interface RequestFactory {
		PostprocessRequest first(Attempt attempt, Extraction extraction);
	}

	/** 검증한 FINAL로 R 저장·봉인. */
	@FunctionalInterface
	public interface ResultSaver {
		UUID save(UUID revisionId, UUID runId, PostprocessRequest request, Validated validated);
	}

	private final RequestFactory requests;
	private final PostprocessResponseValidator validator;
	private final NoticeStructuringCallStore calls;
	private final PostprocessCaller postprocess;
	private final NoticeModelSender sender;
	private final StructuringExtractionSource extraction;
	private final ResultSaver saver;
	private final JsonMapper json;
	private final Clock clock;
	// 지정 공고 1건 복구(고정 추출 버전, stage1 새 호출 없음). 운영 빈은 설정에서 받는다
	StructuringRecovery recovery = StructuringRecovery.NONE;
	// 다시 부르기 전 기다림(시험에서는 기다리지 않게 바꾼다)
	java.util.function.LongConsumer retryWait = millis -> {
		try {
			Thread.sleep(millis);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	};

	@Autowired
	public PostprocessModelStage(PostprocessRequestBuilder builder, PostprocessResponseValidator validator,
		NoticeStructuringCallStore calls, ObjectProvider<StructuringPostprocessApiClient> client,
		ObjectProvider<NoticeModelSender> sender, ObjectProvider<StructuringExtractionSource> extraction,
		PostprocessResultStore results, JsonMapper json, Clock clock, StructuringRecovery recovery) {
		this((attempt, versions) -> builder.build(attempt.revisionId(), attempt.inputSelectionId(),
				attempt.runId().toString(), versions), validator, calls, Optional.ofNullable(client.getIfAvailable())
				.<PostprocessCaller>map(c -> c::postprocessBytes).orElse(null), sender.getIfAvailable(),
			extraction.getIfAvailable(), (rev, run, request, validated) -> results.store(rev, run, request, validated).resultSetId(),
			json, clock);
		this.recovery = recovery == null ? StructuringRecovery.NONE : recovery;
	}

	/** 부품을 직접 넘기는 생성자(시험용). null인 부품이 있으면 {@link #available()}이 false다. */
	PostprocessModelStage(RequestFactory requests, PostprocessResponseValidator validator,
		NoticeStructuringCallStore calls, PostprocessCaller postprocess, NoticeModelSender sender,
		StructuringExtractionSource extraction, ResultSaver saver, JsonMapper json, Clock clock) {
		this.requests = requests;
		this.validator = validator;
		this.calls = calls;
		this.postprocess = postprocess;
		this.sender = sender;
		this.extraction = extraction;
		this.saver = saver;
		this.json = json;
		this.clock = clock;
	}

	@Override
	public boolean available() {
		// 부품이 있고, 159 호출 기록 함수를 실행할 권한이 있고(없으면 시도 횟수만 소진), AI 스펙이 읽힐 때만
		return postprocess != null && sender != null && extraction != null && calls.writable() && extraction.current().isPresent();
	}

	@Override
	public Outcome run(Attempt attempt) {
		NoticeStructuringCallStore.requireNoActiveTransaction();
		// 복구 대상 버전은 보관 응답을 만든 추출 버전으로 고정한다(기본 스펙이 바뀌어도 요청 SHA가 같게)
		Optional<Extraction> pinned = recovery.pinnedFor(attempt.revisionId());
		Optional<Extraction> versions = pinned.isPresent() ? pinned
			: extraction == null ? Optional.empty() : extraction.current();
		if (postprocess == null || sender == null || versions.isEmpty()) {
			return Outcome.failed("MODEL_STAGE_UNAVAILABLE");
		}
		PostprocessRequest request;
		try {
			request = requests.first(attempt, versions.get());
		} catch (PostprocessRequestBuilder.NotBuildable e) {
			return Outcome.failed("REQUEST_NOT_BUILDABLE:" + e.code());
		}
		for (int i = 0; i < MAX_POSTPROCESS_CALLS; i++) {
			if (!calls.extendLease(attempt.runId(), attempt.lease(), LEASE, clock.instant())) {
				return Outcome.failed("LEASE_LOST");
			}
			byte[] body = json.writeValueAsBytes(request);
			JsonNode response = null;
			for (int tries = 0; response == null; tries++) {
				UUID postCall = calls.prepareAiPostprocess(attempt.runId(), attempt.lease(), body);
				calls.markSending(postCall, attempt.lease());
				try {
					StructuringPostprocessApiClient.Raw raw = postprocess.call(body);
					NoticeStructuringCallStore.Result recorded = responded(raw.httpStatus(), raw.body(),
						raw.tree().path("responsePhase").asString(null));
					calls.recordResult(postCall, attempt.lease(), recorded);
					if (!"RESPONDED".equals(recorded.status())) {
						// 보관 상한을 넘어 불완전(UNKNOWN)으로 남긴 응답은 쓰지 않는다
						return Outcome.failed("AI_POSTPROCESS_" + recorded.errorCode());
					}
					response = raw.tree();
				} catch (StructuringApiException e) {
					calls.recordResult(postCall, attempt.lease(), failure(e.httpStatus(), e.code(), e.retryable()));
					boolean transientFailure = e.httpStatus() == null || e.httpStatus() >= 500;
					if (!transientFailure) {
						return Outcome.failed("AI_POSTPROCESS_ERROR:" + e.code());
					}
					if (tries >= POSTPROCESS_RETRIES) {
						return Outcome.failed(AI_UNAVAILABLE + ":" + e.code());
					}
					retryWait.accept(RETRY_WAIT_MILLIS[Math.min(tries, RETRY_WAIT_MILLIS.length - 1)]);
					if (!calls.extendLease(attempt.runId(), attempt.lease(), LEASE, clock.instant())) {
						return Outcome.failed("LEASE_LOST");
					}
				}
			}
			Validated validated;
			try {
				validated = validator.validate(request, response);
			} catch (PostprocessResponseValidator.Rejected e) {
				return Outcome.failed("AI_POSTPROCESS_REJECTED:" + e.code());
			}
			if (validated.phase() == Phase.FINAL) {
				try {
					return Outcome.finished(saver.save(attempt.revisionId(), attempt.runId(), request, validated), response);
				} catch (PostprocessResponseValidator.Rejected e) {
					return Outcome.failed("RESULT_REJECTED:" + e.code());
				}
			}
			StructuringModelRequest model;
			try {
				model = StructuringModelRequest.prepare(validated.nextModelRequest());
			} catch (StructuringModelRequest.NotSendable e) {
				return Outcome.failed("MODEL_REQUEST_NOT_SENDABLE:" + e.code());
			}
			if (!calls.extendLease(attempt.runId(), attempt.lease(), LEASE, clock.instant())) {
				return Outcome.failed("LEASE_LOST");
			}
			byte[] modelBody;
			// 재사용은 지정 공고 복구에서만(BE3 P2 ②). 일반 경로는 지금처럼 새 시도가 GMS를 다시 불러 다른 출력을 받을 기회를 둔다
			Optional<NoticeStructuringCallStore.Reused> reused = pinned.isPresent()
				? calls.reusableModelResponse(attempt.revisionId(), attempt.runId(), model) : Optional.empty();
			if (pinned.isPresent() && "stage1".equals(model.stage()) && reused.isEmpty()) {
				// 복구는 stage1을 새로 사지 않는다: 요청 SHA가 보관 응답과 다르거나 보관 응답을 쓸 수 없으면 보내지 않고 끝낸다
				return Outcome.failed(StructuringRecovery.STAGE1_NOT_REUSABLE);
			}
			if (reused.isPresent()) {
				modelBody = reused.get().body();
				// 이 시도의 R이 어느 유료 응답에서 나왔는지 사후 감사용(BE3 P3)
				log.info("구조화 모델 응답 재사용(GMS 호출 없음) revisionId={} runId={} stage={} sourceCallId={} sourceRunId={}",
					attempt.revisionId(), attempt.runId(), model.stage(), reused.get().callId(), reused.get().runId());
			} else {
				UUID modelCall = calls.prepareModel(attempt.runId(), attempt.lease(), model);
				calls.markSending(modelCall, attempt.lease());
				NoticeModelSender.Reply reply = sender.send(model);
				NoticeStructuringCallStore.Result modelRecorded = record(reply);
				calls.recordResult(modelCall, attempt.lease(), modelRecorded);
				if (!"RESPONDED".equals(modelRecorded.status())) {
					// 응답 없음·실패·보관 상한 초과(UNKNOWN으로 남김)는 후처리에 넘기지 않는다. 다시 보내지 않는다
					return Outcome.failed("MODEL_" + modelRecorded.status()
						+ (modelRecorded.errorCode() == null ? "" : ":" + modelRecorded.errorCode()));
				}
				modelBody = reply.body();
			}
			JsonNode modelResponse = rawJson(json, modelBody);
			if (modelResponse == null) {
				return Outcome.failed("MODEL_RESPONSE_INVALID");
			}
			request = withStage(request, model.stage(), new StageInput("RESPONDED", null, model.requestSha256(), modelResponse));
		}
		return Outcome.failed("POSTPROCESS_NOT_FINAL");
	}

	/**
	 * GMS 응답 바이트를 다음 후처리 요청에 <b>받은 그대로</b> 싣는 노드. JSON 객체 하나(뒤에 다른 값 없음)인지 먼저 확인하고, 직렬화할
	 * 때는 원문 문자열을 그대로 쓴다(Map·트리로 읽었다 다시 쓰면 큰 수·소수 표기가 바뀔 수 있다). 객체가 아니면 null.
	 */
	static JsonNode rawJson(JsonMapper json, byte[] body) {
		if (body == null) {
			return null;
		}
		try {
			JsonNode parsed = json.reader().with(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
				.readTree(body);
			if (parsed == null || !parsed.isObject()) {
				return null;
			}
		} catch (RuntimeException e) {
			return null;
		}
		return json.getNodeFactory().rawValueNode(new tools.jackson.databind.util.RawValue(
			new String(body, java.nio.charset.StandardCharsets.UTF_8)));
	}

	static PostprocessRequest withStage(PostprocessRequest r, String stage, StageInput input) {
		Stages stages = "stage1".equals(stage) ? new Stages(input, r.stages().stage2())
			: new Stages(r.stages().stage1(), input);
		return new PostprocessRequest(r.requestId(), r.postprocessSchemaMajor(), r.noticeVersionId(), r.structuringAttemptId(),
			r.extraction(), r.requestedAreas(), r.sourceScope(), r.sourceManifest(), r.blocks(), stages, r.requestedInputs());
	}

	/** 다 받은 응답. 상한을 넘으면 잘라 남기고 UNKNOWN(complete false). */
	private static NoticeStructuringCallStore.Result responded(int httpStatus, byte[] body, String phase) {
		if (body.length > NoticeStructuringCallStore.RESPONSE_MAX_BYTES) {
			return new NoticeStructuringCallStore.Result("UNKNOWN", httpStatus,
				java.util.Arrays.copyOf(body, NoticeStructuringCallStore.RESPONSE_MAX_BYTES), (long) body.length, false, phase,
				"RESPONSE_TOO_LARGE", null, null, null, null, null);
		}
		return new NoticeStructuringCallStore.Result("RESPONDED", httpStatus, body, (long) body.length, true, phase, null, null,
			null, null, null, null);
	}

	/** 호출 실패: 4xx는 FAILED(처리되지 않음이 확실), 상태 없음(연결·시간 초과)·5xx는 UNKNOWN. */
	private static NoticeStructuringCallStore.Result failure(Integer httpStatus, String code, Boolean retryable) {
		String status = httpStatus != null && httpStatus >= 400 && httpStatus < 500 ? "FAILED" : "UNKNOWN";
		return new NoticeStructuringCallStore.Result(status, httpStatus, null, null, null, null, code, retryable, null, null, null,
			null);
	}

	/**
	 * 모델 응답 → 159 결과. 받은 바이트(불완전하면 접두부)·관측 크기·완전 수신 여부를 결과와 관계없이 남긴다(AI 리뷰 P2).
	 * RESPONDED는 끝까지 받은 응답만이다. 159 제약: 보관 본문 길이 ≤ 관측 크기, complete면 본문 길이 = 관측 크기 ≤ 상한.
	 */
	static NoticeStructuringCallStore.Result record(NoticeModelSender.Reply r) {
		byte[] body = r.body();
		boolean truncated = body != null && body.length > NoticeStructuringCallStore.RESPONSE_MAX_BYTES;
		Long observed = r.observedBytes() != null ? r.observedBytes() : body == null ? null : (long) body.length;
		if (body != null && observed < body.length) {
			observed = (long) body.length;
		}
		if (truncated) {
			body = java.util.Arrays.copyOf(body, NoticeStructuringCallStore.RESPONSE_MAX_BYTES);
		}
		boolean whole = !truncated && body != null && observed == body.length && !Boolean.FALSE.equals(r.complete());
		Boolean complete = body == null && r.complete() == null ? null : whole;
		if ("RESPONDED".equals(r.status()) && whole) {
			return new NoticeStructuringCallStore.Result("RESPONDED", r.httpStatus(), body, observed, true, null, null, null,
				r.providerRequestId(), r.modelName(), r.inputTokens(), r.outputTokens());
		}
		String status = "FAILED".equals(r.status()) ? "FAILED" : "UNKNOWN";
		String code = r.errorCode() != null ? r.errorCode() : truncated ? "RESPONSE_TOO_LARGE"
			: "RESPONDED".equals(r.status()) ? "RESPONSE_INCOMPLETE" : "MODEL_" + status;
		return new NoticeStructuringCallStore.Result(status, r.httpStatus(), body, observed, complete, null, code, null,
			r.providerRequestId(), r.modelName(), r.inputTokens(), r.outputTokens());
	}
}
