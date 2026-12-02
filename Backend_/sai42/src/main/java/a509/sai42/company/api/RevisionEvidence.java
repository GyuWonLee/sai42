package a509.sai42.company.api;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 고정 프로필 버전 근거(056) 하나의 고정 내용(분석 입력 고정). 같은 056 ID는 언제 조회해도 같은 내용이다
 * (055·056은 넣기만 하고 고치지 않으며, 054·056 수정·삭제는 DB가 거절한다). 지금 써도 되는지는
 * {@link CompanyProfileQueryService#findEvidenceAvailability}로 따로 본다(BLOCKED여도 내용은 FOUND로 준다).
 *
 * @param status  FOUND, 또는 조회 허용 범위 밖(findEvidenceAvailability의 NOT_FOUND와 같은 규칙)
 * @param content 근거 내용. NOT_FOUND면 null
 */
public record RevisionEvidence(UUID revisionEvidenceId, Status status, Content content) {

	public RevisionEvidence {
		Objects.requireNonNull(revisionEvidenceId, "revisionEvidenceId");
		Objects.requireNonNull(status, "status");
		if ((status == Status.FOUND) != (content != null)) {
			throw new IllegalArgumentException("FOUND만 내용을 담는다.");
		}
	}

	public static RevisionEvidence notFound(UUID revisionEvidenceId) {
		return new RevisionEvidence(revisionEvidenceId, Status.NOT_FOUND, null);
	}

	public enum Status {
		FOUND,
		NOT_FOUND
	}

	/**
	 * @param evidenceType  근거 종류(055 evidence_type)
	 * @param title         근거 제목
	 * @param field         이 버전에서 쓴 항목 이름(6.11 field). canonicalText 첫 줄과 같다
	 * @param scope         범위(없으면 빈 맵)
	 * @param value         값(JSON으로 표현 가능한 값)
	 * @param canonicalText 해시 계산에 넣은 문자열 그대로: field + "\n" + scope JSON + "\n" + value JSON.
	 *                      sha256(UTF-8) 소문자 16진수가 evidenceHash다. 2026-11-08 이전 근거 중 되찾지 못한 것은 null(검증 불가)
	 * @param evidenceHash  056 evidence_hash
	 */
	public record Content(String evidenceType, String title, String field, Map<String, Object> scope, Object value,
						  String canonicalText, String evidenceHash, Source source) {
	}

	/**
	 * @param sourceCode   공개 원천 출처 유형(6.9 sourceType, 예: NTS_BUSINESS_STATUS). 회원 자료면 null
	 * @param observedAt   공개 원천 관측 시각. 회원 자료면 null
	 * @param itemId       회원 입력·문서 확인 근거의 보완 항목 ID(050 item_id, 6.11). 공개 원천이면 null
	 * @param documentId   문서 확인 근거의 기업 문서 ID(075). 아니면 null
	 * @param extractionId 그 문서 처리 시도 ID(077, 6.13 extractionId). 아니면 null
	 * @param location     AI가 준 위치 그대로(078 location_json). 위치가 없거나 문서 근거가 아니면 null
	 * @param sourceText   AI가 읽은 원문 조각(078 raw_text). 없으면 null
	 */
	public record Source(Kind kind, String sourceCode, Instant observedAt, UUID itemId, UUID documentId,
						 UUID extractionId, Map<String, Object> location, String sourceText) {
	}

	public enum Kind {
		// 공공 원천 관측(049)
		PUBLIC_SOURCE,
		// 회원이 직접 입력하거나 문서 확인 뒤 고친 값(050 DIRECT_INPUT)
		MEMBER_INPUT,
		// 회원이 확인한 문서 값(050 DOCUMENT_REVIEW)
		DOCUMENT_REVIEW
	}
}
