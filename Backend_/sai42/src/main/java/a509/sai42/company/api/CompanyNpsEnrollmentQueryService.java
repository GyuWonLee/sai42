package a509.sai42.company.api;

import java.util.UUID;

/**
 * 분석·추천용 국민연금 사업장 가입 확인 조회. 국민연금 후보·사업장·월별 기록 테이블을 직접 읽지 않고 이 판정을 쓴다.
 * 권한 확인은 호출 모듈 책임이다. readOnly이며 잠금을 잡지 않는다. 조회 장애는 예외로 던지고 미가입으로 바꾸지 않는다.
 */
public interface CompanyNpsEnrollmentQueryService {

	/**
	 * 지금 시점의 가입 확인 결과. 확정 프로필 버전에 고정하지 않고 저장된 최신 수집 결과로 매번 계산한다.
	 */
	NpsEnrollment findCurrent(UUID companyId);
}
