package a509.sai42.company.profile.supplement;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.analysis.AnalysisInvalidation;
import a509.sai42.common.analysis.AnalysisInvalidation.Target;
import a509.sai42.common.analysis.AnalysisInvalidator;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.idempotency.ClaimResult.Claim;
import a509.sai42.common.idempotency.IdempotencyService;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.company.profile.ProfileFinalizer;
import a509.sai42.company.profile.ProfileFinalizer.PublicValue;
import a509.sai42.company.profile.supplement.ProfileItemRepository.NewRow;
import a509.sai42.company.profile.supplement.ProfileItemRepository.StoredRow;
import a509.sai42.company.profile.supplement.SupplementFields.Normalized;
import a509.sai42.company.profile.view.ProfileSourceLabels;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 기업 정보 직접 보완(API 명세 6.11, CMP-003). 연결 회원·관리자가 입력하고, 같은 트랜잭션에서 프로필을 다시 확정해
 * 재분석 요청(10.1 COMPANY_PROFILE_CHANGED, 요청자 = 입력한 회원)을 남긴다.
 * <ul>
 *   <li>입력값이 같은 항목·범위의 현재 공공 값과 다르면 저장하지 않고 409 SOURCE_CONFLICT(details에 공공 값).
 *       회원이 확인하고 confirmConflict와 그때 본 공공 관측 ID를 보내면 저장한다(확인 기록 050)</li>
 *   <li>대표값 규칙(공공 대표·회원 대표·충돌)은 확정({@link ProfileFinalizer})이 정한다</li>
 * </ul>
 */
@Service
public class ProfileItemService {

	static final String RESOURCE_TYPE = "PROFILE_ITEM";
	static final String CHANGE_REASON = "USER_SUPPLEMENT";
	// 응답 sourceType 외부 표기(내부 USER_SUPPLEMENT, 항목 사전 4장)
	static final String USER_INPUT = "USER_INPUT";
	static final String ACTIVE = "ACTIVE";
	static final String DELETED = "DELETED";
	// 10.2 무효화 사유·대상 종류
	static final String INVALIDATION_REASON = "COMPANY_PROFILE_ITEM_DELETED";
	static final String INVALIDATION_TARGET = "COMPANY_PROFILE_ITEM";

	private final MembershipQueryService memberships;
	private final ProfileItemRepository items;
	private final ProfileFinalizer finalizer;
	private final IdempotencyService idempotency;
	private final JsonMapper jsonMapper;
	private final Clock clock;
	private final AnalysisInvalidator invalidator;

	public ProfileItemService(MembershipQueryService memberships, ProfileItemRepository items,
		ProfileFinalizer finalizer, IdempotencyService idempotency, JsonMapper jsonMapper, Clock clock,
		AnalysisInvalidator invalidator) {
		this.memberships = memberships;
		this.items = items;
		this.finalizer = finalizer;
		this.idempotency = idempotency;
		this.jsonMapper = jsonMapper;
		this.clock = clock;
		this.invalidator = invalidator;
	}

	/**
	 * @param claim 멱등 키로 선점한 요청이면 그 선점(같은 트랜잭션에서 완료 기록). 키가 없으면 null
	 */
	@Transactional
	public ProfileItem create(Claim claim, UUID userId, UUID companyId, CreateCommand command) {
		memberships.requireConnectedMember(userId, companyId);
		// 공공 값 확인부터 재확정까지 같은 기업 잠금 아래서 한다(그 사이 수집 확정이 공공 값을 바꾸지 않게)
		finalizer.lockCompany(companyId);
		// 잠금을 기다리는 사이 내보내졌거나 탈퇴했으면 막는다
		memberships.requireConnectedMember(userId, companyId);
		UUID itemId = IdGenerator.newId();
		Normalized normalized = SupplementFields.validate(command.field(), command.category(), command.scope(),
			command.value(), itemId);
		String scopeJson = jsonMapper.writeValueAsString(normalized.scope());
		String valueJson = items.canonicalJson(jsonMapper.writeValueAsString(normalized.value()));
		UUID acknowledged = checkConflict(companyId, command.field(), scopeJson, valueJson, command.confirmConflict(),
			command.acknowledgedObservationId());

		Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
		UUID rowId = IdGenerator.newId();
		items.insert(new NewRow(rowId, companyId, userId, command.field(), valueJson, scopeJson, now, null, itemId, 1,
			ACTIVE, acknowledged));
		UUID dispatchRequestId = refinalize(companyId, userId, false);
		if (claim != null) {
			idempotency.complete(claim, RESOURCE_TYPE, rowId, 201);
		}
		return toItem(items.find(companyId, rowId).orElseThrow(), dispatchRequestId);
	}

