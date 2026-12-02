package a509.sai42.analysis.worker;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import a509.sai42.analysis.input.NoticeFixedInputSource;
import a509.sai42.analysis.input.NoticeStructuredLimitSource;
import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.llm.api.RecordedChatCalls;
import a509.sai42.analysis.llm.application.AssessmentResultMapper;
import a509.sai42.analysis.llm.application.ThreeStageAssessmentService;
import a509.sai42.analysis.llm.client.GmsChatCompletionClient;
import a509.sai42.analysis.llm.client.GmsDocumentExtractionClient;
import a509.sai42.analysis.llm.client.LedgerRecordedChatCalls;
import a509.sai42.analysis.llm.persistence.LedgerCallAdapter;
import a509.sai42.analysis.llm.persistence.LedgerCallRegistrar;
import a509.sai42.analysis.result.AnalysisResultPersistence;
import a509.sai42.analysis.taskfit.TaskFitAssessmentStage;
import a509.sai42.analysis.worker.AnalysisExecutionPipeline.Draft;
import a509.sai42.analysis.worker.AnalysisExecutionPipeline.Stage;
import a509.sai42.analysis.worker.AnalysisItemClaimRepository.Claim;

/**
 * 운영 {@link LlmAnalysisExecutionPipeline.Bindings}(11-11, 체크리스트 §2 ⑤). 이미 만든 부품을 잇는다:
 * <ul>
 *   <li>입력 고정: BE2 고정 입력 포트(분석 공고 버전 그대로, 신청 단위의 부모 채택은 포트가 읽음) + 정형 제한 포트 → {@link AnalysisInputFixingRepository}.
 *       유료 호출 식별자·실행 구성({@link AnalysisExecutionIdentity})을 함께 남긴다.</li>
 *   <li>요청 복원: {@link AnalysisFixedRequestLoader}(고정 값만으로).</li>
 *   <li>유료 호출: 추출·분류·채점 모두 원장 CALL로만. 등록값과 시도 번호는 호출 시점의 고정 범위로 {@link LedgerCallRegistrar}가 만든다.</li>
 *   <li>결과 저장: {@link AnalysisResultPersistence}. 보류·실패: {@link AnalysisItemFailureRecorder}(사유 코드 보존).</li>
 * </ul>
 * 아직 없는 부품은 포트로 남기고, 없으면 {@link #assertReady()}가 이름을 대며 실패한다(유료 호출 전): 101 입력 해시(§10 봉투 합의),
 * 9.6 입력({@code taskFitInput}, BE1 실적 포트 필요). 추출 승인 조립기(010 비교 규격)는 3단계 조립 쪽 빈이라 그쪽에서 막힌다.
 */
public final class OperationalAnalysisBindings implements LlmAnalysisExecutionPipeline.Bindings {

	/** 실행 구성 버전(BE3 상수, 승인 조립기와 같은 값이어야 함). */
	public record ExecutionVersions(String criteriaCatalogVersion, String classificationPolicyVersion, String rubricVersion) {
		public ExecutionVersions {
			for (String value : new String[] {criteriaCatalogVersion, classificationPolicyVersion, rubricVersion}) {
				if (value == null || value.isBlank()) throw new IllegalArgumentException("Execution versions are required");
			}
		}
	}

	/** 9.6 입력(BE1 고정 실적·S3·S4·112 필터·마감일). BE1 실적 포트가 정해지면 구현한다. */
	@FunctionalInterface
	public interface TaskFitInputs {
		TaskFitAssessmentStage.Input input(Claim claim, Draft draft, ThreeStageAssessmentService.Result result);

		/** 112 정형 제한 결과를 결과 저장 TX에서 남긴다(9.6 입력과 같은 판정). 기본은 남기지 않는다. */
		default void persistFilters(Claim claim, Draft draft) {}
	}

	/** 원장 소유자 이름과 점유 시간. */
	public record Worker(String owner, int leaseSeconds) {
		public Worker {
			if (owner == null || owner.isBlank()) throw new IllegalArgumentException("owner");
			if (leaseSeconds < 30 || leaseSeconds > 3600) throw new IllegalArgumentException("Ledger lease outside 30..3600 seconds");
		}
	}

