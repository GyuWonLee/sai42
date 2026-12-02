package a509.sai42.notice.parse;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import a509.sai42.integration.ai.parse.DocumentParseApiClient;
import a509.sai42.integration.ai.parse.DocumentParseApiException;
import a509.sai42.integration.ai.parse.DocumentProcessContract.Accepted;
import a509.sai42.integration.ai.parse.DocumentProcessContract.DocumentDomain;
import a509.sai42.integration.ai.parse.DocumentProcessContract.DocumentStatus;
import a509.sai42.integration.ai.parse.DocumentProcessContract.FileFormat;
import a509.sai42.integration.ai.parse.DocumentProcessContract.FileRef;
import a509.sai42.integration.ai.parse.DocumentProcessContract.Request;
import a509.sai42.integration.ai.parse.DocumentProcessContract.Status;
import a509.sai42.integration.ai.parse.DocumentProcessProgress;
import a509.sai42.integration.ai.parse.DocumentProcessProgress.Decision;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.Correlation;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.VerifiedResult;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.Violation;
import a509.sai42.integration.ai.parse.ParsedDocumentLocations;
import a509.sai42.integration.ai.parse.ParsedDocumentLocations.Parsed;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StorageArea;
import a509.sai42.notice.attachment.NoticeAttachmentStorageLocation;
import a509.sai42.notice.quality.DocumentProcessingRunRecorder;
import a509.sai42.notice.quality.DocumentProcessingRunRecorder.ClaimedPoll;
import a509.sai42.notice.quality.DocumentProcessingRunRecorder.OpenAttempt;
import a509.sai42.notice.quality.DocumentProcessingRunRecorder.Started;
import a509.sai42.notice.quality.DocumentProcessingRunRecorder.Terminal;
import tools.jackson.databind.json.JsonMapper;

/**
 * 공고 문서 AI 파싱 접수·상태 조회 실행기. 006 저장 문서 → 서명 URL → 015 시도 → AI 접수 → 폴링 → 결과 검증 → 수신자.
 *
 * <ul>
 *   <li>기본 비활성. {@link NoticeDocumentParseConfiguration}이 명시 설정과 지정 DRAFT 버전으로 제한 개방한다.
 *       {@code contentVersion}은 003 revision_no, 신고 형식은 파일명 확장자를 쓰며 실제 형식은 AI가 판정한다.</li>
 *   <li>외부 호출(서명 URL 발급·AI HTTP)은 트랜잭션 밖에서만 한다. 015 기록은 기록기의 짧은 트랜잭션이다.</li>
 *   <li>대상: 006 DOWNLOADED·ACTIVE, 007 STORED, 소속 003 DRAFT, 006·007 해시 일치. 같은 문서에 끝나지 않은 시도가 있으면 새로 만들지 않는다.</li>
 *   <li><b>재시도 판단을 하지 않는다</b>: AI가 FAILED(retryable=true 포함)를 주면 015를 FAILED로 닫고 끝낸다. 새 시도(새 015 행)는 정책 합의 뒤
 *       호출자가 다시 {@link #submit}한다. 같은 작업의 상태를 다시 조회하는 것(전송 오류·처리 중·결과 미완료)은 새 시도가 아니다.</li>
 *   <li>015 SUCCEEDED는 검증된 결과를 수신자가 받은 뒤에만. AI 결과 만료는 FAILED({@code RESULT_EXPIRED}), 응답 대조 실패는
 *       FAILED({@value #AI_RESPONSE_REJECTED}).</li>
 *   <li>접수 응답을 확인하지 못한 QUEUED 시도(전송 오류·접수 도중 중단)는 {@code submitTimeout}이 지난 뒤 다음 {@link #submit}이
 *       새 시도 대신 같은 serviceJobId·attemptNo·내용으로 다시 보내 aiJobId를 되찾는다(EXISTING_JOB 또는 CREATED). 다시 접수되지 않는
 *       문서의 시도는 {@link #closeUnconfirmedSubmissions}가 FAILED({@value #AI_SUBMIT_UNCONFIRMED})로 닫는다.</li>
 *   <li>서명 URL은 저장·로그·015에 남기지 않는다.</li>
 * </ul>
 */
