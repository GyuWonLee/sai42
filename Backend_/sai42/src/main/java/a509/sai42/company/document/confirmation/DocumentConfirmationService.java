package a509.sai42.company.document.confirmation;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.idempotency.ClaimResult.Claim;
import a509.sai42.common.idempotency.IdempotencyService;
import a509.sai42.common.response.ErrorBody.FieldErrorDetail;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.company.document.confirmation.CandidateValues.Input;
import a509.sai42.company.document.confirmation.ConfirmationRepository.Run;
import a509.sai42.company.document.confirmation.ConfirmationRepository.ValueRow;
import a509.sai42.company.profile.ProfileChangeOutbox.Cause;
import a509.sai42.company.profile.ProfileFinalizer;
import a509.sai42.company.profile.supplement.DocumentReviewSupplements;
import a509.sai42.company.profile.supplement.DocumentReviewSupplements.Prepared;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 문서 값 후보 확인(API 6.13, DOC-002). 회원이 AI 후보(실적 1건·인증 1건)마다 맞음·고쳐서 맞음·아님을 정하면, 맞다고 한 것만
 * 프로필 보완값(050 DOCUMENT_REVIEW)으로 넣고 근거 확인 재분석(COMPANY_EVIDENCE_CONFIRMED)을 요청한다. 한 트랜잭션이다.
 * <ul>
 *   <li>연결 회원이면 누구나(직접 보완 6.11과 같음). 기업을 잠근 뒤 회원을 다시 확인하고 시도를 잠근다</li>
 *   <li>최신이고 성공한 시도만. 확인 기록(079)은 후보마다 1행이고 그 후보의 대표 행(필드 후보 ID가 가장 작은 행)에 붙는다</li>
 *   <li>확인 상태: 확인할 수 있는 후보(AI가 거절하지 않은 후보)를 모두 정하면 CONFIRMED, 일부면 PARTIALLY_CONFIRMED</li>
 * </ul>
 */
@Service
public class DocumentConfirmationService {

	static final String RESOURCE_TYPE = "DOCUMENT_CONFIRMATION";
	private static final String ACCEPT = "ACCEPT";
	private static final String CORRECT = "CORRECT";
	private static final String REJECT = "REJECT";
	// 6.11 검사 오류 칸 → 이 API 요청 칸(인증 종류는 범위가 아니라 결정의 certType으로 받는다)
	private static final Map<String, String> REQUEST_FIELDS = Map.of("scope.certType", "certType");

	private final MembershipQueryService memberships;
	private final ConfirmationRepository confirmations;
	private final DocumentReviewSupplements supplements;
	private final ProfileFinalizer finalizer;
	private final IdempotencyService idempotency;
	private final JsonMapper jsonMapper;
	private final Clock clock;

	DocumentConfirmationService(MembershipQueryService memberships, ConfirmationRepository confirmations,
		DocumentReviewSupplements supplements, ProfileFinalizer finalizer, IdempotencyService idempotency,
		JsonMapper jsonMapper, Clock clock) {
		this.memberships = memberships;
		this.confirmations = confirmations;
		this.supplements = supplements;
		this.finalizer = finalizer;
		this.idempotency = idempotency;
		this.jsonMapper = jsonMapper;
		this.clock = clock;
	}

	/**
	 * @param claim 멱등 키로 선점한 요청(같은 트랜잭션에서 완료 기록)
	 * @throws BusinessException 404 RESOURCE_NOT_FOUND(없는 문서·시도, 다른 기업), 409 STATE_CONFLICT(최신·성공 시도가
	 *                           아님, 이미 정한 후보, 확인할 수 없는 후보), 422 VALIDATION_ERROR(결정·값 형식, FINAL에 남은 후보)
	 */
	@Transactional
	public ConfirmationResult confirm(Claim claim, UUID userId, UUID companyId, UUID documentId, UUID extractionId,
		ConfirmCommand command) {
		memberships.requireConnectedMember(userId, companyId);
		finalizer.lockCompany(companyId);
		// 잠금을 기다리는 사이 내보내졌거나 탈퇴했으면 막는다
		memberships.requireConnectedMember(userId, companyId);
		Run run = confirmations.lockRun(companyId, documentId, extractionId)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
		if (!run.latest() || !"SUCCEEDED".equals(run.runStatus())) {
			throw new BusinessException(CommonErrorCode.STATE_CONFLICT);
		}
		Map<String, Candidate> candidates = candidates(confirmations.values(extractionId));
		List<Planned> planned = plan(command, candidates);

		Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
		List<UUID> created = new ArrayList<>();
		for (Planned decision : planned) {
			UUID reviewId = IdGenerator.newId();
			confirmations.insertReview(reviewId, decision.candidate().representativeRowId(), userId,
				decision.decision(), decision.prepared() == null ? null : decision.prepared().valueJson(), now);
			if (decision.prepared() != null) {
				supplements.insert(decision.prepared(), companyId, userId, reviewId, now);
				created.add(decision.prepared().itemId());
			}
		}
		long open = candidates.values().stream().filter(Candidate::open).count() - planned.size();
		String status = open == 0 ? "CONFIRMED" : "PARTIALLY_CONFIRMED";
		confirmations.updateConfirmationStatus(extractionId, status);
		UUID dispatchRequestId = created.isEmpty() ? null : finalizer.finalizeForMemberChange(companyId,
			DocumentReviewSupplements.CHANGE_REASON, userId, Cause.evidenceConfirmed(documentId, run.contentVersion()));
		// 재전송 때 처음 재분석 요청 ID를 돌려주려고 결과 자원으로 남긴다(없으면 처리 시도 ID)
		idempotency.complete(claim, RESOURCE_TYPE, dispatchRequestId != null ? dispatchRequestId : extractionId, 200);
		return new ConfirmationResult(extractionId, status, created, dispatchRequestId);
	}

