package a509.sai42.notice.preparation;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.response.ErrorBody.FieldErrorDetail;
import a509.sai42.company.api.CompanyAccess;
import a509.sai42.company.api.CompanyRole;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.notice.query.NoticeTimingReader;
import a509.sai42.notice.query.NoticeTimingReader.NoticeTiming;
import a509.sai42.notice.preparation.PreparationRepository.Checklist;
import a509.sai42.notice.preparation.PreparationRepository.ItemRow;
import a509.sai42.notice.preparation.PreparationRepository.LinkRow;
import a509.sai42.notice.preparation.PreparationRepository.Opportunity;
import a509.sai42.notice.preparation.PreparationRepository.VerificationRow;
import a509.sai42.notice.preparation.PreparationViews.AddItemRequest;
import a509.sai42.notice.preparation.PreparationViews.AssignedItem;
import a509.sai42.notice.preparation.PreparationViews.Deleted;
import a509.sai42.notice.preparation.PreparationViews.Detail;
import a509.sai42.notice.preparation.PreparationViews.Item;
import a509.sai42.notice.preparation.PreparationViews.ItemChanged;
import a509.sai42.notice.preparation.PreparationViews.LinkedDocument;
import a509.sai42.notice.preparation.PreparationViews.ReconfirmRequest;
import a509.sai42.notice.preparation.PreparationViews.Started;
import a509.sai42.notice.preparation.PreparationViews.Summary;
import a509.sai42.notice.preparation.PreparationViews.UpdateItemRequest;
import a509.sai42.notice.preparation.PreparationViews.Verification;
import a509.sai42.notice.preparation.PreparationViews.VerificationRequest;
import a509.sai42.notice.preparation.PreparationViews.Verified;

/**
 * 기업 공용 준비·체크리스트(API 5.2 PRE-001~008, 7.4~7.7, 4.8).
 *
 * <ul>
 *   <li><b>권한</b>: 모든 API는 그 기업의 연결 회원·관리자({@link MembershipQueryService#requireConnectedMember}). 관리자 후보 403
 *       AFFILIATION_VERIFICATION_REQUIRED, 승인 대기·다른 기업 403 COMPANY_ACCESS_DENIED. 준비 중단은 시작한 사람과 기업 관리자만(403
 *       ROLE_NOT_ALLOWED).</li>
 *   <li><b>대상</b>: {@code noticeId}가 신청 단위(APPLICATION_UNIT)면 그 단위. 공고(ANNOUNCEMENT)면 현재 공개 버전의 신청 단위가 하나일 때 그
 *       단위, 단위가 아직 없으면(신청 단위 백필 전) 공고 자체, 둘 이상이면 409(단위 id로 요청). 기업·대상마다 준비는 하나(UNIQUE).</li>
 *   <li><b>시작</b>: 신규 201, 기존 200(STOPPED도 자동 재개 안 함). 취소 공고·공개 버전 없음은 신규 생성 409. 공고 제출 서류 요구(106)를
 *       항목으로 복사하고, 요청자 개인 저장이 없으면 공고를 자동 저장한다.</li>
 *   <li><b>항목 상태</b>(4.8): RECONFIRMATION_REQUIRED(정정 재확인 대기) &gt; CHECKED &gt; UNCHECKED. 재확인 대기 항목은 체크돼 있어도
 *       완료로 세지 않는다.</li>
 *   <li><b>제출 확인</b>(7.5): 서버가 현재 항목 의미 집합으로 {@value #HASH_SCHEMA} 해시를 계산. 같은 공고 버전·같은 해시면 기존 확인
 *       재사용. 최신 확인이 현재 버전·해시와 같으면 VERIFIED, 다르면 RECONFIRMATION_REQUIRED, 없으면 NOT_VERIFIED.</li>
 *   <li><b>완료</b>: 제출 확인이 유효(VERIFIED)하고 필수 항목이 모두 완료일 때만 COMPLETED. 조건이 깨지면 IN_PROGRESS로 되돌린다(이력
 *       COMPLETE·REOPEN). STOPPED 준비는 항목·확인을 바꿀 수 없다(409).</li>
 *   <li><b>낙관적 잠금</b>: 항목 변경은 항목 version, 제출 확인은 준비 version이 다르면 412 VERSION_CONFLICT.</li>
 * </ul>
 */
@Service
public class PreparationService {

	static final String HASH_SCHEMA = "acl-item-set-v1";

	/** 106 필수 여부 미확정 값(AI 11-07: 미확정은 UNKNOWN 보관). */
	static final String REQUIREDNESS_UNKNOWN = "UNKNOWN";
	static final Set<String> ITEM_TYPES = Set.of("SUBMISSION_DOCUMENT", "ELIGIBILITY_EVIDENCE", "PARTNER", "EXECUTION_PLAN",
		"BUDGET", "OTHER");
	private static final Set<String> STATUSES = Set.of("IN_PROGRESS", "COMPLETED", "STOPPED");

	private final MembershipQueryService memberships;
	private final PreparationRepository repository;
	private final PreparationRevisionSync revisionSync;
	private final Clock clock;
	private final NoticeTimingReader timings;
	private final DocumentValidityJudge validity;

