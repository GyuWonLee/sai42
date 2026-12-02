package a509.sai42.company.api;

/**
 * 서비스 역할(API 명세 3.6, ERD 043 service_role). 기업 관리자 권한과 별개다.
 */
public enum ServiceRole {

	USER,
	// 소속 확인·관리자 이의제기 처리 운영자
	OPERATOR
}
