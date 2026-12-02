package a509.sai42.user.policy;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.logging.RequestIdContext;
import a509.sai42.common.response.ErrorBody.FieldErrorDetail;
import a509.sai42.company.api.ServiceRole;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;
import a509.sai42.user.policy.PolicyDocumentRepository.ConsentEvent;
import a509.sai42.user.policy.PolicyDocumentRepository.PolicyDocument;
import a509.sai42.user.policy.PolicyDocumentRepository.PolicyDocumentContent;

/**
 * 약관 조회와 가입 동의(API 명세 6.2·6.23, ERD 144·145).
 * <ul>
 *   <li>가입 때 받은 동의는 모두 지금 적용 중인 버전이어야 한다(아니면 422 POLICY_VERSION_OUTDATED)</li>
 *   <li>{@code sai42.policy.consent-required}가 켜져 있으면 지금 적용 중인 필수 문서에 모두 동의해야 한다
 *       (아니면 422 POLICY_CONSENT_REQUIRED). 꺼져 있으면(기본) 빠져도 가입을 막지 않는다. 약관 본문을 넣고 화면이
 *       동의를 보내게 된 뒤 운영에서 켠다</li>
 *   <li>동의는 계정을 만드는 트랜잭션 안에서 AGREED로 남긴다</li>
 * </ul>
 */
@Service
public class PolicyConsentService {

	static final String AGREED = "AGREED";
	static final String WITHDRAWN = "WITHDRAWN";
	static final String EMAIL_NOTIFICATION = "EMAIL_NOTIFICATION";
	static final String SIGNUP_FIELD = "agreedPolicyDocumentVersionIds";

	private final PolicyDocumentRepository documents;
	private final UserRepository users;
	private final Clock clock;
	private final boolean consentRequired;

	PolicyConsentService(PolicyDocumentRepository documents, UserRepository users, Clock clock,
		@Value("${sai42.policy.consent-required:false}") boolean consentRequired) {
		this.documents = documents;
		this.users = users;
		this.clock = clock;
		this.consentRequired = consentRequired;
	}

	/**
	 * 가입 요청의 동의를 미리 검사한다(트랜잭션 밖, 외부 조회 전에 빨리 실패). 기록할 때 다시 검사한다
	 * ({@link #recordSignupConsents}).
	 *
	 * @param agreed 동의한 버전 ID(중복 없음)
	 * @throws BusinessException 422 POLICY_VERSION_OUTDATED(지금 적용 중이 아닌 버전),
	 *                           422 POLICY_CONSENT_REQUIRED(필수 문서 빠짐, 필수일 때만)
	 */
	public void requireSignupConsents(List<UUID> agreed) {
		requireSignupConsents(agreed, clock.instant());
	}

	private void requireSignupConsents(List<UUID> agreed, Instant at) {
		List<PolicyDocument> current = documents.findCurrent(at);
		Set<UUID> currentIds = current.stream().map(PolicyDocument::policyDocumentVersionId)
			.collect(Collectors.toSet());
		if (!currentIds.containsAll(agreed)) {
			throw new BusinessException(PolicyErrorCode.POLICY_VERSION_OUTDATED);
		}
		if (consentRequired) {
			List<FieldErrorDetail> missing = current.stream()
				.filter(document -> document.required() && !agreed.contains(document.policyDocumentVersionId()))
				.map(document -> new FieldErrorDetail(SIGNUP_FIELD, document.policyType()))
				.toList();
			if (!missing.isEmpty()) {
				throw new BusinessException(PolicyErrorCode.POLICY_CONSENT_REQUIRED,
					PolicyErrorCode.POLICY_CONSENT_REQUIRED.message(), missing);
			}
		}
	}

	/**
	 * 가입 동의를 남긴다. 계정을 만든 트랜잭션 안에서 부른다(필수 동의와 계정 생성은 함께 커밋). 미리 검사한 뒤 외부 조회
	 * 사이에 약관이 바뀌었을 수 있으므로, 기록 시각 하나로 다시 검사하고 같은 시각으로 기록한다.
	 *
	 * @throws BusinessException 422 POLICY_VERSION_OUTDATED, 422 POLICY_CONSENT_REQUIRED(트랜잭션 전체가 되돌려진다)
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public void recordSignupConsents(UUID userId, List<UUID> agreedVersionIds) {
		Instant now = clock.instant();
		requireSignupConsents(agreedVersionIds, now);
		documents.insertEvents(userId, agreedVersionIds, AGREED, RequestIdContext.currentOrSystem(), now);
	}

	/**
	 * 알림 메일 수신 동의 상태(NTF-001·002, API 6.22). 알림 메일 약관 이력 중 가장 마지막 것이 AGREED면 동의다. 버전은 따지지
	 * 않는다(철회할 때까지 유효). 알림 발송도 이 판단을 쓴다.
	 */
	@Transactional(readOnly = true)
	public EmailConsent emailNotificationConsent(UUID userId) {
		return emailConsent(documents.findLatestEvent(userId, EMAIL_NOTIFICATION).orElse(null));
	}