public class NoticeDocumentParseRunner {

	/** AI 응답이 요청·015 기록과 맞지 않거나 형식이 틀려 받지 않음(BE2 분류). */
	public static final String AI_RESPONSE_REJECTED = "AI_RESPONSE_REJECTED";
	/** 접수 응답을 {@code submitTimeout} 안에 확인하지 못해 시도를 닫음(BE2 분류). AI에는 작업이 남아 있을 수 있다. */
	public static final String AI_SUBMIT_UNCONFIRMED = "AI_SUBMIT_UNCONFIRMED";
	private static final String AI_JOB_NOT_COMPLETED = "AI_JOB_NOT_COMPLETED";
	/** 결과가 기존 결과와 충돌하거나 입력 식별이 맞지 않아 저장하지 않음(BE2 분류, 재시도 불가). */
	public static final String PARSE_RESULT_REJECTED = "PARSE_RESULT_REJECTED";

	private final DocumentProcessingRunRecorder recorder;
	private final JdbcTemplate jdbc;
	private final FileStorage storage;
	private final DocumentParseApiClient client;
	private final JsonMapper jsonMapper;
	private final ParseResultSink sink;
	private final NoticeDocumentParseSettings settings;
	private final Clock clock;

	public NoticeDocumentParseRunner(DocumentProcessingRunRecorder recorder, JdbcTemplate jdbc, FileStorage storage,
		DocumentParseApiClient client, JsonMapper jsonMapper, ParseResultSink sink, NoticeDocumentParseSettings settings,
		Clock clock) {
		this.recorder = Objects.requireNonNull(recorder, "recorder");
		this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
		this.storage = Objects.requireNonNull(storage, "storage");
		this.client = Objects.requireNonNull(client, "client");
		this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
		this.sink = Objects.requireNonNull(sink, "sink");
		this.settings = Objects.requireNonNull(settings, "settings");
		this.clock = Objects.requireNonNull(clock, "clock");
	}

	/** 저장된 공고 문서 한 건을 AI에 접수한다(DRAFT만). */
	public SubmitOutcome submit(UUID documentId, long contentVersion, FileFormat fileFormat) {
		return submit(documentId, contentVersion, fileFormat, false);
	}