	/**
	 * 같은 멱등 키 재전송: 저장하지 않고 현재 확인 상태, 이 시도에서 만든 항목, 처음 응답의 재분석 요청 ID를 돌려준다.
	 *
	 * @param resourceId 처음 처리 때 남긴 결과 자원(재분석 요청 ID 또는 처리 시도 ID)
	 */
	@Transactional(readOnly = true)
	public ConfirmationResult replay(UUID userId, UUID companyId, UUID documentId, UUID extractionId,
		UUID resourceId) {
		memberships.requireConnectedMember(userId, companyId);
		String status = confirmations.confirmationStatus(companyId, documentId, extractionId)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
		UUID dispatchRequestId = !extractionId.equals(resourceId) && confirmations.dispatchExists(companyId, resourceId)
			? resourceId : null;
		return new ConfirmationResult(extractionId, status, confirmations.createdItemIds(extractionId),
			dispatchRequestId);
	}

	// 078 필드 행을 AI 후보 ID로 묶는다(행 순서 유지)
	private Map<String, Candidate> candidates(List<ValueRow> rows) {
		Map<String, Candidate> candidates = new LinkedHashMap<>();
		for (ValueRow row : rows) {
			JsonNode proposed = jsonMapper.readTree(row.proposedJson());
			String candidateId = proposed.path("candidateId").asString(row.candidateId());
			int dot = row.fieldCode().indexOf('.');
			Candidate candidate = candidates.computeIfAbsent(candidateId, id -> new Candidate(id,
				row.fieldCode().substring(0, dot), "PROPOSED".equals(row.proposalStatus()), new LinkedHashMap<>(),
				new ArrayList<>()));
			candidate.values().put(row.fieldCode().substring(dot + 1), proposed.path("value"));
			candidate.rows().add(row);
		}
		return candidates;
	}

	// 결정을 검사하고 저장할 값을 준비한다(아무것도 쓰기 전에 전부 검사)
	private List<Planned> plan(ConfirmCommand command, Map<String, Candidate> candidates) {
		List<FieldErrorDetail> errors = new ArrayList<>();
		List<Planned> planned = new ArrayList<>();
		Set<String> seen = new HashSet<>();
		for (int i = 0; i < command.decisions().size(); i++) {
			Decision decision = command.decisions().get(i);
			String path = "decisions[" + i + "]";
			Candidate candidate = candidates.get(decision.candidateId());
			if (candidate == null || !seen.add(decision.candidateId())) {
				errors.add(new FieldErrorDetail(path + ".candidateId",
					candidate == null ? "이 처리 결과에 없는 후보입니다." : "같은 후보를 두 번 보냈습니다."));
				continue;
			}
			if (candidate.decided() || !candidate.decidable()) {
				throw new BusinessException(CommonErrorCode.STATE_CONFLICT, candidate.decided()
					? "이미 확인한 후보입니다: " + decision.candidateId() : "확인할 수 없는 후보입니다: " + decision.candidateId());
			}
			planned.add(new Planned(candidate, decision.decision(), prepare(path, decision, candidate, errors)));
		}
		if ("FINAL".equals(command.confirmationMode())) {
			candidates.values().stream().filter(Candidate::open)
				.filter(candidate -> !seen.contains(candidate.candidateId())).findFirst()
				.ifPresent(left -> errors.add(new FieldErrorDetail("decisions",
					"FINAL은 남은 후보를 모두 정해야 합니다: " + left.candidateId())));
		}
		if (!errors.isEmpty()) {
			throw new BusinessException(CommonErrorCode.VALIDATION_ERROR, CommonErrorCode.VALIDATION_ERROR.message(),
				errors);
		}
		return planned;
	}