	public PreparationService(MembershipQueryService memberships, PreparationRepository repository,
		PreparationRevisionSync revisionSync, Clock clock, NoticeTimingReader timings, DocumentValidityJudge validity) {
		this.validity = validity;
		this.memberships = memberships;
		this.repository = repository;
		this.revisionSync = revisionSync;
		this.clock = clock;
		this.timings = timings;
	}

	// ---- PRE-001 시작 ----

	@Transactional
	public Started start(UUID userId, UUID companyId, UUID noticeId) {
		if (noticeId == null) {
			throw validation("noticeId", "noticeId는 필수입니다.");
		}
		memberships.requireConnectedMember(userId, companyId);
		Target target = resolveTarget(noticeId);
		Optional<UUID> existing = repository.findChecklistId(companyId, target.opportunity().id());
		if (existing.isPresent()) {
			return started(load(companyId, existing.get(), false), false);
		}
		if (target.opportunity().cancelled()) {
			throw new BusinessException(CommonErrorCode.STATE_CONFLICT, "취소된 공고는 새로 준비할 수 없습니다.");
		}
		UUID revisionId = target.opportunity().currentRevisionId();
		Instant now = clock.instant();
		Optional<UUID> inserted = repository.insertChecklist(companyId, target.opportunity().id(), revisionId, now);
		if (inserted.isEmpty()) {
			// 동시 시작이 먼저 커밋했다
			UUID concurrent = repository.findChecklistId(companyId, target.opportunity().id())
				.orElseThrow(() -> new IllegalStateException("준비를 찾지 못했습니다: " + noticeId));
			return started(load(companyId, concurrent, false), false);
		}
		UUID checklistId = inserted.get();
		repository.insertPreparationEvent(checklistId, "START", null, "IN_PROGRESS", userId, "USER_START", revisionId, now);
		int copied = repository.copySubmissionRequirements(checklistId, target.requirementRevisionId(), revisionId);
		// PRE-002: 추출 결과가 없으면(NOT_EXTRACTED) 화면과 같은 기본 제출 서류를 넣는다(처리했으나 0건이면 넣지 않음)
		if (copied == 0 && "NOT_EXTRACTED".equals(repository.requirementSource(revisionId))) {
			repository.insertDefaultItems(checklistId, revisionId);
		}
		repository.saveForUserIfAbsent(companyId, userId, target.announcementId(), now);
		return started(load(companyId, checklistId, false), true);
	}

	// ---- PRE-006 목록·PRE-005 상세 ----

	@Transactional(readOnly = true)
	public List<Summary> list(UUID userId, UUID companyId, String status) {
		if (status != null && !STATUSES.contains(status)) {
			throw validation("status", "status는 IN_PROGRESS·COMPLETED·STOPPED 중 하나입니다.");
		}
		memberships.requireConnectedMember(userId, companyId);
		List<Checklist> checklists = repository.listChecklists(companyId, status);
		// 공고 상태·유효 마감은 목록 전체를 한 번에 읽는다(PRE-006)
		Map<UUID, UUID> announcementOf = new HashMap<>();
		checklists.forEach(c -> announcementOf.put(c.id(), announcementId(c)));
		Map<UUID, NoticeTiming> timingOf = timings.read(announcementOf.values());
		java.util.Set<UUID> hidden = timings.hidden(userId, companyId, announcementOf.values());
		return checklists.stream().map(c -> summary(c, repository.items(c.id()), repository.latestVerification(c.id()),
			announcementOf.get(c.id()), timingOf.get(announcementOf.get(c.id())))
			.withHidden(hidden.contains(announcementOf.get(c.id())))).toList();
	}

	/** Read-only bounded chat projection. No lifecycle/progress/verification recalculation or writes. */
	@Transactional(readOnly = true)
	public a509.sai42.common.response.CursorPage<Summary> listForChat(UUID user, UUID company, int size) {
		memberships.requireConnectedMember(user, company);
		if (size < 1 || size > 5) {
			throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
		}
		var fetched = repository.listChecklistsForChat(company, size + 1);
		boolean more = fetched.size() > size;
		var page = fetched.subList(0, Math.min(size, fetched.size()));
		Map<UUID, UUID> announcementOf = new HashMap<>();
		page.forEach(c -> announcementOf.put(c.id(), announcementId(c)));
		var timingOf = timings.read(announcementOf.values());
		var hidden = timings.hidden(user, company, announcementOf.values());
		var rows = page.stream().map(c -> summary(c, repository.items(c.id()), repository.latestVerification(c.id()),
			announcementOf.get(c.id()), timingOf.get(announcementOf.get(c.id())))
			.withHidden(hidden.contains(announcementOf.get(c.id())))).toList();
		return new a509.sai42.common.response.CursorPage<>(rows, null, more);
	}

	@Transactional(readOnly = true)
	public Detail detail(UUID userId, UUID companyId, UUID preparationId) {
		memberships.requireConnectedMember(userId, companyId);
		return detail(load(companyId, preparationId, false));
	}

	// ---- PRE-002 항목 추가·삭제 ----