	private final NamedParameterJdbcTemplate jdbc;
	private final NoticeFixedInputSource fixedInputs;
	private final NoticeStructuredLimitSource limits;
	private final AnalysisInputFixingRepository fixing;
	private final AnalysisInputHashing hashing;
	private final AnalysisFixedRequestLoader loader;
	private final AnalysisFixedRequestLoader.ManifestSource manifests;
	private final ExecutionVersions versions;
	private final LedgerCallAdapter ledger;
	private final LedgerCallRegistrar registrar;
	private final GmsDocumentExtractionClient extraction;
	private final GmsChatCompletionClient chat;
	private final AnalysisResultPersistence results;
	private final TaskFitInputs taskFitInputs;
	private final AnalysisItemFailureRecorder failures;
	private final Worker worker;
	private final TaskMatch taskMatch;

	/**
	 * 9.6 클라이언트 팩토리와 원장에 남길 9.6 실행 구성(계약 버전·모델). 9.6은 원장 TASK_MATCH 단계로 분석 시도마다 묶는다.
	 * @param manifest 원장 등록값의 실행 구성 본문(정규 JSON으로 남음)
	 */
	public record TaskMatch(a509.sai42.analysis.taskfit.integration.TaskMatchClientFactory factory, java.util.Map<String, String> manifest,
							a509.sai42.analysis.llm.persistence.LlmLedgerCommands recovery) {
		/** @param recovery RECOVERY 연결의 원장 명령(9.6 후처리 복구 스위치가 켜졌을 때만). null이면 검증 재개를 하지 않는다 */
		public TaskMatch {
			Objects.requireNonNull(factory);
			manifest = java.util.Map.copyOf(manifest);
		}

		public TaskMatch(a509.sai42.analysis.taskfit.integration.TaskMatchClientFactory factory, java.util.Map<String, String> manifest) {
			this(factory, manifest, null);
		}
	}

	@SuppressWarnings("java:S107")
	public OperationalAnalysisBindings(NamedParameterJdbcTemplate jdbc, NoticeFixedInputSource fixedInputs, NoticeStructuredLimitSource limits,
		AnalysisInputFixingRepository fixing, AnalysisInputHashing hashing, AnalysisFixedRequestLoader.ManifestSource manifests,
		ExecutionVersions versions, LedgerCallAdapter ledger, LedgerCallRegistrar registrar, GmsDocumentExtractionClient extraction,
		GmsChatCompletionClient chat, AnalysisResultPersistence results, TaskFitInputs taskFitInputs, AnalysisItemFailureRecorder failures,
		Worker worker) {
		this(jdbc, fixedInputs, limits, fixing, hashing, manifests, versions, ledger, registrar, extraction, chat, results, taskFitInputs, failures,
			worker, null);
	}

	@SuppressWarnings("java:S107")
	public OperationalAnalysisBindings(NamedParameterJdbcTemplate jdbc, NoticeFixedInputSource fixedInputs, NoticeStructuredLimitSource limits,
		AnalysisInputFixingRepository fixing, AnalysisInputHashing hashing, AnalysisFixedRequestLoader.ManifestSource manifests,
		ExecutionVersions versions, LedgerCallAdapter ledger, LedgerCallRegistrar registrar, GmsDocumentExtractionClient extraction,
		GmsChatCompletionClient chat, AnalysisResultPersistence results, TaskFitInputs taskFitInputs, AnalysisItemFailureRecorder failures,
		Worker worker, TaskMatch taskMatch) {
		this(jdbc, fixedInputs, limits, fixing, hashing, manifests, versions, ledger, registrar, extraction, chat, results, taskFitInputs, failures,
			worker, taskMatch, null);
	}

	/**
	 * 원문 추출 모드(11-17). {@code useParsedData}가 false면 입력 고정 전에 {@code stage}로 공고 단위 1단계를 마친다.
	 * @param stage 공고 단위 1단계. 1단계 PDF 호출을 끈 환경이면 null이고, 그때 원문 추출 모드 분석은 유료 호출 전에 보류된다
	 */
	public record SourceExtraction(boolean useParsedData, a509.sai42.analysis.notice.NoticeExtractionStage stage) {}

	private final SourceExtraction source;