	/**
	 * 알림 메일 수신 동의·철회. 순번이 겹치지 않게 사용자 행을 잠근 뒤 읽고 기록한다(ERD 145). 잠금을 기다리는 사이 탈퇴·권한
	 * 변경이나 새 약관 시행이 있을 수 있어, 잠근 행으로 활성 계정·운영자 제외를 다시 확인하고 잠근 뒤의 시각으로 지금 버전을
	 * 검사한다(탈퇴도 같은 행을 잠근다). 검사를 모두 통과한 뒤 이미 같은 상태면 이력을 남기지 않고 지금 상태를 준다.
	 *
	 * @param versionId 동의할 때 지금 적용 중인 알림 메일 약관 버전. 철회면 무시
	 * @throws BusinessException 401(활성 계정 아님), 403 ROLE_NOT_ALLOWED(서비스 운영자), 422 VALIDATION_ERROR(동의인데
	 *                           버전 없음), 422 POLICY_VERSION_OUTDATED(지금 적용 중이 아닌 버전, 알림 메일 약관이 아직 없음)
	 */
	@Transactional
	public EmailConsent changeEmailNotificationConsent(UUID userId, boolean agree, UUID versionId) {
		if (agree && versionId == null) {
			throw new BusinessException(CommonErrorCode.VALIDATION_ERROR, CommonErrorCode.VALIDATION_ERROR.message(),
				List.of(new FieldErrorDetail("policyDocumentVersionId", "동의할 알림 메일 약관 버전을 보내 주세요.")));
		}
		User user = users.findByIdForUpdate(userId).filter(User::isActive)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.AUTHENTICATION_REQUIRED));
		if (user.getServiceRole() == ServiceRole.OPERATOR) {
			throw new BusinessException(CommonErrorCode.ROLE_NOT_ALLOWED);
		}
		// 기록 시각은 잠금 뒤에 잡는다: 기다리는 사이 새 약관이 시행됐으면 옛 버전을 거절하고, 기록 시각이 순번 순서와 맞는다
		Instant now = clock.instant();
		if (agree && !versionId.equals(currentVersionId(EMAIL_NOTIFICATION, now))) {
			throw new BusinessException(PolicyErrorCode.POLICY_VERSION_OUTDATED);
		}
		ConsentEvent latest = documents.findLatestEvent(userId, EMAIL_NOTIFICATION).orElse(null);
		boolean agreed = latest != null && AGREED.equals(latest.decision());
		if (agree == agreed) {
			return emailConsent(latest);
		}
		documents.insertEvents(userId, List.of(agree ? versionId : latest.policyDocumentVersionId()),
			agree ? AGREED : WITHDRAWN, RequestIdContext.currentOrSystem(), now);
		return emailNotificationConsent(userId);
	}

	private EmailConsent emailConsent(ConsentEvent latest) {
		boolean agreed = latest != null && AGREED.equals(latest.decision());
		return new EmailConsent(agreed, latest == null ? null : latest.occurredAt(),
			agreed ? latest.policyDocumentVersionId() : null, currentVersionId(EMAIL_NOTIFICATION, clock.instant()));
	}

	private UUID currentVersionId(String policyType, Instant at) {
		return documents.findCurrent(at).stream().filter(document -> document.policyType().equals(policyType))
			.map(PolicyDocument::policyDocumentVersionId).findFirst().orElse(null);
	}

	/**
	 * 알림 메일 수신 동의 상태(API 6.22 emailConsent).
	 *
	 * @param decidedAt                      마지막 동의·철회 시각. 한 번도 없으면 null
	 * @param agreedPolicyDocumentVersionId  동의 상태일 때 동의한 버전
	 * @param currentPolicyDocumentVersionId 지금 적용 중인 알림 메일 약관 버전(동의 체크박스에 쓴다). 아직 없으면 null
	 */
	public record EmailConsent(boolean agreed, Instant decidedAt, UUID agreedPolicyDocumentVersionId,
							   UUID currentPolicyDocumentVersionId) {
	}

	List<PolicyDocument> current() {
		return documents.findCurrent(clock.instant());
	}

	/**
	 * @throws BusinessException 404 RESOURCE_NOT_FOUND
	 */
	PolicyDocumentContent get(UUID policyDocumentVersionId) {
		return documents.find(policyDocumentVersionId)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
	}

	List<ConsentEvent> myConsents(UUID userId) {
		return documents.findEvents(userId);
	}
}