	@Transactional
	public ItemChanged addItem(UUID userId, UUID companyId, UUID preparationId, AddItemRequest request) {
		memberships.requireConnectedMember(userId, companyId);
		String title = requireText(request == null ? null : request.title(), "title", 200);
		String description = optionalText(request.description(), "description", 2000);
		String itemType = request.itemType() == null ? "OTHER" : request.itemType();
		if (!ITEM_TYPES.contains(itemType)) {
			throw validation("itemType", "지원하지 않는 항목 종류입니다.");
		}
		Checklist checklist = writable(companyId, preparationId);
		UUID itemId = repository.insertUserItem(checklist.id(), checklist.currentRevisionId(), title, description,
			!Boolean.FALSE.equals(request.required()), itemType, request.dueAt(), userId);
		repository.insertItemEvent(itemId, "UNCHECKED", "UNCHECKED", userId, "USER_ADDED", clock.instant());
		return changed(checklist, itemId, userId);
	}

	@Transactional
	public Summary deleteItem(UUID userId, UUID companyId, UUID preparationId, UUID itemId) {
		memberships.requireConnectedMember(userId, companyId);
		Checklist checklist = writable(companyId, preparationId);
		ItemRow item = item(checklist, itemId);
		if (!item.userCreated()) {
			throw new BusinessException(CommonErrorCode.STATE_CONFLICT, "공고에서 만든 항목은 삭제할 수 없습니다.");
		}
		repository.softDeleteItem(itemId, clock.instant());
		return settle(checklist, userId);
	}

	// ---- PRE-004 체크·수정 ----

	@Transactional
	public ItemChanged updateItem(UUID userId, UUID companyId, UUID preparationId, UUID itemId, UpdateItemRequest request) {
		memberships.requireConnectedMember(userId, companyId);
		if (request == null || request.version() == null) {
			throw validation("version", "version은 필수입니다.");
		}
		boolean contentChange = request.title() != null || request.description() != null || request.required() != null
			|| request.dueAt() != null;
		boolean assigneeChange = request.assigneeUserId() != null || Boolean.TRUE.equals(request.unassign());
		if (request.assigneeUserId() != null && Boolean.TRUE.equals(request.unassign())) {
			throw validation("assigneeUserId", "담당자 지정과 해제를 함께 보낼 수 없습니다.");
		}
		if (request.checked() != null && request.notApplicable() != null) {
			throw validation("notApplicable", "체크와 해당 없음을 함께 바꿀 수 없습니다.");
		}
		if (request.checked() == null && request.notApplicable() == null && !contentChange && !assigneeChange) {
			throw validation("checked", "바꿀 값이 없습니다.");
		}
		Checklist checklist = writable(companyId, preparationId);
		ItemRow item = item(checklist, itemId);
		requireVersion(item.lockVersion(), request.version());
		Instant now = clock.instant();
		if (request.notApplicable() != null && request.notApplicable() != item.notApplicable()) {
			// PRE-002 기본 항목만: 원문과 대조해 실제로 내지 않아도 되는 서류면 필수 개수·완료 판단에서 뺀다
			if (!DefaultChecklistItems.isDefault(item.itemKey())) {
				throw new BusinessException(CommonErrorCode.STATE_CONFLICT, "기본 항목만 해당 없음으로 표시할 수 있습니다.");
			}
			String before = item.status();
			repository.updateItemNotApplicable(itemId, request.notApplicable());
			String after = item.reviewRequired() ? "RECONFIRMATION_REQUIRED" : "UNCHECKED";
			repository.insertItemEvent(itemId, before, after, userId,
				request.notApplicable() ? "USER_NOT_APPLICABLE" : "USER_APPLICABLE", now);
		}
		if (assigneeChange) {
			UUID assignee = request.assigneeUserId();
			if (assignee != null) {
				requireAssignable(assignee, companyId);
			}
			repository.updateItemAssignee(itemId, assignee);
		}
		if (contentChange) {
			if (!item.userCreated()) {
				throw new BusinessException(CommonErrorCode.STATE_CONFLICT, "공고에서 만든 항목은 체크만 바꿀 수 있습니다.");
			}
			repository.updateItemContent(itemId,
				request.title() == null ? item.title() : requireText(request.title(), "title", 200),
				request.description() == null ? item.description() : optionalText(request.description(), "description", 2000),
				request.required() == null ? item.required() : request.required(),
				request.dueAt() == null ? item.dueAt() : request.dueAt());
		}
		if (request.checked() != null && request.checked() != "DONE".equals(item.completionStatus())) {
			String before = item.status();
			repository.updateItemCheck(itemId, request.checked(), false, now);
			String after = item.reviewRequired() ? "RECONFIRMATION_REQUIRED" : request.checked() ? "CHECKED" : "UNCHECKED";
			repository.insertItemEvent(itemId, before, after, userId, request.checked() ? "USER_CHECK" : "USER_UNCHECK", now);
		}
		return changed(checklist, itemId, userId);
	}

	// ---- PRE-007 정정 재확인 ----

