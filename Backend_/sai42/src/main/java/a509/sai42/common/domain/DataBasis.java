package a509.sai42.common.domain;

/**
 * 근거 범위(API 명세 4.9, ERD d_data_basis). 사용자별 임시 범위가 아니라 분석에 회원 자료를 포함하는지를 나타낸다.
 * 서버가 호출자 권한으로 정하며 클라이언트가 지정할 수 없다.
 */
public enum DataBasis {

	// 공개 원천(공공 API) 데이터만. 관리자 후보가 조회한다.
	PUBLIC_ONLY,
	// 공개 데이터 + 승인된 기업 회원이 입력·확인한 자료. 기업 연결 사용자가 조회한다.
	COMPANY_SHARED
}
