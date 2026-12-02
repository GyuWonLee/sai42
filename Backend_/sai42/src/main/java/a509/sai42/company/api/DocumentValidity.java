package a509.sai42.company.api;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * 문서 하나에서 회원이 확인한 인증 값. 인증서 한 장에 인증이 여러 개일 수 있어 목록이다. 빈 목록이면 값 없음.
 *
 * @param adminChangeReviewPending 관리자 이의제기 인정 뒤 새 관리자의 재확인을 기다리는 문서(문서 자체나 그 문서에서 확인된
 *                                 인증 항목이 보류 중). 보류 중인 인증 값은 certifications에서 빠진다. 새 제안에서는 빼야 한다
 */
public record DocumentValidity(UUID documentId, List<CertificationValidity> certifications,
							   boolean adminChangeReviewPending) {

	/**
	 * 재확인 보류가 없는 문서(예전 호출과 호환).
	 */
	public DocumentValidity(UUID documentId, List<CertificationValidity> certifications) {
		this(documentId, certifications, false);
	}

	/**
	 * 인증 항목 하나의 지금 값(그 항목의 최신 버전). 문서에서 못 읽었거나 회원이 비운 값, 형식이 잘못된 날짜는 null이다.
	 *
	 * @param itemId     프로필 항목 ID(6.11)
	 * @param name       인증 이름
	 * @param certType   인증 종류(6.11 코드, 예: ISO_9001)
	 * @param noExpiry   무기한 인증(만료일 제한 없음만 뜻한다. 시작 조건은 따로 본다)
	 * @param holderName 서류에 적힌 인증 대상 기업명
	 */
	public record CertificationValidity(UUID itemId, String name, String certType, LocalDate validFrom,
										LocalDate validUntil, boolean noExpiry, String holderName, Source source) {

		/**
		 * 무기한 표시가 없는 형식.
		 */
		public CertificationValidity(UUID itemId, String name, String certType, LocalDate validFrom,
			LocalDate validUntil, String holderName, Source source) {
			this(itemId, name, certType, validFrom, validUntil, false, holderName, source);
		}
	}

	public enum Source {
		// 문서 AI 추출 → 회원 확인(6.13) 값 그대로
		DOCUMENT_REVIEW,
		// 확인 뒤 회원이 직접 고친 값(6.11)
		MEMBER_EDITED
	}
}
