package a509.sai42.company.profile.sync;

/**
 * 프로필 수집 모드(API 명세 6.10). 모드에 따른 조회 범위 차이(예: 낙찰 조회 기간)는 각 수집기가 작업 범위의 mode로 정한다.
 */
public enum ProfileSyncMode {

	// 처음 구축(가입 직후 자동 요청 포함)
	INITIAL_BUILD,
	// 관리자가 요청한 갱신
	REFRESH
}