	@Transactional
	public ItemChanged reconfirm(UUID userId, UUID companyId, UUID preparationId, UUID itemId, ReconfirmRequest request) {
		memberships.requireConnectedMember(userId, companyId);
		if (request == null || request.noticeVersionId() == null || request.checked() == null || request.version() == null) {
			throw validation("noticeVersionId", "noticeVersionId·checked·version은 필수입니다.");
		}
		Checklist checklist = writable(companyId, preparationId);
		requireCurrentNoticeVersion(checklist, request.noticeVersionId());
		ItemRow item = item(checklist, itemId);
		requireVersion(item.lockVersion(), request.version());
		if (!item.reviewRequired()) {
			throw new BusinessException(CommonErrorCode.STATE_CONFLICT, "재확인이 필요한 항목이 아닙니다.");
		}
		Instant now = clock.instant();
		repository.updateItemCheck(itemId, request.checked(), true, now);
		repository.insertItemEvent(itemId, "RECONFIRMATION_REQUIRED", request.checked() ? "CHECKED" : "UNCHECKED", userId,
			"USER_RECONFIRM:" + request.noticeVersionId(), now);
		return changed(checklist, itemId, userId);
	}

	// ---- PRE-004 제출 항목 확인 ----

	@Transactional
	public Verified verify(UUID userId, UUID companyId, UUID preparationId, VerificationRequest request) {
		memberships.requireConnectedMember(userId, companyId);
		if (request == null || request.noticeVersionId() == null || request.version() == null) {
			throw validation("noticeVersionId", "noticeVersionId·version은 필수입니다.");
		}
		Checklist checklist = writable(companyId, preparationId);
		requireCurrentNoticeVersion(checklist, request.noticeVersionId());
		requireVersion(checklist.lockVersion(), request.version());
		List<ItemRow> items = repository.items(checklist.id());
		int requiredCount = (int) items.stream().filter(ItemRow::countsAsRequired).count();
		boolean noRequired = Boolean.TRUE.equals(request.noRequiredItemsConfirmed());
		if (requiredCount == 0 && !noRequired) {
			throw validation("noRequiredItemsConfirmed", "필수 항목이 없으면 noRequiredItemsConfirmed: true가 필요합니다.");
		}
		if (requiredCount > 0 && noRequired) {
			throw validation("noRequiredItemsConfirmed", "필수 항목이 있어 '필수 항목 없음'으로 확인할 수 없습니다.");
		}
		String hash = itemSetHash(checklist.currentRevisionId(), items);
		String key = checklist.currentRevisionId() + ":" + hash;
		Optional<VerificationRow> existing = repository.findVerification(checklist.id(), key);
		boolean reused = existing.isPresent();
		if (!reused) {
			repository.insertVerification(checklist.id(), checklist.currentRevisionId(), userId, clock.instant(), noRequired,
				requiredCount, hash, key, HASH_SCHEMA);
		}
		Summary summary = settle(checklist, userId);
		VerificationRow row = repository.latestVerification(checklist.id())
			.filter(v -> v.hash().equals(hash) && v.revisionId().equals(checklist.currentRevisionId()))
			.or(() -> repository.findVerification(checklist.id(), key))
			.orElseThrow(() -> new IllegalStateException("제출 확인을 찾지 못했습니다: " + preparationId));
		return new Verified(verification(row, true), reused, summary);
	}

	// ---- PRE-003A 보관 자료 연결 ----