	/**
	 * @param allowFinalized true면 소속 003이 FINALIZED여도 접수한다(확정 공고 모드). 파싱은 003 확정 내용을 바꾸지 않고,
	 *                       006 extraction_status·현재 파싱 선택은 결과 저장 DB 함수만 바꾼다
	 */
	public SubmitOutcome submit(UUID documentId, long contentVersion, FileFormat fileFormat, boolean allowFinalized) {
		Objects.requireNonNull(documentId, "documentId");
		Objects.requireNonNull(fileFormat, "fileFormat");
		requireNoActiveTransaction("AI 파싱 접수");
		Optional<Target> found = loadTarget(documentId);
		if (found.isEmpty()) {
			return new SubmitOutcome.Skipped(documentId, SkipReason.NOT_STORED);
		}
		Target target = found.get();
		if (!"DRAFT".equals(target.revisionStatus()) && !(allowFinalized && "FINALIZED".equals(target.revisionStatus()))) {
			return new SubmitOutcome.Skipped(documentId, SkipReason.NOT_DRAFT);
		}
		if (!target.documentHash().equals(target.objectHash())) {
			return new SubmitOutcome.Skipped(documentId, SkipReason.HASH_MISMATCH);
		}
		Optional<String> key = NoticeAttachmentStorageLocation.keyOf(target.storageUri());
		if (key.isEmpty()) {
			return new SubmitOutcome.Skipped(documentId, SkipReason.STORAGE_URI_UNKNOWN);
		}
		Instant now = clock.instant();
		Optional<OpenAttempt> resend = recorder.findOpenAttempt(documentId);
		if (resend.isPresent()) {
			OpenAttempt open = resend.get();
			if (!open.unconfirmed() || open.createdAt().plus(settings.submitTimeout()).isAfter(now)) {
				return new SubmitOutcome.Skipped(documentId, SkipReason.OPEN_ATTEMPT);
			}
			if (open.contentVersion() != contentVersion || !open.fileHash().equals(target.objectHash())
				|| !open.revisionId().equals(target.revisionId())) {
				// 내용이 바뀌어 같은 키로 보낼 수 없다(AI 409 IDEMPOTENCY_KEY_REUSED). 이전 시도를 닫고 새 시도로 접수한다
				recorder.finish(open.runId(), Terminal.FAILED, now, AI_SUBMIT_UNCONFIRMED,
					"접수 응답 미확인 상태에서 문서 내용이 바뀌어 같은 키로 다시 보내지 않았습니다.");
				resend = Optional.empty();
			}
		}
		FileRef file;
		try {
			URI url = storage.createSignedReadUrl(StorageArea.NOTICE_ATTACHMENTS, key.get(), settings.signedUrlTtl());
			file = new FileRef(url.toString(), now.plus(settings.signedUrlTtl()), fileFormat, target.originalName(),
				target.byteSize(), target.objectHash());
		} catch (IllegalArgumentException e) {
			return new SubmitOutcome.Skipped(documentId, SkipReason.INVALID_FILE_REF);
		}

		UUID runId;
		int attemptNo;
		if (resend.isPresent()) {
			// 같은 serviceJobId·attemptNo·내용으로 다시 보낸다. 서명 URL·expiresAt은 요청 해시에서 빠지므로 새 URL을 넣어도 된다.
			// 처음 요청이 닿았으면 EXISTING_JOB으로 aiJobId를 되찾고, 안 닿았으면 CREATED로 새 URL과 함께 접수된다(AI 회신 11-04)
			runId = resend.get().runId();
			attemptNo = resend.get().attemptNo();
		} else {
			Started started = recorder.start(target.revisionId(), documentId, contentVersion, target.objectHash(),
				settings.policyVersion(), now);
			runId = started.runId();
			attemptNo = started.attemptNo();
		}
		Request request = Request.notice(runId.toString(), attemptNo, documentId.toString(), contentVersion,
			target.revisionId().toString(), file);
		Accepted accepted;
		try {
			accepted = client.submit(request);
		} catch (DocumentParseApiException e) {
			if (DocumentParseApiException.TRANSPORT_ERROR.equals(e.code())) {
				// 접수 여부를 알 수 없다. 015는 QUEUED로 두고, submitTimeout 뒤 다음 submit이 같은 키로 다시 보낸다
				return new SubmitOutcome.Uncertain(runId, attemptNo);
			}
			recorder.finish(runId, Terminal.FAILED, clock.instant(), e.code(), e.getMessage());
			return new SubmitOutcome.Rejected(runId, attemptNo, e.code(), e.retryable());
		} catch (Violation e) {
			recorder.finish(runId, Terminal.FAILED, clock.instant(), AI_RESPONSE_REJECTED, e.getMessage());
			return new SubmitOutcome.Rejected(runId, attemptNo, AI_RESPONSE_REJECTED, null);
		}
		Instant acceptedAt = clock.instant();
		boolean resent = resend.isPresent();
		if (!recorder.markProcessing(runId, accepted.aiJobId(), acceptedAt, acceptedAt.plus(settings.pollInterval()))) {
			// 다른 실행기가 같은 키로 다시 보내 먼저 기록했으면 같은 작업이다. 아니면 그 사이 시도가 닫혔다
			boolean recordedElsewhere = recorder.findOpenAttempt(documentId)
				.filter(o -> o.runId().equals(runId) && accepted.aiJobId().equals(o.aiJobId())).isPresent();
			if (!recordedElsewhere) {
				return new SubmitOutcome.Abandoned(runId, attemptNo, accepted.aiJobId());
			}
		}
		return new SubmitOutcome.Submitted(runId, attemptNo, accepted.aiJobId(),
			DocumentProcessProgress.isNewExecution(accepted), resent);
	}