	/**
	 * 값을 고친다(CMP-004). 같은 항목 ID에 버전을 올린 새 행을 만들고 이전 행을 대체한다(범위는 그대로).
	 * 연결 회원이면 누구나 고친다(새 버전의 입력자로 남는다). 보낸 버전이 최신과 다르면 412 VERSION_CONFLICT.
	 */
	@Transactional
	public ProfileItem update(UUID userId, UUID companyId, UUID itemId, UpdateCommand command) {
		finalizer.lockCompany(companyId);
		StoredRow latest = editable(userId, companyId, itemId, command.itemVersion());
		JsonNode value = SupplementFields.validateValue(latest.field(), command.value());
		String valueJson = items.canonicalJson(jsonMapper.writeValueAsString(value));
		UUID acknowledged = checkConflict(companyId, latest.field(), latest.scopeJson(), valueJson,
			command.confirmConflict(), command.acknowledgedObservationId());

		UUID rowId = IdGenerator.newId();
		items.insert(new NewRow(rowId, companyId, userId, latest.field(), valueJson, latest.scopeJson(),
			clock.instant().truncatedTo(ChronoUnit.MICROS), latest.id(), itemId, latest.version() + 1, ACTIVE,
			acknowledged));
		UUID dispatchRequestId = refinalize(companyId, userId, false);
		return toItem(items.find(companyId, rowId).orElseThrow(), dispatchRequestId);
	}

	/**
	 * 지운다(CMP-004). item_status DELETED인 새 버전을 남기고(이전 기록과 과거 확정본은 그대로) 다시 확정한다.
	 * 순서(10.2 잠금 순서): 그 항목을 근거로 쓴 분석 무효화 → 기업 잠금 → 버전 재확인 → 삭제 기록·재확정·재분석 요청(REMOVED).
	 * 무효화가 실패하거나 분석 무효화 구현이 없으면(운영) 503으로 전체를 되돌린다.
	 */
	@Transactional
	public DeletedItem delete(UUID userId, UUID companyId, UUID itemId, long itemVersion) {
		return delete(userId, companyId, itemId, itemVersion, () -> {
		});
	}

	/**
	 * 기업을 잠근 뒤 호출한 쪽 확인을 한 번 더 하고 지운다(관리자 변경 재확인 삭제: 관리자·보류 상태 재확인).
	 * 확인이 예외를 던지면 무효화까지 함께 되돌린다.
	 *
	 * @param afterLock 잠근 뒤 실행할 확인
	 */
	@Transactional
	public DeletedItem delete(UUID userId, UUID companyId, UUID itemId, long itemVersion, Runnable afterLock) {
		StoredRow latest = editable(userId, companyId, itemId, itemVersion);
		Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
		Long invalidated = invalidate(companyId, itemId, now);
		finalizer.lockCompany(companyId);
		// 잠금 전에 확인한 연결이 그사이 끝났거나(내보내기·탈퇴) 읽은 버전이 바뀌었으면 무효화까지 함께 되돌린다
		memberships.requireConnectedMember(userId, companyId);
		if (items.findLatest(companyId, itemId).map(StoredRow::version).orElse(-1L) != latest.version()) {
			throw new BusinessException(CommonErrorCode.VERSION_CONFLICT);
		}
		afterLock.run();
		long version = latest.version() + 1;
		items.insert(new NewRow(IdGenerator.newId(), companyId, userId, latest.field(), latest.valueJson(),
			latest.scopeJson(), now, latest.id(), itemId, version, DELETED, null));
		UUID dispatchRequestId = refinalize(companyId, userId, true);
		return new DeletedItem(itemId, version, DELETED, invalidated, dispatchRequestId);
	}