	@Transactional
	public ItemChanged linkDocument(UUID userId, UUID companyId, UUID preparationId, UUID itemId, UUID documentId) {
		memberships.requireConnectedMember(userId, companyId);
		Checklist checklist = writable(companyId, preparationId);
		item(checklist, itemId);
		if (!repository.companyDocumentUsable(companyId, documentId)) {
			throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND, "연결할 보관 자료가 없습니다.");
		}
		repository.confirmLink(itemId, documentId, userId, clock.instant());
		return changed(checklist, itemId, userId);
	}

	/**
	 * PRE-003B 보관 자료 자동 연결 제안. 준비의 모든 항목에 대해 규칙({@link DocumentSuggestionMatcher})으로 후보를 골라
	 * PROPOSED 연결로 남긴다. 확정은 사용자가 기존 연결 API(PROPOSED → CONFIRMED)로, 거절은 해제 API(PROPOSED → REJECTED)로 한다.
	 * 이미 제안·확정·거절된 문서는 다시 제안하지 않는다. 체크 상태는 바꾸지 않는다.
	 */
	@Transactional
	public java.util.List<a509.sai42.notice.preparation.PreparationViews.DocumentSuggestion> suggestDocuments(UUID userId,
		UUID companyId, UUID preparationId) {
		memberships.requireConnectedMember(userId, companyId);
		Checklist checklist = writable(companyId, preparationId);
		var documents = repository.suggestableDocuments(companyId);
		var created = new java.util.ArrayList<a509.sai42.notice.preparation.PreparationViews.DocumentSuggestion>();
		if (documents.isEmpty()) {
			return created;
		}
		java.time.Instant now = clock.instant();
		// PRE-003B 2차: 공고 마감일 기준 만료·시작 전·기업명 불일치 서류는 새 추천에서 뺀다(이미 연결된 것은 그대로)
		DocumentValidityJudge.Basis basis = validity.basis(companyId,
			documents.stream().map(DocumentSuggestionMatcher.Document::id).toList(), deadlineOf(summary(checklist)));
		for (ItemRow item : repository.items(checklist.id())) {
			String itemText = itemText(item);
			java.util.Set<UUID> excluded = new java.util.HashSet<>(repository.notSuggestableDocuments(item.id()));
			documents.stream().filter(d -> !basis.judge(d.id(), itemText).suggestable())
				.forEach(d -> excluded.add(d.id()));
			var suggestions = DocumentSuggestionMatcher.suggest(item.title(), item.description(), documents, excluded);
			for (var s : suggestions) {
				if (repository.insertProposal(item.id(), s.documentId(), s.score(), String.join(",", s.reasons()), now)) {
					DocumentValidityJudge.Judgement judged = basis.judge(s.documentId(), itemText);
					created.add(new a509.sai42.notice.preparation.PreparationViews.DocumentSuggestion(item.id(),
						s.documentId(), s.score(), s.reasons(), DocumentSuggestionMatcher.RULES_VERSION,
						judged.validity().name(), judged.validUntil()));
				}
			}
		}
		return created;
	}

	@Transactional
	public ItemChanged unlinkDocument(UUID userId, UUID companyId, UUID preparationId, UUID itemId, UUID documentId) {
		memberships.requireConnectedMember(userId, companyId);
		Checklist checklist = writable(companyId, preparationId);
		item(checklist, itemId);
		repository.releaseLink(itemId, documentId, clock.instant());
		return changed(checklist, itemId, userId);
	}

	// ---- PRE-008 중단·재개 ----

	@Transactional
	public Summary stop(UUID userId, UUID companyId, UUID preparationId) {
		CompanyAccess access = memberships.requireConnectedMember(userId, companyId);
		Checklist checklist = load(companyId, preparationId, true);
		if (access.companyRole() != CompanyRole.ADMIN && !userId.equals(checklist.startedBy())) {
			throw new BusinessException(CommonErrorCode.ROLE_NOT_ALLOWED, "준비를 시작한 사람이나 기업 관리자만 중단할 수 있습니다.");
		}
		if ("STOPPED".equals(checklist.status())) {
			return summary(checklist);
		}
		Instant now = clock.instant();
		repository.updateChecklist(checklist.id(), "STOPPED", false, now, readiness(checklist), true);
		repository.insertPreparationEvent(checklist.id(), "STOP", checklist.status(), "STOPPED", userId, "USER_STOP",
			checklist.currentRevisionId(), now);
		return summary(load(companyId, preparationId, false));
	}

	@Transactional
	public Summary resume(UUID userId, UUID companyId, UUID preparationId) {
		memberships.requireConnectedMember(userId, companyId);
		Checklist checklist = load(companyId, preparationId, true);
		if (!"STOPPED".equals(checklist.status())) {
			return summary(checklist);
		}
		if ("CANCELLED".equals(checklist.recordStatus())) {
			throw new BusinessException(CommonErrorCode.STATE_CONFLICT, "취소된 공고의 준비는 재개할 수 없습니다.");
		}
		Instant now = clock.instant();
		// 재개 시 현재 공고 버전 재검증: 더 새 공개 버전이 있으면 정정 반영(15.6)과 같은 규칙으로 맞춘다
		revisionSync.sync(checklist.id(), now);
		checklist = load(companyId, preparationId, true);
		repository.updateChecklist(checklist.id(), "IN_PROGRESS", true, null, readiness(checklist), true);
		repository.insertPreparationEvent(checklist.id(), "RESUME", "STOPPED", "IN_PROGRESS", userId, "USER_RESUME",
			checklist.currentRevisionId(), now);
		return settle(load(companyId, preparationId, true), userId);
	}

	/**
	 * 준비 삭제(11-16). 권한은 중단과 같다(시작한 사람이나 기업 관리자). 준비와 하위 기록을 실제로 지우며 되돌릴 수 없다.
	 * 저장 공고(103)·공고 메모는 그대로 둔다. 같은 공고로 다시 시작하면 새 준비가 열린다.
	 */
	@Transactional
	public Deleted delete(UUID userId, UUID companyId, UUID preparationId) {
		CompanyAccess access = memberships.requireConnectedMember(userId, companyId);
		Checklist checklist = load(companyId, preparationId, true);
		if (access.companyRole() != CompanyRole.ADMIN && !userId.equals(checklist.startedBy())) {
			throw new BusinessException(CommonErrorCode.ROLE_NOT_ALLOWED, "준비를 시작한 사람이나 기업 관리자만 삭제할 수 있습니다.");
		}
		repository.deleteChecklist(checklist.id());
		return new Deleted(checklist.id(), checklist.opportunityId());
	}

	// ---- PRE-004 담당자: 내 담당 항목 ----

	@Transactional(readOnly = true)
	public List<AssignedItem> assignedToMe(UUID userId, UUID companyId) {
		memberships.requireConnectedMember(userId, companyId);
		Map<UUID, List<LinkRow>> none = Map.of();
		var rows = repository.assignedItems(companyId, userId);
		Map<UUID, String> names = repository.displayNames(List.of(userId));
		return rows.stream()
			.map(r -> new AssignedItem(r.checklistId(), r.checklistStatus(), r.noticeTitle(), item(r.item(), none, null, Set.of(), names))) // 본인 담당: 호출자는 방금 연결 회원으로 확인됨
			.toList();
	}

	/** 담당자는 같은 기업의 연결 회원·관리자만(관리자 후보·승인 대기·다른 기업은 422). */
	private void requireAssignable(UUID assignee, UUID companyId) {
		try {
			memberships.requireConnectedMember(assignee, companyId);
		} catch (BusinessException e) {
			throw validation("assigneeUserId", "같은 기업의 승인된 회원만 담당자로 지정할 수 있습니다.");
		}
	}

	// ---- 내부 ----

	/** 대상 공고 해석. requirementRevisionId = 106이 달린 공고 버전(단위면 부모 공고 버전). */
	private Target resolveTarget(UUID noticeId) {
		Opportunity opportunity = repository.findOpportunity(noticeId)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
		if (opportunity.currentRevisionId() == null) {
			throw new BusinessException(CommonErrorCode.STATE_CONFLICT, "아직 공개된 공고 버전이 없습니다.");
		}
		if ("APPLICATION_UNIT".equals(opportunity.unitType())) {
			UUID announcement = repository.announcementOfUnitRevision(opportunity.currentRevisionId()).orElse(noticeId);
			UUID parentRevision = repository.findOpportunity(announcement).map(Opportunity::currentRevisionId)
				.orElse(opportunity.currentRevisionId());
			return new Target(opportunity, announcement, parentRevision);
		}
		List<UUID> units = repository.unitsOf(opportunity.currentRevisionId());
		if (units.size() > 1) {
			throw new BusinessException(CommonErrorCode.STATE_CONFLICT, "신청 단위가 여러 개인 공고입니다. 신청 단위로 준비를 시작해 주세요.",
				List.of(), Map.<String, Object>of("applicationUnitIds", units));
		}
		if (units.size() == 1) {
			Opportunity unit = repository.findOpportunity(units.getFirst())
				.orElseThrow(() -> new IllegalStateException("신청 단위를 찾지 못했습니다: " + units.getFirst()));
			return new Target(unit, noticeId, opportunity.currentRevisionId());
		}
		return new Target(opportunity, noticeId, opportunity.currentRevisionId());
	}

	private Checklist load(UUID companyId, UUID preparationId, boolean lock) {
		return repository.findChecklist(companyId, preparationId, lock)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
	}

	/** 잠그고, 중단된 준비면 거절. */
	private Checklist writable(UUID companyId, UUID preparationId) {
		Checklist checklist = load(companyId, preparationId, true);
		if ("STOPPED".equals(checklist.status())) {
			throw new BusinessException(CommonErrorCode.STATE_CONFLICT, "중단된 준비입니다. 재개한 뒤 바꿔 주세요.");
		}
		return checklist;
	}

	private ItemRow item(Checklist checklist, UUID itemId) {
		return repository.lockItem(checklist.id(), itemId)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
	}

	private ItemChanged changed(Checklist checklist, UUID itemId, UUID userId) {
		Summary summary = settle(checklist, userId);
		Map<UUID, List<LinkRow>> links = links(checklist.id());
		DocumentValidityJudge.Basis basis = validityBasis(checklist, links, summary);
		Item item = repository.items(checklist.id()).stream().filter(i -> i.id().equals(itemId)).findFirst()
			.map(i -> item(i, links, basis, disconnectedAssignees(checklist.companyId(), List.of(i)), assigneeNames(List.of(i))))
			.orElse(null);
		return new ItemChanged(item, summary);
	}

	/** 연결된 서류의 유효기간 판정 기준(PRE-003B 2차). 연결이 없으면 null(BE1 조회 생략). */
	private DocumentValidityJudge.Basis validityBasis(Checklist checklist, Map<UUID, List<LinkRow>> links,
		Summary summary) {
		List<UUID> documentIds = links.values().stream().flatMap(List::stream).map(LinkRow::documentId).toList();
		return documentIds.isEmpty() ? null : validity.basis(checklist.companyId(), documentIds, deadlineOf(summary));
	}

	private static java.time.Instant deadlineOf(Summary summary) {
		return summary.representativeDeadline() == null ? null : summary.representativeDeadline().at();
	}

	private static String itemText(ItemRow item) {
		return item.title() + " " + (item.description() == null ? "" : item.description());
	}

	/** 변경 뒤 완료 여부·제출 확인 상태를 다시 계산하고 준비 version을 올린다. */
	private Summary settle(Checklist checklist, UUID userId) {
		List<ItemRow> items = repository.items(checklist.id());
		Optional<VerificationRow> latest = repository.latestVerification(checklist.id());
		String readiness = verificationStatus(checklist, items, latest);
		boolean allRequiredDone = items.stream().filter(ItemRow::countsAsRequired).allMatch(ItemRow::done);
		String next = "VERIFIED".equals(readiness) && allRequiredDone ? "COMPLETED" : "IN_PROGRESS";
		Instant now = clock.instant();
		repository.updateChecklist(checklist.id(), next, true, null, readiness, false);
		if (!next.equals(checklist.status())) {
			repository.insertPreparationEvent(checklist.id(), "COMPLETED".equals(next) ? "COMPLETE" : "REOPEN",
				checklist.status(), next, userId, "COMPLETED".equals(next) ? "ALL_REQUIRED_DONE" : "REQUIREMENT_CHANGED",
				checklist.currentRevisionId(), now);
		}
		return summary(load(checklist.companyId(), checklist.id(), false));
	}

	private String readiness(Checklist checklist) {
		return verificationStatus(checklist, repository.items(checklist.id()), repository.latestVerification(checklist.id()));
	}

	private String verificationStatus(Checklist checklist, List<ItemRow> items, Optional<VerificationRow> latest) {
		if (latest.isEmpty()) {
			return "NOT_VERIFIED";
		}
		boolean current = latest.get().revisionId().equals(checklist.currentRevisionId())
			&& latest.get().hash().equals(itemSetHash(checklist.currentRevisionId(), items));
		return current ? "VERIFIED" : "RECONFIRMATION_REQUIRED";
	}

	/**
	 * acl-item-set-v1: 공고 버전 + 항목마다 (id, 종류, 필수, 제목, 설명, 기한, 적용 버전)을 id 순으로 이은 문자열의 SHA-256. 체크 상태는
	 * 넣지 않는다(체크만 바꾸면 확인을 다시 받지 않음, 7.5). 필수는 "해당 없음"을 뺀 값({@code countsAsRequired})이라, 기본 항목을
	 * 해당 없음으로 바꾸면 필수 집합이 바뀌어 확인을 다시 받는다(해당 없음이 없으면 기존 해시와 같다).
	 */
	static String itemSetHash(UUID revisionId, List<ItemRow> items) {
		StringBuilder sb = new StringBuilder(HASH_SCHEMA).append('\n').append(revisionId).append('\n');
		items.stream().sorted(Comparator.comparing(i -> i.id().toString())).forEach(i -> sb.append(i.id()).append('\u001f')
			.append(i.itemType()).append('\u001f').append(i.countsAsRequired()).append('\u001f').append(i.title()).append('\u001f')
			.append(Objects.toString(i.description(), "")).append('\u001f').append(Objects.toString(i.dueAt(), ""))
			.append('\u001f').append(i.originRevisionId()).append('\n'));
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
				.digest(sb.toString().getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	private Summary summary(Checklist checklist) {
		return summary(checklist, repository.items(checklist.id()), repository.latestVerification(checklist.id()));
	}

	private Summary summary(Checklist c, List<ItemRow> items, Optional<VerificationRow> latest) {
		UUID announcementId = announcementId(c);
		return summary(c, items, latest, announcementId, timings.read(List.of(announcementId)).get(announcementId));
	}

	/**
	 * @param timing 공고(ANNOUNCEMENT)의 탐색 상태·대표 마감(공고 목록과 같은 규칙). 공개 버전이 없으면 null
	 */
	private Summary summary(Checklist c, List<ItemRow> items, Optional<VerificationRow> latest, UUID announcementId,
		NoticeTiming timing) {
		List<ItemRow> required = items.stream().filter(ItemRow::countsAsRequired).toList();
		return new Summary(c.id(), c.opportunityId(), announcementId, c.noticeNo(), c.title(),
			"CANCELLED".equals(c.recordStatus()), c.currentRevisionId(), c.status(), verificationStatus(c, items, latest),
			required.size(), (int) required.stream().filter(ItemRow::done).count(),
			(int) items.stream().filter(ItemRow::reviewRequired).count(), c.startedAt(), c.startedBy(), c.closedAt(),
			c.lifecycleSeq(), c.lockVersion(), timing == null ? null : timing.status(),
			timing == null ? null : timing.statusReason(), timing == null ? null : timing.representativeDeadline(),
			timing != null && timing.corrected(), timing == null ? null : timing.currentOrder(),
			timing == null ? null : timing.currentVersionFinalizedAt(), null, timing == null ? null : timing.organization());
	}

	/** 준비 대상의 공고(ANNOUNCEMENT) id. 신청 단위 준비면 그 단위 버전의 부모 공고, 아니면 준비 대상 자체. */
	private UUID announcementId(Checklist c) {
		return repository.announcementOfUnitRevision(c.currentRevisionId()).orElse(c.opportunityId());
	}

	private Detail detail(Checklist checklist) {
		List<ItemRow> items = repository.items(checklist.id());
		Optional<VerificationRow> latest = repository.latestVerification(checklist.id());
		Map<UUID, List<LinkRow>> links = links(checklist.id());
		boolean current = "VERIFIED".equals(verificationStatus(checklist, items, latest));
		Summary summary = summary(checklist, items, latest);
		DocumentValidityJudge.Basis basis = validityBasis(checklist, links, summary);
		Set<UUID> disconnected = disconnectedAssignees(checklist.companyId(), items);
		Map<UUID, String> names = assigneeNames(items);
		return new Detail(summary, items.stream().map(i -> item(i, links, basis, disconnected, names)).toList(),
			latest.map(v -> verification(v, current)).orElse(null),
			repository.requirementSource(checklist.currentRevisionId()));
	}

	private Map<UUID, List<LinkRow>> links(UUID checklistId) {
		return repository.links(checklistId).stream().collect(Collectors.groupingBy(LinkRow::itemId));
	}

	/** @param basis 연결 서류 유효기간 판정 기준. null이면 UNKNOWN(연결 없음·담당 목록) */
	/**
	 * 지금은 이 기업의 연결 회원·관리자가 아닌 담당자(일반 회원 제외·탈퇴·관리자 이의제기 연결 종료 등). BE1이 회원 이탈을 알리지 않으므로
	 * 조회할 때 판정한다(담당자 값은 지우지 않음 → 다시 연결되면 원래대로). 예외를 던지는 require* 대신 findCurrentMembership을 써서
	 * 쓰기 트랜잭션이 롤백 표시되지 않게 한다.
	 */
	private Set<UUID> disconnectedAssignees(UUID companyId, List<ItemRow> items) {
		return items.stream().map(ItemRow::assigneeUserId).filter(Objects::nonNull).distinct()
			.filter(user -> memberships.findCurrentMembership(user)
				.filter(m -> m.companyId().equals(companyId) && m.isConnectedMember()).isEmpty())
			.collect(Collectors.toSet());
	}

	/** 담당자 표시 이름(BE1 공용 표기, 탈퇴한 회원은 "탈퇴한 회원"). */
	private Map<UUID, String> assigneeNames(List<ItemRow> items) {
		return repository.displayNames(items.stream().map(ItemRow::assigneeUserId).filter(Objects::nonNull).distinct().toList());
	}

	private static Item item(ItemRow i, Map<UUID, List<LinkRow>> links, DocumentValidityJudge.Basis basis,
		Set<UUID> disconnectedAssignees, Map<UUID, String> assigneeNames) {
		String itemText = itemText(i);
		return new Item(i.id(), i.itemKey(), i.itemType(), i.title(), i.description(), i.required(), i.dueAt(), i.status(),
			"DONE".equals(i.completionStatus()), i.creationSource(), i.submissionRequirementId(), i.assigneeUserId(),
			i.displayOrder(),
			i.lockVersion(), links.getOrDefault(i.id(), List.of()).stream().map(l -> {
				DocumentValidityJudge.Judgement judged = basis == null ? DocumentValidityJudge.Judgement.UNKNOWN
					: basis.judge(l.documentId(), itemText);
				return new LinkedDocument(l.documentId(), l.linkStatus(), l.linkedAt(), judged.validity().name(),
					judged.validUntil(), judged.reviewPending());
			}).toList(), i.requiredCondition(),
			i.requiredness(), REQUIREDNESS_UNKNOWN.equals(i.requiredness()), DefaultChecklistItems.isDefault(i.itemKey()),
			i.assigneeUserId() == null ? null : !disconnectedAssignees.contains(i.assigneeUserId()), i.notApplicable(),
			i.assigneeUserId() == null ? null : assigneeNames.get(i.assigneeUserId()));
	}

	private static Verification verification(VerificationRow v, boolean current) {
		return new Verification(v.id(), v.revisionId(), v.verifiedAt(), v.verifiedBy(), v.noRequired(), v.requiredCount(),
			v.schemaVersion(), current);
	}

	private Started started(Checklist checklist, boolean created) {
		Summary s = summary(checklist);
		return new Started(s.preparationId(), created, s.status(), s.lifecycleSeq(), s.checklistVerificationStatus(),
			s.requiredCount(), s.completedRequiredCount(), null, s.noticeId(), s.announcementId());
	}

	private static void requireCurrentNoticeVersion(Checklist checklist, UUID noticeVersionId) {
		if (!checklist.currentRevisionId().equals(noticeVersionId)) {
			throw new BusinessException(PreparationErrorCode.NOTICE_VERSION_CHANGED,
				PreparationErrorCode.NOTICE_VERSION_CHANGED.message(), List.of(),
				Map.<String, Object>of("currentNoticeVersionId", checklist.currentRevisionId()));
		}
	}

	private static void requireVersion(long current, Long requested) {
		if (requested == null || current != requested) {
			throw new BusinessException(CommonErrorCode.VERSION_CONFLICT);
		}
	}

	private static String requireText(String value, String field, int max) {
		if (value == null || value.isBlank()) {
			throw validation(field, field + "은(는) 필수입니다.");
		}
		return optionalText(value, field, max);
	}

	private static String optionalText(String value, String field, int max) {
		if (value == null) {
			return null;
		}
		String trimmed = value.strip();
		if (trimmed.length() > max) {
			throw validation(field, field + "은(는) " + max + "자 이하입니다.");
		}
		return trimmed.isEmpty() ? null : trimmed;
	}

	private static BusinessException validation(String field, String message) {
		return new BusinessException(CommonErrorCode.VALIDATION_ERROR, CommonErrorCode.VALIDATION_ERROR.message(),
			List.of(new FieldErrorDetail(field, message)));
	}

	/**
	 * @param announcementId        공고(ANNOUNCEMENT) id — 자동 저장 대상
	 * @param requirementRevisionId 106이 달린 공고 버전
	 */
	private record Target(Opportunity opportunity, UUID announcementId, UUID requirementRevisionId) {
	}
}
