package a509.sai42.company.profile.workplace;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.Company;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.company.profile.ProfileFinalizer;
import a509.sai42.company.profile.collect.NpsWorkplaceCollector;
import a509.sai42.company.profile.collect.NpsWorkplaceCollector.Approval;
import a509.sai42.company.profile.workplace.WorkplaceCandidateRepository.Row;
import a509.sai42.integration.support.ExternalLookupException;

/**
 * 국민연금 사업장 후보 확인. 국민연금은 사업자번호 앞 6자리와 상호로만 찾을 수 있어, 자동 대조로 한 곳을 정하지
 * 못한 기업(또는 자동 승인이 틀린 기업)은 회원이 사업장을 고른다. 연결 회원·관리자가 확인하고 결과는 다시 바꿀 수 있다.
 * <ul>
 *   <li>승인: 그 사업장을 국민연금에서 다시 검색·상세 조회한 뒤(트랜잭션 밖) 한 트랜잭션에서 다른 승인 후보를 거절로 바꾸고
 *       사업장·가입자 수를 저장해 다시 확정한다. 한 기업에 승인 사업장은 하나다</li>
 *   <li>거절: 승인돼 있던 사업장이면 그 월 가입자 수를 값 없음으로 남겨 새 확정본에서 뺀다</li>
 * </ul>
 */
@Service
public class WorkplaceCandidateService {

	static final String CHANGE_REASON = "WORKPLACE_CONFIRMATION";
	private static final String APPROVED = "APPROVED";
	private static final String REJECTED = "REJECTED";

	private final MembershipQueryService memberships;
	private final WorkplaceCandidateRepository candidates;
	private final NpsWorkplaceCollector collector;
	private final CompanyRepository companies;
	private final ProfileFinalizer finalizer;
	private final TransactionTemplate transactions;
	private final Clock clock;

	public WorkplaceCandidateService(MembershipQueryService memberships, WorkplaceCandidateRepository candidates,
		NpsWorkplaceCollector collector, CompanyRepository companies, ProfileFinalizer finalizer,
		TransactionTemplate transactions, Clock clock) {
		this.memberships = memberships;
		this.candidates = candidates;
		this.collector = collector;
		this.companies = companies;
		this.finalizer = finalizer;
		this.transactions = transactions;
		this.clock = clock;
	}

	@Transactional(readOnly = true)
	public List<WorkplaceCandidate> list(UUID userId, UUID companyId) {
		memberships.requireConnectedMember(userId, companyId);
		return candidates.find(companyId, null).stream().map(WorkplaceCandidate::of).toList();
	}

	/**
	 * 트랜잭션 밖에서 부른다(승인이면 국민연금을 먼저 호출한다).
	 */
	public Decided decide(UUID userId, UUID companyId, UUID candidateId, Decision decision) {
		memberships.requireConnectedMember(userId, companyId);
		Row candidate = require(companyId, candidateId);
		String bizno = companies.findById(companyId).map(Company::getBusinessRegistrationNo).orElseThrow();
		Approval approval = decision == Decision.APPROVED ? prepare(candidate, bizno) : null;
		return transactions.execute(status -> {
			// 잠근 뒤 연결을 다시 본다(국민연금 호출 동안 내보내졌거나 탈퇴했을 수 있다)
			finalizer.lockCompany(companyId);
			memberships.requireConnectedMember(userId, companyId);
			require(companyId, candidateId);
			Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
			if (decision == Decision.APPROVED) {
				for (Row other : candidates.approvedOthers(companyId, candidateId)) {
					candidates.review(other.id(), REJECTED, userId, "다른 사업장을 승인", now);
				}
				candidates.review(candidateId, APPROVED, userId, "회원 확인", now);
				collector.saveApproved(companyId, approval, candidateId, bizno);
			} else {
				// 승인했던 사업장이면 그 후보 관측(가입자 수)이 확정에서 빠진다
				candidates.review(candidateId, REJECTED, userId, "회원 확인", now);
			}
			UUID dispatchRequestId = finalizer.finalizeForMemberChange(companyId, CHANGE_REASON, userId, false);
			return new Decided(WorkplaceCandidate.of(require(companyId, candidateId)), dispatchRequestId);
		});
	}

	private Approval prepare(Row candidate, String bizno) {
		Optional<Approval> approval;
		try {
			approval = collector.prepareApproval(candidate.name(), candidate.seq(), bizno);
		} catch (ExternalLookupException e) {
			throw new BusinessException(CommonErrorCode.EXTERNAL_API_UNAVAILABLE,
				"국민연금 사업장 정보를 불러오지 못했습니다. 잠시 후 다시 시도해 주세요.");
		}
		return approval.orElseThrow(() -> new BusinessException(CommonErrorCode.STATE_CONFLICT,
			"국민연금에서 이 사업장을 다시 찾지 못했습니다. 프로필을 다시 수집한 뒤 확인해 주세요."));
	}

	private Row require(UUID companyId, UUID candidateId) {
		return candidates.find(companyId, candidateId).stream().findFirst()
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
	}

	public enum Decision {
		APPROVED, REJECTED
	}

	/**
	 * 후보 하나.
	 *
	 * @param state      UNREVIEWED(확인 전)·APPROVED(승인)·REJECTED(거절)
	 * @param reviewedBy 확인 주체. 회원이면 type USER와 이름, 자동 대조면 type SYSTEM(이름 없음). 확인 전이면 null
	 */
	public record WorkplaceCandidate(UUID candidateId, String name, String regionCode, String dataMonth,
									 String state, Reviewer reviewedBy, Instant reviewedAt) {

		static WorkplaceCandidate of(Row row) {
			Reviewer reviewer = row.reviewedByRef() == null ? null
				: "user".equals(row.reviewedByRef()) ? new Reviewer("USER", row.reviewerName())
				: new Reviewer("SYSTEM", null);
			return new WorkplaceCandidate(row.id(), row.name(), row.regionCode(), row.dataMonth(), row.reviewStatus(),
				reviewer, row.reviewedAt());
		}
	}

	public record Reviewer(String type, String name) {
	}

	/**
	 * @param dispatchRequestId 재분석 요청 ID. 프로필 내용이 그대로라 보내지 않았으면 null
	 */
	public record Decided(WorkplaceCandidate candidate, UUID dispatchRequestId) {
	}
}
