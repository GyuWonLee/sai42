package a509.sai42.company.profile.supplement;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.analysis.AnalysisInvalidation;
import a509.sai42.common.analysis.AnalysisInvalidation.Target;
import a509.sai42.common.analysis.AnalysisInvalidator;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.api.CompanyProfileQueryService;
import a509.sai42.company.api.CompanyProfileSnapshot;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.profile.ProfileExclusionRepository;
import a509.sai42.company.profile.ProfileExclusionRepository.Exclusion;
import a509.sai42.company.profile.ProfileFinalizer;
import a509.sai42.company.profile.ProfileSourceTypes;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 자동 수집 항목 삭제(기업 정보 직접 보완). 원천·관측은 그대로 두고 제외 기록(company_profile_exclusions)을 남겨 프로필 확정에서
 * 뺀다. 다시 수집해도 빠진 채로 남고, 되돌리기는 지원하지 않는다.
 * <ul>
 *   <li>대상: 수행 이력(조달·NTIS, recordId), KIPRIS 특허(출원번호), 범위 있는 공공 항목 값(지점 지역, field·scope).
 *       회원이 입력한 보완값은 기존 보완값 삭제로 지운다</li>
 *   <li>연결 회원이면 누구나. 지운 회원과 시각을 남기고 응답에 이름을 준다</li>
 *   <li>대상은 최신 확정본(연결 회원용, 없으면 공개용)에 있어야 한다. 이미 지웠으면 그 기록을 그대로 돌려준다</li>
 *   <li>순서는 보완값 삭제와 같다: 분석 무효화(10.2) → 기업 잠금 → 제외 기록 → 재확정·재분석 요청(REMOVED)</li>
 * </ul>
 */
@Service
public class CollectedItemExclusionService {