	@SuppressWarnings("java:S107")
	public OperationalAnalysisBindings(NamedParameterJdbcTemplate jdbc, NoticeFixedInputSource fixedInputs, NoticeStructuredLimitSource limits,
		AnalysisInputFixingRepository fixing, AnalysisInputHashing hashing, AnalysisFixedRequestLoader.ManifestSource manifests,
		ExecutionVersions versions, LedgerCallAdapter ledger, LedgerCallRegistrar registrar, GmsDocumentExtractionClient extraction,
		GmsChatCompletionClient chat, AnalysisResultPersistence results, TaskFitInputs taskFitInputs, AnalysisItemFailureRecorder failures,
		Worker worker, TaskMatch taskMatch, SourceExtraction source) {
		this.source = source == null ? new SourceExtraction(true, null) : source;
		this.taskMatch = taskMatch;
		this.jdbc = Objects.requireNonNull(jdbc);
		this.fixedInputs = fixedInputs;
		this.limits = limits;
		this.fixing = Objects.requireNonNull(fixing);
		this.hashing = hashing;
		this.manifests = Objects.requireNonNull(manifests);
		this.loader = new AnalysisFixedRequestLoader(jdbc, manifests);
		this.versions = Objects.requireNonNull(versions);
		this.ledger = ledger;
		this.registrar = registrar;
		this.extraction = extraction;
		this.chat = chat;
		this.results = Objects.requireNonNull(results);
		this.taskFitInputs = taskFitInputs;
		this.failures = Objects.requireNonNull(failures);
		this.worker = Objects.requireNonNull(worker);
	}

	/** 빠진 부품 이름(비면 준비됨). */
	public List<String> missingParts() {
		List<String> missing = new ArrayList<>();
		if (fixedInputs == null) missing.add("BE2_FIXED_INPUT_PORT");
		if (limits == null) missing.add("BE2_STRUCTURED_LIMIT_PORT");
		if (hashing == null) missing.add("INPUT_HASH_ENVELOPE");
		if (ledger == null || registrar == null) missing.add("LLM_LEDGER_WORKER");
		if (extraction == null) missing.add("GMS_EXTRACTION_CLIENT");
		if (chat == null) missing.add("GMS_CHAT_CLIENT");
		if (taskFitInputs == null) missing.add("TASK_FIT_INPUT_BE1_PERFORMANCE_PORT");
		if (taskMatch == null) missing.add("TASK_MATCH_CLIENT");
		return missing;
	}

	@Override
	public void assertReady() {
		var missing = missingParts();
		if (!missing.isEmpty()) throw new IllegalStateException("Operational analysis bindings are not ready: " + String.join(",", missing));
	}

	/**
	 * 원문 추출 모드(11-17): 같은 공고 버전·문서의 성공 추출이 없으면 공고 단위 1단계를 부른다(트랜잭션 밖, 유료). BE2 채택 모드면 아무것도 하지 않는다.
	 * 분석할 공고 버전은 입력 고정과 같은 규칙(점유한 판, 없으면 최신 확정 판)으로 읽는다.
	 */
	@Override
	public void beforePrepare(Claim claim) {
		if (source.useParsedData()) return;
		if (source.stage() == null) throw hold("NOTICE_EXTRACTION_NOT_BOUND: source extraction mode needs the notice PDF extraction client");
		List<UUID> versions = jdbc.queryForList("""
			SELECT r.id FROM opportunity_revision r
			WHERE r.opportunity_id=:notice AND r.revision_status='FINALIZED' AND (CAST(:no AS bigint) IS NULL OR r.revision_no=:no)
			ORDER BY r.revision_no DESC LIMIT 1
			""", new MapSqlParameterSource("notice", claim.noticeId()).addValue("no", claim.noticeVersionNo()), UUID.class);
		if (versions.isEmpty()) throw new IllegalStateException("No finalized notice version for the claim");
		source.stage().ensure(versions.getFirst());
	}