	// ACCEPT·CORRECT면 AI 값(고친 값 반영)을 6.11 형식으로 바꿔 검사한다. REJECT·오류면 null
	private Prepared prepare(String path, Decision decision, Candidate candidate, List<FieldErrorDetail> errors) {
		if (REJECT.equals(decision.decision())) {
			return null;
		}
		boolean corrected = CORRECT.equals(decision.decision());
		if (!corrected && decision.correctedValue() != null) {
			errors.add(new FieldErrorDetail(path + ".correctedValue", "ACCEPT에는 고친 값을 보내지 않습니다."));
			return null;
		}
		if (corrected && (decision.correctedValue() == null || !decision.correctedValue().isObject())) {
			errors.add(new FieldErrorDetail(path + ".correctedValue", "CORRECT에는 고친 값(객체)이 필요합니다."));
			return null;
		}
		Map<String, JsonNode> values = new LinkedHashMap<>(candidate.values());
		if (corrected) {
			Set<String> allowed = CandidateValues.FIELDS.get(candidate.type());
			for (Map.Entry<String, JsonNode> entry : decision.correctedValue().properties()) {
				if (allowed == null || !allowed.contains(entry.getKey())) {
					errors.add(new FieldErrorDetail(path + ".correctedValue." + entry.getKey(), "없는 필드입니다."));
				} else {
					values.put(entry.getKey(), entry.getValue());
				}
			}
		}
		List<String> badDates = CandidateValues.badDates(values);
		if (!badDates.isEmpty()) {
			badDates.forEach(name -> errors.add(new FieldErrorDetail(path + ".value." + name, "날짜는 YYYY-MM-DD입니다.")));
			return null;
		}
		Input input = CandidateValues.toProfile(candidate.type(), values, decision.certType());
		try {
			return supplements.prepare(input.field(), input.scope(), input.value());
		} catch (BusinessException e) {
			// 6.11 검사 오류(value.title 등)를 어느 결정인지 붙여 돌려준다. 인증 종류는 요청 칸 이름(certType)으로
			e.getFieldErrors().forEach(error -> errors.add(new FieldErrorDetail(
				path + "." + REQUEST_FIELDS.getOrDefault(error.field(), error.field()), error.reason())));
			return null;
		}
	}

	/**
	 * @param confirmationMode PARTIAL(보낸 후보만) 또는 FINAL(남은 후보 전부)
	 */
	public record ConfirmCommand(String confirmationMode, List<Decision> decisions) {
	}

	/**
	 * @param decision       ACCEPT·CORRECT·REJECT
	 * @param correctedValue CORRECT만. AI 필드 이름 → 고친 값(보낸 필드만 덮어씀)
	 * @param certType       인증 후보 ACCEPT·CORRECT에 필수(6.11 인증 종류)
	 */
	public record Decision(String candidateId, String decision, JsonNode correctedValue, String certType) {
	}

	/**
	 * @param createdProfileItemIds 이번 확인으로 만든 보완 항목 ID(6.11 항목 ID). 재전송이면 이 시도에서 만든 전체
	 * @param dispatchRequestId     재분석 요청 ID. 프로필 내용이 같거나 반영이 없거나 재전송이면 null
	 */
	public record ConfirmationResult(UUID extractionId, String confirmationStatus, List<UUID> createdProfileItemIds,
									 UUID dispatchRequestId) {
	}

	/**
	 * @param values AI 필드 이름 → 값
	 * @param rows   이 후보의 078 행
	 */
	private record Candidate(String candidateId, String type, boolean decidable, Map<String, JsonNode> values,
							 List<ValueRow> rows) {

		boolean decided() {
			return rows.stream().anyMatch(ValueRow::reviewed);
		}

		// 아직 정하지 않았고 정할 수 있는 후보
		boolean open() {
			return decidable && !decided();
		}

		// 확인 기록을 붙이는 대표 행: 필드 후보 ID가 가장 작은 행
		UUID representativeRowId() {
			return rows.stream().min((a, b) -> a.candidateId().compareTo(b.candidateId())).orElseThrow().id();
		}
	}

	/**
	 * @param prepared 저장할 프로필 값. REJECT면 null
	 */
	private record Planned(Candidate candidate, String decision, Prepared prepared) {
	}
}
