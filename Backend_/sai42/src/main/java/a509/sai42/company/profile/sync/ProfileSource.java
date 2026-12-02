package a509.sai42.company.profile.sync;

import java.util.List;

/**
 * 프로필 수집 출처(API 명세 6.10 소스 코드)와 출처별 수집 작업 도메인(ERD 047 domain_code). 선언 순서가 응답 순서다.
 * G2B 낙찰 작업은 공고번호로 계약까지 이어서 조회한다.
 */
public enum ProfileSource {

	NTS(List.of("BUSINESS_STATUS")),
	FSC(List.of("CORP_OUTLINE")),
	G2B(List.of("VENDOR", "SANCTION", "AWARD")),
	NPS(List.of("WORKPLACE")),
	NTIS(List.of("PROJECT")),
	KIPRIS(List.of("PATENT")),
	// 수집하지 않는다(표본 기업 재무 커버리지 2.5%). 요청에 있으면 SKIPPED
	DART(List.of());

	private final List<String> domains;

	ProfileSource(List<String> domains) {
		this.domains = domains;
	}

	public List<String> domains() {
		return domains;
	}

	public boolean excluded() {
		return domains.isEmpty();
	}
}
