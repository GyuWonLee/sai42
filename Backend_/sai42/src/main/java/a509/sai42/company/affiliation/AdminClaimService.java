package a509.sai42.company.affiliation;

import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.company.membership.CompanyMember;
import a509.sai42.company.membership.CompanyMemberRepository;
import tools.jackson.databind.json.JsonMapper;

/**
 * 관리자 이의제기 신청(API 명세 6.18, ACC-010). 관리자가 있는 기업에서 관리자 권한을 다툰다. 서류 제출·조회·철회·만료는
 * 소속 확인(6.6)과 같은 요청(126 ADMIN_CLAIM)으로 다룬다.
 * <ul>
 *   <li>신청할 수 있는 사람: 이 기업의 연결 회원, 이 기업 가입 승인 대기·반려, 기업 연결이 없는 사용자(권한표)</li>
 *   <li>기업 행을 잠근 뒤 검사한다(관리자 이전·최초 관리자 확정과 겹치지 않게). 신청 자격은 운영자가 인정할 때 다시 본다</li>
 *   <li>신청자 연결은 바꾸지 않는다(관리자 후보 흐름과 다름)</li>
 * </ul>
 */
@Service
public class AdminClaimService {

	private final MembershipQueryService memberships;
	private final CompanyAffiliationRequestRepository requests;
	private final CompanyMemberRepository members;
	private final CompanyRepository companies;
	private final AffiliationProperties properties;
	private final AffiliationDeadlines deadlines;
	private final TransactionTemplate transactions;
	private final JsonMapper jsonMapper;

	AdminClaimService(MembershipQueryService memberships, CompanyAffiliationRequestRepository requests,
		CompanyMemberRepository members, CompanyRepository companies, AffiliationProperties properties,
		AffiliationDeadlines deadlines, TransactionTemplate transactions, JsonMapper jsonMapper) {
		this.memberships = memberships;
		this.requests = requests;
		this.members = members;
		this.companies = companies;
		this.properties = properties;
		this.deadlines = deadlines;
		this.transactions = transactions;
		this.jsonMapper = jsonMapper;
	}

	/**
	 * 이의제기를 서류 제출 대기(DOCUMENTS_REQUIRED)로 만든다. 서류는 6.6 서류 제출로 낸다.
	 *
	 * @param reason 신청 사유(검증은 컨트롤러, 1~500자)
	 * @throws BusinessException 404(없는 기업), 409 STATE_CONFLICT(관리자 없음·본인이 관리자·다른 기업 연결·신청할 수 없는
	 *                           연결·진행 중 이의제기 있음)
	 */
	public AffiliationVerificationView apply(UUID userId, UUID companyId, String reason) {
		memberships.requireAuthenticated(userId);
		return transactions.execute(status -> {
			companies.findByIdForUpdate(companyId)
				.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
			UUID adminUserId = members.findCurrentAdminUserId(companyId)
				.orElseThrow(() -> conflict("관리자가 없는 기업입니다. 소속 확인 신청을 이용해 주세요."));
			if (adminUserId.equals(userId)) {
				throw conflict("이미 이 기업의 관리자입니다.");
			}
			members.findByUserIdAndEndedAtIsNull(userId).ifPresent(member -> checkClaimable(member, companyId));
			if (requests.findOpenAdminClaim(companyId, userId).isPresent()) {
				throw conflict("진행 중인 관리자 이의제기가 있습니다.");
			}
			String basis = jsonMapper.writeValueAsString(jsonMapper.createObjectNode().put("source", "ADMIN_CLAIM")
				.set("claim", jsonMapper.createObjectNode().put("reason", reason.strip())));
			CompanyAffiliationRequest created = requests.save(CompanyAffiliationRequest.adminClaim(companyId, userId,
				adminUserId, basis, properties.policyVersion()));
			return AffiliationVerificationView.of(created, deadlines, jsonMapper);
		});
	}

	/**
	 * 사용자의 활성 연결로 이 기업에 이의제기를 낼 수 있는지(연결이 없으면 검사하지 않는다, 인정할 때 연결을 만든다).
	 *
	 * @throws BusinessException 409 STATE_CONFLICT(다른 기업 연결, 이 기업의 신청할 수 없는 연결)
	 */
	public static void checkClaimable(CompanyMember member, UUID companyId) {
		if (!member.getCompanyId().equals(companyId)) {
			throw conflict("다른 기업에 연결된 사용자는 신청할 수 없습니다. 기존 연결을 정리한 뒤 신청해 주세요.");
		}
		if (!member.canClaimAdminOf(companyId)) {
			throw conflict("지금 연결 상태로는 관리자 이의제기를 신청할 수 없습니다.");
		}
	}

	private static BusinessException conflict(String message) {
		return new BusinessException(CommonErrorCode.STATE_CONFLICT, message);
	}
}