	// 10.2 무효화 대상 종류. id는 "{targetType}:{targetKey}"
	static final String INVALIDATION_TARGET = "COMPANY_COLLECTED_ITEM";
	// 지점 지역처럼 범위마다 값이 따로 있는 목록형 공공 항목만 지운다(단일 값은 회원이 보완값으로 고친다)
	static final Set<String> VALUE_FIELDS = Set.of(ProfileFields.BRANCH_REGIONS);
	private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
	};

	private final MembershipQueryService memberships;
	private final CompanyProfileQueryService profiles;
	private final ProfileExclusionRepository exclusions;
	private final ProfileFinalizer finalizer;
	private final AnalysisInvalidator invalidator;
	private final JsonMapper jsonMapper;
	private final Clock clock;

	public CollectedItemExclusionService(MembershipQueryService memberships, CompanyProfileQueryService profiles,
		ProfileExclusionRepository exclusions, ProfileFinalizer finalizer, AnalysisInvalidator invalidator,
		JsonMapper jsonMapper, Clock clock) {
		this.memberships = memberships;
		this.profiles = profiles;
		this.exclusions = exclusions;
		this.finalizer = finalizer;
		this.invalidator = invalidator;
		this.jsonMapper = jsonMapper;
		this.clock = clock;
	}

	/**
	 * 순서는 보완값 삭제(ProfileItemService.delete)와 같다(10.2 잠금 순서). 바꿀 때 함께 맞춘다.
	 */
	@Transactional
	public Outcome exclude(UUID userId, UUID companyId, ExcludeCommand command) {
		memberships.requireConnectedMember(userId, companyId);
		Target target = target(command);
		String type = command.targetType().name();
		Optional<Exclusion> existing = exclusions.find(companyId, type, target.key());
		if (existing.isPresent()) {
			return new Outcome(false, excluded(command, target, existing.get(), null, null));
		}
		if (!present(companyId, command.targetType(), target)) {
			throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);
		}
		Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
		Long invalidated = invalidator.invalidate(new AnalysisInvalidation(IdGenerator.newId(),
			ProfileItemService.INVALIDATION_REASON, companyId,
			new AnalysisInvalidation.Target(INVALIDATION_TARGET, type + ":" + target.key()), now));
		finalizer.lockCompany(companyId);
		// 잠금 전에 확인한 연결이 그사이 끝났으면(내보내기·탈퇴) 무효화까지 함께 되돌린다
		memberships.requireConnectedMember(userId, companyId);
		// 확인과 잠금 사이에 다른 요청이 먼저 지웠으면 그 기록을 돌려준다(무효화는 같은 대상이라 다시 해도 같음)
		boolean created = exclusions.insert(companyId, type, target.key(), userId, now);
		UUID dispatchRequestId = created
			? finalizer.finalizeForMemberChange(companyId, ProfileItemService.CHANGE_REASON, userId, true) : null;
		Exclusion exclusion = exclusions.find(companyId, type, target.key()).orElseThrow();
		return new Outcome(created, excluded(command, target, exclusion, created ? invalidated : null,
			dispatchRequestId));
	}

	// 대상 키와(항목 값이면) 범위. 형식이 틀리면 400
	private Target target(ExcludeCommand command) {
		return switch (command.targetType()) {
			case PERFORMANCE_RECORD -> {
				try {
					yield new Target(UUID.fromString(required(command.targetKey())).toString(), null);
				} catch (IllegalArgumentException e) {
					throw new BusinessException(CommonErrorCode.INVALID_REQUEST, "targetKey는 수행 이력 recordId입니다.");
				}
			}
			case PATENT -> new Target(required(command.targetKey()).strip(), null);
			case PROFILE_VALUE -> {
				if (!VALUE_FIELDS.contains(command.field()) || command.scope() == null || !command.scope().isObject()) {
					throw new BusinessException(CommonErrorCode.INVALID_REQUEST,
						"지울 수 있는 항목은 " + VALUE_FIELDS + "이고 scope가 필요합니다.");
				}
				yield new Target(exclusions.valueKey(command.field(), jsonMapper.writeValueAsString(command.scope())),
					jsonMapper.convertValue(command.scope(), MAP));
			}
		};
	}

	private static String required(String value) {
		if (value == null || value.isBlank()) {
			throw new BusinessException(CommonErrorCode.INVALID_REQUEST, "targetKey가 필요합니다.");
		}
		return value;
	}

	// 최신 확정본(연결 회원용, 없으면 공개용)에 있는 자동 수집 값인지(회원 입력 보완값은 보완값 삭제로 지운다)
	private boolean present(UUID companyId, TargetType type, Target target) {
		Optional<CompanyProfileSnapshot> latest = profiles.findLatestProfile(companyId, DataBasis.COMPANY_SHARED)
			.or(() -> profiles.findLatestProfile(companyId, DataBasis.PUBLIC_ONLY));
		if (latest.isEmpty()) {
			return false;
		}
		CompanyProfileSnapshot profile = latest.get();
		return switch (type) {
			case PERFORMANCE_RECORD -> profiles.findPerformanceRecords(companyId, profile.dataBasis()).stream()
				.filter(record -> !ProfileSourceTypes.USER_SUPPLEMENT.equals(record.sourceType()))
				.anyMatch(record -> record.recordId().toString().equals(target.key()));
			case PATENT -> profile.items(ProfileFields.PATENTS).stream()
				.filter(item -> item.scope().isEmpty() && item.value() instanceof List<?>)
				.flatMap(item -> ((List<?>) item.value()).stream())
				.anyMatch(patent -> patent instanceof Map<?, ?> map && target.key().equals(map.get("applicationNo")));
			case PROFILE_VALUE -> profile.items(ProfileFields.BRANCH_REGIONS).stream()
				.anyMatch(item -> !ProfileSourceTypes.USER_SUPPLEMENT.equals(item.sourceType())
					&& target.scope().equals(item.scope()));
		};
	}

	private static ExcludedItem excluded(ExcludeCommand command, Target target, Exclusion exclusion,
		Long invalidated, UUID dispatchRequestId) {
		boolean value = command.targetType() == TargetType.PROFILE_VALUE;
		return new ExcludedItem(command.targetType(), value ? null : target.key(), value ? command.field() : null,
			value ? command.scope() : null, new ProfileItemService.Author(exclusion.excludedByName()),
			exclusion.excludedAt(), invalidated, dispatchRequestId);
	}

	/**
	 * @param key   제외 키(recordId, 출원번호, 항목 키|scope_key)
	 * @param scope 항목 값이면 범위, 아니면 null
	 */
	private record Target(String key, Map<String, Object> scope) {
	}

	/**
	 * @param created 이번 요청으로 새로 지웠으면 true(이미 지운 항목이면 false)
	 */
	public record Outcome(boolean created, ExcludedItem item) {
	}

	public enum TargetType {
		PERFORMANCE_RECORD,
		PATENT,
		PROFILE_VALUE
	}

	/**
	 * @param targetKey 수행 이력 recordId 또는 특허 출원번호(PROFILE_VALUE는 비움)
	 * @param field     PROFILE_VALUE의 항목 키(branchRegions)
	 * @param scope     PROFILE_VALUE의 범위(조회 응답 그대로)
	 */
	public record ExcludeCommand(TargetType targetType, String targetKey, String field, JsonNode scope) {
	}

	/**
	 * @param excludedBy               지운 회원
	 * @param invalidatedAnalysisCount 무효로 바꾼 분석 수(10.2). 이미 지운 항목이거나 분석 무효화 구현이 없으면(로컬·테스트) null
	 * @param dispatchRequestId        재분석 요청 ID(REMOVED). 이미 지운 항목이거나 프로필 내용이 그대로면 null
	 */
	public record ExcludedItem(TargetType targetType, String targetKey, String field, JsonNode scope,
							   ProfileItemService.Author excludedBy, Instant excludedAt, Long invalidatedAnalysisCount,
							   UUID dispatchRequestId) {
	}
}