	@Override
	public Draft prepare(Claim claim) {
		if (fixedInputs == null || hashing == null) throw hold("BINDINGS_NOT_READY: fixed input port or input hash is not bound");
		UUID version = fixing.analysisNoticeVersion(claim);
		var input = fixedInputs.fixedInput(version)
			.orElseThrow(() -> hold("INPUT_NOT_READY: the notice has no current fixed input"));
		var manifest = manifests.create(versions.criteriaCatalogVersion(), versions.classificationPolicyVersion(), versions.rubricVersion());
		var identity = AnalysisExecutionIdentity.forItem(claim.itemId(), claim.requestSequence(), versions.criteriaCatalogVersion(),
			versions.classificationPolicyVersion(), versions.rubricVersion(), manifest.checksum());
		var scoring = manifest.assessment().scoring();
		String inputHash;
		tools.jackson.databind.JsonNode envelope;
		try {
			// 봉투를 쓰는 구현이면 봉투를 한 번 만들어 해시와 101 원문에 함께 쓴다(두 번 읽다 값이 바뀌는 일이 없게)
			envelope = hashing.envelope(claim, input);
			inputHash = envelope != null ? a509.sai42.analysis.input.FixedInputEnvelope.inputHash(envelope) : hashing.inputHash(claim, input);
		} catch (IllegalStateException e) {
			// 봉투를 만들 수 없는 입력(봉인 전 R·봉인 형식 없음·값 없는 가중치 등): 유료 호출 전에 보류한다
			if (String.valueOf(e.getMessage()).startsWith("INPUT_ENVELOPE_NOT_READY")) throw hold(e.getMessage());
			throw e;
		}
		var fixed = new AnalysisInputFixingRepository.FixedVersions(claim.rulesVersion(), scoring.modelVersion(), scoring.promptVersion(),
			inputHash, identity, envelope);
		return fixing.fix(claim, input, limits, fixed);
	}

	@Override
	public ThreeStageAssessmentService.Request loadFixed(Claim claim, Draft draft) {
		return loader.load(claim, draft);
	}

	@Override
	public ThreeStageAssessmentService.RecordedExtraction recordedExtraction(Claim claim, Draft draft, ThreeStageAssessmentService.Request request) {
		if (extraction == null || ledger == null || registrar == null) return null;
		var fixed = fixed(draft, request);
		return extraction.recordedExtraction(ledger, (input, manifest) -> new LedgerRecordedChatCalls.Call(registrar.attempt(input.requestId()),
			registrar.registration(fixed, AssessmentFailure.Stage.EXTRACTION, input.checksum(), manifest, List.of(), null)),
			worker.owner(), worker.leaseSeconds());
	}

	@Override
	public RecordedChatCalls recordedCalls(Claim claim, Draft draft, ThreeStageAssessmentService.Request request) {
		if (chat == null || ledger == null || registrar == null) throw hold("BINDINGS_NOT_READY: the ledger chat path is not bound");
		var fixed = fixed(draft, request);
		return new LedgerRecordedChatCalls(chat, ledger, worker.owner(), worker.leaseSeconds(), (chatRequest, scope) -> {
			if (!scope.analysisId().equals(draft.analysisId())) {
				throw new AssessmentFailure(chatRequest.stage(), AssessmentFailure.Kind.VALIDATION, "Call scope belongs to another analysis");
			}
			return new LedgerRecordedChatCalls.Call(registrar.attempt(chatRequest.requestId()), registrar.registration(fixed, chatRequest.stage(),
				scope.inputChecksum(), scope.manifest(), scope.evidence(), scope.planId()));
		});
	}

	private static LedgerCallRegistrar.Fixed fixed(Draft draft, ThreeStageAssessmentService.Request request) {
		return new LedgerCallRegistrar.Fixed(draft.analysisId(), draft.inputHash(), request.profileRevisionId());
	}

	@Override
	public boolean providesTaskFitStage() {
		return true;
	}