	/**
	 * 마지막 회원이 떠난 기업 정리 1단계: 최신이 ACTIVE인 항목마다 분석 무효화. 기업 잠금 전에 부른다(같은 트랜잭션).
	 */
	public void invalidateAllForAbandonment(UUID companyId, Instant now) {
		items.findLatestActive(companyId).forEach(row -> invalidate(companyId, row.itemId(), now));
	}

	/**
	 * 마지막 회원이 떠난 기업 정리 2단계: 기업을 잠근 뒤 남은 ACTIVE 항목에 삭제 버전을 더한다(입력자는 마지막 입력자).
	 * 재확정은 호출한 쪽이 한 번에 한다.
	 */
	public void deleteAllForAbandonment(UUID companyId, Instant now) {
		// 무효화 때 읽은 목록을 쓰지 않고 기업 잠금 뒤 다시 읽는다(그사이 문서 삭제로 빠진 항목은 제외된다)
		for (ProfileItemRepository.DocumentRow row : items.findLatestActive(companyId)) {
			items.insert(new NewRow(IdGenerator.newId(), companyId, row.authorId(), row.field(), row.valueJson(),
				row.scopeJson(), now, row.rowId(), row.itemId(), row.itemVersion() + 1, DELETED, null));
		}
	}

	private Long invalidate(UUID companyId, UUID itemId, Instant now) {
		return invalidator.invalidate(new AnalysisInvalidation(IdGenerator.newId(), INVALIDATION_REASON, companyId,
			new Target(INVALIDATION_TARGET, itemId.toString()), now));
	}

	// 고치거나 지울 수 있는 최신 행. 연결 회원이면 누구나(바꾼 회원은 새 버전의 입력자로 남음), 보낸 버전이 최신이어야 한다
	private StoredRow editable(UUID userId, UUID companyId, UUID itemId, long itemVersion) {
		memberships.requireConnectedMember(userId, companyId);
		StoredRow latest = items.findLatest(companyId, itemId).filter(row -> ACTIVE.equals(row.status()))
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
		if (itemVersion != latest.version()) {
			throw new BusinessException(CommonErrorCode.VERSION_CONFLICT);
		}
		return latest;
	}

	/**
	 * 같은 멱등 키 재요청. 저장한 행을 현재 권한으로 다시 읽는다(재분석 요청 ID는 처음 응답에만).
	 */
	@Transactional(readOnly = true)
	public ProfileItem replay(UUID userId, UUID companyId, UUID rowId) {
		memberships.requireConnectedMember(userId, companyId);
		return items.find(companyId, rowId).map(row -> toItem(row, null))
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
	}