	/**
	 * 접수 응답을 확인하지 못한 채 {@code olderThan}이 지난 015 QUEUED 시도를 최대 {@code limit}건
	 * FAILED({@value #AI_SUBMIT_UNCONFIRMED})로 닫는다. 보통은 다음 {@link #submit}이 같은 키로 다시 보내 되찾으므로, 이것은 다시 접수되지
	 * 않는 문서의 시도를 정리하는 최후 수단이다. 재전송 기회를 남기도록 {@code olderThan}은 {@code submitTimeout}보다 길어야 한다.
	 * AI에는 작업이 남아 있을 수 있다(취소하지 않음).
	 *
	 * @return 닫은 015 행 id
	 */
	public List<UUID> closeUnconfirmedSubmissions(Duration olderThan, int limit) {
		return closeUnconfirmedSubmissions(olderThan, limit, null);
	}

	public List<UUID> closeUnconfirmedSubmissions(Duration olderThan, int limit, UUID revisionId) {
		Objects.requireNonNull(olderThan, "olderThan");
		if (olderThan.compareTo(settings.submitTimeout()) <= 0) {
			throw new IllegalArgumentException("olderThan은 submitTimeout보다 길어야 합니다.");
		}
		Instant now = clock.instant();
		return recorder.failUnconfirmedSubmissions(now.minus(olderThan), now, AI_SUBMIT_UNCONFIRMED,
			"접수 응답을 " + olderThan + " 동안 확인하지 못했습니다.", limit, revisionId);
	}

	/** 조회 시각이 된 접수 건을 최대 {@code limit}건 점유해 상태를 조회하고 다음 동작을 처리한다. */
	public List<PollOutcome> pollDue(int limit) {
		return pollDue(limit, null);
	}

	public List<PollOutcome> pollDue(int limit, UUID revisionId) {
		requireNoActiveTransaction("AI 파싱 상태 조회");
		List<PollOutcome> outcomes = new ArrayList<>();
		for (ClaimedPoll claimed : recorder.claimDuePolls(clock.instant(), settings.leaseDuration(), limit, revisionId)) {
			outcomes.add(pollOne(claimed));
		}
		return List.copyOf(outcomes);
	}

	private PollOutcome pollOne(ClaimedPoll claimed) {
		Correlation expected = new Correlation(claimed.runId().toString(), claimed.attemptNo(), DocumentDomain.NOTICE,
			claimed.documentId().toString(), claimed.contentVersion(), claimed.revisionId().toString(),
			claimed.fileHash());
		try {
			Status status = client.status(expected, claimed.aiJobId());
			Decision decision = DocumentProcessProgress.decide(status);
			return switch (decision.action()) {
				case POLL -> waitAgain(claimed, status.status().name());
				case FETCH_RESULT -> fetchResult(claimed, expected, status);
				case RESULT_EXPIRED, FINISH_FAILED, FINISH_CANCELLED -> finish(claimed, Terminal.valueOf(decision.terminal()),
					decision.errorCode(), decision.retryableHint(), "AI 작업 상태: " + status.status());
			};
		} catch (DocumentParseApiException e) {
			if (DocumentProcessProgress.RESULT_EXPIRED.equals(e.code())) {
				return finish(claimed, Terminal.FAILED, DocumentProcessProgress.RESULT_EXPIRED, e.retryable(), e.getMessage());
			}
			if (DocumentParseApiException.TRANSPORT_ERROR.equals(e.code()) || AI_JOB_NOT_COMPLETED.equals(e.code())
				|| Boolean.TRUE.equals(e.retryable())) {
				// 같은 작업을 다시 조회할 뿐 새 시도가 아니다
				return waitAgain(claimed, e.code());
			}
			return finish(claimed, Terminal.FAILED, e.code(), e.retryable(), e.getMessage());
		} catch (Violation e) {
			return finish(claimed, Terminal.FAILED, AI_RESPONSE_REJECTED, null, e.getMessage());
		}
	}

