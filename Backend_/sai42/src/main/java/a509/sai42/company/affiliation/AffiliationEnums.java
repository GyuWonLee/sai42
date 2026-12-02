package a509.sai42.company.affiliation;

/**
 * 소속 확인 요청(ERD 126)의 상태값 묶음. DB는 CHECK 제약 문자열이다.
 */
public final class AffiliationEnums {

	private AffiliationEnums() {
	}

	public enum RequestType {
		// 관리자 없는 기업의 소속 확인
		AFFILIATION,
		// 이미 관리자가 있는 기업에 대한 관리자 이의제기
		ADMIN_CLAIM
	}

	public enum Method {
		// 가입 중 국세청 상태 + 홈페이지 도메인 대조
		AUTO,
		// 서류 제출 후 운영자 확인
		MANUAL
	}

	public enum Status {
		DOCUMENTS_REQUIRED,
		OPERATOR_REVIEW_PENDING,
		RESUBMISSION_REQUIRED,
		APPROVED,
		REJECTED,
		WITHDRAWN,
		SUPERSEDED,
		EXPIRED;

		public boolean isOpen() {
			return this == DOCUMENTS_REQUIRED || this == OPERATOR_REVIEW_PENDING || this == RESUBMISSION_REQUIRED;
		}
	}

	/**
	 * 운영자 확인용 제출 서류 종류(API 명세 6.6). 두 종류를 함께 낸다.
	 */
	public enum SubmittedDocumentType {
		// 사업자등록증
		BUSINESS_LICENSE,
		// 재직증명서·4대보험 가입확인서 등
		EMPLOYMENT_EVIDENCE
	}

	/**
	 * 자동 확인에 쓴 홈페이지 출처(API 명세 6.2).
	 */
	public enum HomepageSource {
		// 금융위원회 기업기본정보 enpHmpgUrl
		FSC,
		// 나라장터 조달업체 기본정보 hmpgAdrs
		G2B,
		// DART 기업개황 hm_url
		DART
	}

	/**
	 * 제출 서류 파기 진행 상태(파기 3단계).
	 */
	public enum DisposalStatus {
		NOT_REQUIRED,
		PENDING,
		PROCESSING,
		SUCCEEDED,
		FAILED
	}
}
