package a509.sai42.company.api;

import java.util.Objects;
import java.util.UUID;

/**
 * 프로필 근거 하나의 현재 사용 가능 여부. 입력은 056 company_profile_revision_evidence ID이고
 * `company` 모듈이 055 company_evidence와 연결해 아래를 함께 검사한다.
 * <ul>
 *   <li>055 availability_status = AVAILABLE</li>
 *   <li>연결된 보완 항목 ACTIVE, 연결된 기업 문서 비삭제</li>
 *   <li>요청한 기업·고정 프로필 버전 소속, dataBasis 근거 정책(PUBLIC_ONLY면 공개 원천만)</li>
 * </ul>
 *
 * <p>조회 상태(status)와 055 원천 상태(sourceStatus)를 구분한다. 저장 DOMAIN은 바꾸지 않는다.
 * 먼저 조회 허용 범위(ID 존재, 요청 기업·고정 프로필 버전 소속, dataBasis 근거 정책)를 판정하고, 범위 밖이면 NOT_FOUND다.
 * 범위 안의 근거만 아래 상태 중 하나가 된다.
 * <ul>
 *   <li>AVAILABLE: 원천 AVAILABLE이고 연결 자료도 현재 유효. 사용 가능</li>
 *   <li>BLOCKED: 범위 안의 근거인데 원천은 AVAILABLE이지만 연결 자료가 현재 사용 불가(보완 항목 비활성, 연결 문서 삭제).
 *       사용 차단·인용 비노출</li>
 *   <li>EXPIRED·WITHDRAWN: 원천 상태 그대로. 사용 차단·인용 비노출</li>
 *   <li>SOURCE_DELETED: 사용 차단. 원본 파기 완료를 뜻하지 않음</li>
 *   <li>NOT_FOUND: 조회 허용 범위 밖. 없는 ID, 다른 기업·다른 버전의 근거, dataBasis 정책 밖(예: PUBLIC_ONLY에서 회원 자료 근거).
 *       존재 여부를 드러내지 않으며 삭제 완료로 보지 않음</li>
 * </ul>
 * 상태 조회만으로 분석을 무효화하지 않는다(무효화는 원 변경 트랜잭션 경로).
 *
 * @param revisionEvidenceId 요청한 056 ID
 * @param status             조회 상태
 * @param sourceStatus       055 availability_status. NOT_FOUND면 null
 * @param reason             차단 사유. AVAILABLE이면 null, BLOCKED면 필수
 */
public record EvidenceAvailability(UUID revisionEvidenceId, Status status, SourceStatus sourceStatus,
								   String reason) {

	public EvidenceAvailability {
		Objects.requireNonNull(revisionEvidenceId, "revisionEvidenceId");
		Objects.requireNonNull(status, "status");
		switch (status) {
			case AVAILABLE -> {
				if (sourceStatus != SourceStatus.AVAILABLE || reason != null) {
					throw new IllegalArgumentException("AVAILABLE은 원천 AVAILABLE이고 차단 사유가 없어야 합니다.");
				}
			}
			case BLOCKED -> {
				if (sourceStatus != SourceStatus.AVAILABLE || reason == null || reason.isBlank()) {
					throw new IllegalArgumentException("BLOCKED는 원천 AVAILABLE이고 차단 사유가 있어야 합니다.");
				}
			}
			case NOT_FOUND -> {
				if (sourceStatus != null) {
					throw new IllegalArgumentException("NOT_FOUND에는 원천 상태를 담지 않습니다(존재 비노출).");
				}
			}
			case EXPIRED, WITHDRAWN, SOURCE_DELETED -> {
				if (sourceStatus == null || !sourceStatus.name().equals(status.name())) {
					throw new IllegalArgumentException("원천 차단 상태는 sourceStatus와 같아야 합니다.");
				}
			}
		}
	}

	public boolean usable() {
		return status == Status.AVAILABLE;
	}

	/**
	 * 조회 상태.
	 */
	public enum Status {
		AVAILABLE,
		BLOCKED,
		EXPIRED,
		WITHDRAWN,
		SOURCE_DELETED,
		NOT_FOUND
	}

	/**
	 * 055 d_company_evidence_availability_status(원천 상태). 공고 근거 상태와 이름을 맞추려고 바꾸지 않는다.
	 */
	public enum SourceStatus {
		AVAILABLE,
		EXPIRED,
		WITHDRAWN,
		SOURCE_DELETED
	}
}