	private PollOutcome fetchResult(ClaimedPoll claimed, Correlation expected, Status status) {
		byte[] raw = client.resultBytes(claimed.aiJobId());
		VerifiedResult verified = DocumentProcessVerifier.verifyResult(expected, status, raw, jsonMapper);
		Parsed locations = ParsedDocumentLocations.read(verified, jsonMapper);
		try {
			sink.accept(claimed.runId(), verified, locations);
		} catch (NoticeParseResultStore.ParseResultConflictException
				 | NoticeParseResultStore.ParseInputMismatchException e) {
			// 재시도해도 같은 결과다: 쓰기 없이 015를 FAILED로 닫고, 현재 P가 없으면 006도 FAILED
			return finish(claimed, Terminal.FAILED, PARSE_RESULT_REJECTED, false, e.getMessage());
		} catch (RuntimeException e) {
			// 보존 실패는 BE2 쪽 문제다. 015는 PROCESSING으로 두고 다음 폴링에서 결과를 다시 받는다
			return waitAgain(claimed, "RESULT_SINK_FAILED");
		}
		if (!recorder.finish(claimed.runId(), Terminal.SUCCEEDED, clock.instant(), null, null)) {
			return new PollOutcome.Lost(claimed.runId());
		}
		return new PollOutcome.Completed(claimed.runId(), verified.parseResultId(), verified.documentStatus());
	}

	private PollOutcome waitAgain(ClaimedPoll claimed, String reason) {
		Instant next = clock.instant().plus(settings.pollInterval());
		if (!recorder.reschedulePoll(claimed.runId(), claimed.leaseToken(), next)) {
			return new PollOutcome.Lost(claimed.runId());
		}
		return new PollOutcome.Waiting(claimed.runId(), reason, next);
	}

	private PollOutcome finish(ClaimedPoll claimed, Terminal terminal, String errorCode, Boolean retryableHint,
		String message) {
		if (!recorder.finish(claimed.runId(), terminal, clock.instant(), errorCode, terminal == Terminal.SUCCEEDED ? null
			: message)) {
			return new PollOutcome.Lost(claimed.runId());
		}
		if (terminal == Terminal.FAILED) {
			// P 없이 끝난 시도: 현재 P가 없을 때만 006을 FAILED/UNSUPPORTED_FORMAT로(DB-03 1부 2.6). 실패해도 015 종료는 유지
			try {
				sink.recordOutcome(claimed.runId(), "UNSUPPORTED_FORMAT".equals(errorCode) ? "UNSUPPORTED_FORMAT" : "FAILED");
			} catch (RuntimeException e) {
				// 006 집계는 다음 결과·재처리 때 다시 맞춰진다
			}
		}
		return new PollOutcome.Finished(claimed.runId(), terminal, errorCode, retryableHint);
	}

	private Optional<Target> loadTarget(UUID documentId) {
		List<Target> rows = jdbc.query("""
			SELECT d.opportunity_revision_id, d.original_name, d.content_hash AS document_hash, o.storage_uri,
			       o.byte_size, o.content_hash AS object_hash, r.revision_status
			FROM document d
			JOIN stored_object o ON o.id = d.stored_object_id
			JOIN opportunity_revision r ON r.id = d.opportunity_revision_id
			WHERE d.id = ? AND d.download_status = 'DOWNLOADED' AND d.document_status = 'ACTIVE'
			  AND o.storage_status = 'STORED' AND o.storage_uri IS NOT NULL AND d.content_hash IS NOT NULL
			""", (rs, n) -> new Target(rs.getObject("opportunity_revision_id", UUID.class), rs.getString("original_name"),
			rs.getString("document_hash"), rs.getString("storage_uri"), rs.getLong("byte_size"),
			rs.getString("object_hash"), rs.getString("revision_status")), documentId);
		return rows.stream().findFirst();
	}

