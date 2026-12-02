package a509.sai42.company.api;

/**
 * 기업 역할(API 명세 3.6, ERD 140 company_role). 권한 판단은 항상 이 값과 연결 상태를 DB에서 읽어 한다.
 */
public enum CompanyRole {

	// 기업 역할 없음(가입 승인 대기 포함)
	NONE,
	// 확인된 관리자가 없는 기업에서 자동 소속 확인을 통과하지 못한 사용자. 공개 데이터 조회 전용
	ADMIN_CANDIDATE,
	MEMBER,
	ADMIN
}