	/**
	 * 이 분석 시도의 9.6 단계(원장 TASK_MATCH CALL에 묶음). 요청 ID는 다른 유료 단계처럼 점유 항목·요청 순번으로 정한다.
	 * 입력 체크섬은 9.6 클라이언트가 AI 준비 지문으로 채운다. 부품이 없으면 유료 호출 전에 보류한다.
	 */
	@Override
	public TaskFitAssessmentStage taskFitStage(Claim claim, Draft draft) {
		if (taskMatch == null || ledger == null || registrar == null) throw hold("TASK_MATCH_NOT_BOUND: the task match client is not bound");
		UUID profile = jdbc.queryForObject("SELECT company_profile_revision_id FROM company_opportunity_analyses WHERE id=:analysis",
			new MapSqlParameterSource("analysis", draft.analysisId()), UUID.class);
		var fixed = new LedgerCallRegistrar.Fixed(draft.analysisId(), draft.inputHash(), profile);
		UUID requestId = taskMatchRequestId(claim);
		var binding = new a509.sai42.analysis.taskfit.integration.LedgerTaskMatchClient.Binding(ledger, registrar.attempt(requestId),
			registrar.baseRegistration(fixed, AssessmentFailure.Stage.TASK_MATCH, taskMatch.manifest(), List.of()), worker.owner(), worker.leaseSeconds(),
			taskMatch.recovery());
		return taskMatch.factory().stage(binding);
	}

	/** 9.6 요청 ID(점유 항목·요청 순번으로 정함, 재점유도 같은 값). */
	static UUID taskMatchRequestId(Claim claim) {
		return UUID.nameUUIDFromBytes(("be3:analysis-call:task-match:" + claim.itemId() + ":" + claim.requestSequence())
			.getBytes(java.nio.charset.StandardCharsets.UTF_8));
	}

	@Override
	public TaskFitAssessmentStage.Input taskFitInput(Claim claim, Draft draft, ThreeStageAssessmentService.Result result) {
		if (taskFitInputs == null) throw hold("TASK_FIT_INPUT_NOT_BOUND: BE1 performance records are not bound for task match");
		return taskFitInputs.input(claim, draft, result);
	}

	@Override
	public void persist(Claim claim, Draft draft, AssessmentResultMapper.Candidate candidate) {
		results.persistScoring(candidate);
	}

	@Override
	public void persistScoredEligibility(Claim claim, Draft draft, LlmAnalysisExecutionPipeline.ScoredEligibility eligibility) {
		results.persistEligibility(draft.analysisId(), eligibility.judgments(), eligibility.supportingEvidence());
	}

	@Override
	public void persistEligibilityOnly(Claim claim, Draft draft, LlmAnalysisExecutionPipeline.EligibilityOnly eligibility) {
		results.persistEligibilityOnly(eligibility);
	}

	@Override
	public void persistTaskFit(Claim claim, Draft draft, TaskFitAssessmentStage.Assessment assessment) {
		if (taskFitInputs != null) taskFitInputs.persistFilters(claim, draft);
		results.persistTaskFit(draft.analysisId(), assessment);
	}

	/** 같은 최종화 TX: 초안이 아직 실행 중이고 이 점유 항목의 것인지. 품질·채택·근거는 최종화 함수가 다시 확인한다. */
	@Override
	public void assertFinalizable(Claim claim, Draft draft) {
		Integer owned = jdbc.queryForObject("""
			SELECT count(*) FROM company_opportunity_analyses a JOIN company_profile_revisions p ON p.id=a.company_profile_revision_id
			WHERE a.id=:analysis AND a.analysis_job_item_id=:item AND p.company_id=:company AND a.input_hash=:hash AND a.analysis_status='RUNNING'
			""", new MapSqlParameterSource("analysis", draft.analysisId()).addValue("item", claim.itemId())
			.addValue("company", claim.companyId()).addValue("hash", draft.inputHash()), Integer.class);
		if (owned == null || owned != 1) throw new IllegalStateException("Draft is not finalizable by this claim");
	}

	@Override
	public void deferred(Claim claim, Stage stage) {
		failures.record(claim, stage, hold("DEFERRED: analysis held for review"));
	}

	@Override
	public void deferred(Claim claim, Stage stage, RuntimeException cause) {
		failures.record(claim, stage, cause instanceof AssessmentFailure ? cause : hold("DEFERRED: analysis held for review"));
	}

	@Override
	public void failed(Claim claim, Stage stage, RuntimeException failure) {
		failures.record(claim, stage, failure);
	}

	private static AssessmentFailure hold(String message) {
		return new AssessmentFailure(AssessmentFailure.Stage.PLAN, AssessmentFailure.Kind.PLAN_NOT_READY, message);
	}
}