	private static void requireNoActiveTransaction(String operation) {
		if (TransactionSynchronizationManager.isActualTransactionActive()) {
			throw new IllegalStateException(operation + "은(는) 외부 호출을 하므로 트랜잭션 밖에서만 실행합니다.");
		}
	}

	private record Target(UUID revisionId, String originalName, String documentHash, String storageUri, long byteSize,
						  String objectHash, String revisionStatus) {
	}

	public enum SkipReason {
		/** 006 DOWNLOADED·ACTIVE + 007 STORED가 아님 */
		NOT_STORED,
		/** 소속 003이 DRAFT가 아님(FINALIZED 003에 후속 AI 결과 추가 금지) */
		NOT_DRAFT,
		/** 006 content_hash와 007 content_hash가 다름 */
		HASH_MISMATCH,
		/** 007 storage_uri에서 저장 키를 읽지 못함 */
		STORAGE_URI_UNKNOWN,
		/** 같은 문서에 끝나지 않은 시도(QUEUED·PROCESSING)가 있음 */
		OPEN_ATTEMPT,
		/** 파일명·크기 등이 AI 요청 형식에 맞지 않음 */
		INVALID_FILE_REF
	}

	public sealed interface SubmitOutcome {

		/** 015 시도를 만들지 않음 */
		record Skipped(UUID documentId, SkipReason reason) implements SubmitOutcome {
		}

		/**
		 * 접수됨. {@code newExecution}이 false면 기존 작업(EXISTING_JOB). {@code resent}가 true면 응답 미확인 시도를 같은 키로 다시 보낸
		 * 것(새 015 행 없음)
		 */
		record Submitted(UUID runId, int attemptNo, String aiJobId, boolean newExecution, boolean resent)
			implements SubmitOutcome {
		}

		/** AI 오류 응답·응답 대조 실패로 015 FAILED. {@code retryableHint}는 정보 */
		record Rejected(UUID runId, int attemptNo, String errorCode, Boolean retryableHint) implements SubmitOutcome {
		}

		/** 전송 오류로 접수 여부 불명. 015는 QUEUED(submitTimeout 뒤 다음 submit이 같은 키로 다시 보낸다) */
		record Uncertain(UUID runId, int attemptNo) implements SubmitOutcome {
		}

		/** AI는 접수했지만 그 전에 015 시도가 닫혀 있었음(AI_SUBMIT_UNCONFIRMED). AI 작업은 조회하지 않는다 */
		record Abandoned(UUID runId, int attemptNo, String aiJobId) implements SubmitOutcome {
		}
	}

	public sealed interface PollOutcome {

		/** 아직 끝나지 않음. 다음 조회 시각으로 재예약 */
		record Waiting(UUID runId, String reason, Instant nextPollAt) implements PollOutcome {
		}

		/** 결과 검증·수신 후 015 SUCCEEDED. 문서 결과 상태는 작업 상태와 별개 */
		record Completed(UUID runId, String parseResultId, DocumentStatus documentStatus) implements PollOutcome {
		}

		/** 015 FAILED·CANCELLED로 종료 */
		record Finished(UUID runId, Terminal terminal, String errorCode, Boolean retryableHint) implements PollOutcome {
		}

		/** 점유를 잃었거나 다른 쪽이 먼저 종료함(아무것도 바꾸지 않음) */
		record Lost(UUID runId) implements PollOutcome {
		}
	}
}