	/**
	 * 공공 값과 다르면 확인을 요구한다. 확인했으면 회원이 본 공공 관측 ID를 돌려준다(그 값이 지금 공공 값과 같아야 함).
	 *
	 * @return 050에 남길 확인한 공공 관측 ID. 공공 값이 없거나 같으면 null
	 */
	private UUID checkConflict(UUID companyId, String field, String scopeJson, String valueJson, boolean confirm,
		UUID acknowledgedObservationId) {
		Optional<PublicValue> current = finalizer.currentPublicValue(companyId, field, scopeJson);
		if (current.isEmpty() || current.get().valueJson().equals(valueJson)) {
			return null;
		}
		PublicValue publicValue = current.get();
		// 회원이 본 공공 값이 지금도 같은 값이면 확인으로 본다(재수집으로 관측 ID만 바뀐 경우 포함)
		boolean acknowledged = confirm && acknowledgedObservationId != null
			&& items.observationValue(companyId, acknowledgedObservationId, field, scopeJson)
			.filter(publicValue.valueJson()::equals).isPresent();
		if (!acknowledged) {
			throw new BusinessException(ProfileItemErrorCode.SOURCE_CONFLICT,
				ProfileItemErrorCode.SOURCE_CONFLICT.message(), List.of(), conflictDetails(field, publicValue));
		}
		return acknowledgedObservationId;
	}

	private Map<String, Object> conflictDetails(String field, PublicValue publicValue) {
		Map<String, Object> details = new LinkedHashMap<>();
		details.put("publicValue", jsonMapper.readTree(publicValue.valueJson()));
		details.put("sourceType", publicValue.sourceType());
		details.put("sourceLabel", ProfileSourceLabels.of(field, publicValue.sourceType()));
		LocalDate effectiveDate = publicValue.basisDate();
		details.put("effectiveDate", effectiveDate == null ? null : effectiveDate.toString());
		details.put("observationId", publicValue.observationId());
		return details;
	}

	// 연결 회원용 확정 버전의 재분석 요청 ID(내용이 같아 보내지 않았으면 null)
	private UUID refinalize(UUID companyId, UUID userId, boolean removed) {
		return finalizer.finalizeForMemberChange(companyId, CHANGE_REASON, userId, removed);
	}

	private ProfileItem toItem(StoredRow row, UUID dispatchRequestId) {
		return new ProfileItem(row.itemId(), row.version(), row.field(), SupplementFields.categoryOf(row.field()),
			jsonMapper.readTree(row.scopeJson()), jsonMapper.readTree(row.valueJson()), USER_INPUT,
			new Author(row.authorName()), row.submittedAt(), dispatchRequestId);
	}

	/**
	 * @param category                  보내지 않으면 null(서버가 항목으로 정한다)
	 * @param confirmConflict           공공 값과 다른 값을 회원이 확인했으면 true
	 * @param acknowledgedObservationId 409 응답 details.observationId(회원이 본 공공 값)
	 */
	public record CreateCommand(String field, String category, JsonNode scope, JsonNode value,
								boolean confirmConflict, UUID acknowledgedObservationId) {
	}

	/**
	 * 6.11 응답. sourceType은 외부 표기 USER_INPUT(내부 USER_SUPPLEMENT).
	 *
	 * @param dispatchRequestId 재분석 요청 ID(6.20). 프로필 내용이 그대로라 보내지 않았으면 null
	 */
	/**
	 * @param itemVersion 고치려는 최신 버전(조회·입력 응답의 itemVersion)
	 */
	public record UpdateCommand(long itemVersion, JsonNode value, boolean confirmConflict,
								UUID acknowledgedObservationId) {
	}

	public record ProfileItem(UUID itemId, long itemVersion, String field, String category, JsonNode scope,
							  JsonNode value, String sourceType, Author createdBy, Instant createdAt,
							  UUID dispatchRequestId) {
	}

	public record Author(String name) {
	}

	/**
	 * 삭제 응답.
	 *
	 * @param itemVersion              삭제 기록의 버전
	 * @param invalidatedAnalysisCount 무효로 바꾼 분석 수(10.2). 분석 무효화 구현이 없어 건너뛰었으면(로컬·테스트) null
	 * @param dispatchRequestId        재분석 요청 ID(REMOVED). 프로필 내용이 그대로라 보내지 않았으면 null
	 */
	public record DeletedItem(UUID itemId, long itemVersion, String itemStatus, Long invalidatedAnalysisCount,
							  UUID dispatchRequestId) {
	}
}
