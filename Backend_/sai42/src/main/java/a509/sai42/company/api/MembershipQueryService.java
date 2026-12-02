package a509.sai42.company.api;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import a509.sai42.common.domain.DataBasis;

/**
 * `company` 제공: 사용자 권한 확인과 관리자 후보 조회(API 명세 3.1·3.6·4.1).
 *
 * <p>각 모듈은 API마다 아래 require* 메서드 중 하나를 명시적으로 호출한다. 화면에서 버튼을 숨기는 것과 별개로 서버가 매 요청 검사한다.
 * 권한은 JWT가 아니라 DB의 계정 상태와 현재 기업 연결(company_members, ended_at IS NULL)로 판단한다.
 *
 * <p>거절은 BusinessException으로 던진다.
 * <ul>
 *   <li>계정 없음·비활성(탈퇴·정지): 401 AUTHENTICATION_REQUIRED</li>
 *   <li>기업 범위 권한 없음(다른 기업, 가입 승인 대기, 연결 없음): 403 COMPANY_ACCESS_DENIED</li>
 *   <li>관리자 후보가 소속 확인이 필요한 기능에 접근: 403 AFFILIATION_VERIFICATION_REQUIRED</li>
 *   <li>같은 기업 회원이지만 관리자 전용 기능: 403 ROLE_NOT_ALLOWED</li>
 * </ul>
 *
 * <p>트랜잭션: 모든 메서드는 REQUIRED·readOnly다. 호출자 트랜잭션이 있으면 참여하고 새 트랜잭션을 만들지 않는다.
 * 행 잠금을 잡지 않으므로, 권한 확인과 쓰기 사이의 경합 방지는 호출하는 업무가 담당한다.
 */
public interface MembershipQueryService {

	/**
	 * ACTIVE 계정이면 모두 통과(가입 승인 대기, 관리자 후보, 기업 연결 없음 포함).
	 * 사용 예: 전체 공고 목록·공고 기본 상세(공개 공고), 내 정보, 가입 요청 상태.
	 */
	AuthenticatedUser requireAuthenticated(UUID userId);

	/**
	 * ACTIVE 계정이면서 리소스 소유자 본인. 기업 소속과 무관하다.
	 * 사용 예: 본인 저장 목록 조회·해제(기업 연결 종료 후 포함), 본인 가입 요청 취소.
	 * 과거 소속의 저장을 보여줄 때는 저장 ID·시각·공개 공고 정보만 반환하고 과거 기업 데이터는 반환하지 않는다.
	 */
	void requireOwner(UUID userId, UUID ownerUserId);

	/**
	 * 요청한 기업에 현재 연결된 회원·관리자·관리자 후보. 가입 승인 대기는 거절한다.
	 * 사용 예: 기업 공개 프로필, 기업 추천·분석 조회.
	 * 반환된 dataBasis로만 조회한다(후보 PUBLIC_ONLY, 회원·관리자 COMPANY_SHARED).
	 */
	PublicViewerAccess requirePublicViewer(UUID userId, UUID companyId);

	/**
	 * 요청한 기업에 현재 연결된 일반 회원·관리자(CONNECTED). 관리자 후보는 AFFILIATION_VERIFICATION_REQUIRED로 거절한다.
	 * 사용 예: 준비·체크리스트, 새 저장, 문서, AI 대화, 기업 회원 자료 조회, 분석 요청.
	 */
	CompanyAccess requireConnectedMember(UUID userId, UUID companyId);

	/**
	 * 요청한 기업의 현재 관리자.
	 * 사용 예: 가입 승인, 관심 분야 수정, 관리자 이전.
	 */
	CompanyAccess requireCompanyAdmin(UUID userId, UUID companyId);

	/**
	 * ACTIVE 계정이면서 서비스 운영자(service_role OPERATOR). 아니면 403 ROLE_NOT_ALLOWED. 기업 연결과 무관하다.
	 * 사용 예: 운영자 소속 확인 처리, 이의제기 처리, 운영자 요약·가입 회사 목록.
	 */
	AuthenticatedUser requireOperator(UUID userId);

	/**
	 * 사용자의 현재 활성 기업 연결. 없으면 empty(UNLINKED). 권한 확인이 아니라 "내 기업" 확인용이며,
	 * 이 값으로 데이터를 반환하기 전에는 위 require* 메서드를 따로 호출한다.
	 */
	Optional<CurrentMembership> findCurrentMembership(UUID userId);

	/**
	 * 활성 관리자 후보가 있는 기업인지(B-1). 활성 후보 = company_role ADMIN_CANDIDATE, 연결 미종료, 계정 ACTIVE.
	 * 소속 확인이 반려돼도 후보 역할을 유지하고 재신청할 수 있으므로(API 4.1 규칙 2) connection_status는 보지 않는다.
	 */
	boolean hasActiveAdminCandidate(UUID companyId);

	/**
	 * 근거 범위별 분석 대상 기업(재분석 접수 대상 전개용).
	 * PUBLIC_ONLY: 활성 관리자 후보가 있는 기업, COMPANY_SHARED: 연결된(CONNECTED) 회원·관리자가 있는 기업.
	 */
	List<UUID> findAnalysisTargetCompanyIds(DataBasis dataBasis);
}
