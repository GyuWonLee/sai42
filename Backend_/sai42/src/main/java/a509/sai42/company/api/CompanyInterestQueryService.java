package a509.sai42.company.api;

import java.util.UUID;

/**
 * `company` 제공: 기업의 현재 관심 분야 조회(`recommendation` 필터·정렬용). 권한 확인은 하지 않는다(호출 모듈 책임).
 * 관심 분야가 바뀌면 company_outbox_events에 trigger INTEREST_INDUSTRIES_CHANGED 재분석 요청을 남긴다(API 명세 10.1).
 */
public interface CompanyInterestQueryService {

	/**
	 * 없는 기업이거나 고른 적이 없으면 fields가 빈 목록이다.
	 */
	CompanyInterests findCurrent(UUID companyId);
}
