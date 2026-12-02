package a509.sai42.company.api;

import java.time.Instant;
import java.time.YearMonth;
import java.util.Objects;
import java.util.UUID;

/**
 * 기업의 국민연금 사업장 가입 확인 결과. 추천 실행 여부를 정하는 데 쓰는 결과다.
 * 기업 단위 공개 사실이라 dataBasis와 관계없이 같다.
 *
 * @param basisMonth      판정에 쓴 국민연금 자료 월. 승인 사업장이 없으면 null
 * @param subscriberCount 그 월의 가입자 수. 원천이 주지 않았거나 승인 사업장이 없으면 null(0명이어도 가입 판정은 사업장 상태로 한다)
 * @param collectedAt     마지막으로 성공한 국민연금 수집 완료 시각. 성공한 적 없으면 null
 * @param checkedAt       이 판정을 계산한 시각
 * @param policyVersion   판정 규칙 버전
 */
public record NpsEnrollment(UUID companyId, Reason reason, YearMonth basisMonth, Long subscriberCount,
							Instant collectedAt, Instant checkedAt, String policyVersion) {

	public NpsEnrollment {
		Objects.requireNonNull(companyId, "companyId");
		Objects.requireNonNull(reason, "reason");
		Objects.requireNonNull(checkedAt, "checkedAt");
		Objects.requireNonNull(policyVersion, "policyVersion");
	}

	/**
	 * 사유가 정하는 판정 상태. 이 값으로 추천 실행을 막거나 허용한다.
	 */
	public Status status() {
		return reason.status;
	}

	public enum Status {
		/** 승인한 사업장이 최근 자료 기준 가입 중 */
		CONFIRMED,
		/** 수집은 됐지만 가입 사업장을 확인하지 못함 */
		NOT_CONFIRMED,
		/** 수집 전·실패·오래된 자료라 판단할 수 없음(미가입으로 보지 않는다) */
		UNKNOWN
	}

	public enum Reason {
		ACTIVE_WORKPLACE(Status.CONFIRMED),
		/** 승인했던 사업장이 최신 자료 월에 탈퇴로 나옴 */
		WORKPLACE_WITHDRAWN(Status.NOT_CONFIRMED),
		/** 사업장 후보가 있지만 최신 자료 월에서 승인되지 않음(회원이 사업장 후보 화면에서 확인) */
		CANDIDATE_REVIEW_PENDING(Status.NOT_CONFIRMED),
		/** 수집은 성공했지만 사업장 후보가 없음 */
		NO_WORKPLACE_FOUND(Status.NOT_CONFIRMED),
		/** 승인 사업장 자료 월이 허용 기간보다 오래됨 */
		DATA_STALE(Status.UNKNOWN),
		/** 수집 요청이 없거나 아직 수집 중 */
		NOT_COLLECTED(Status.UNKNOWN),
		/** 수집이 실패했고 성공한 적이 없음 */
		COLLECTION_FAILED(Status.UNKNOWN);

		private final Status status;

		Reason(Status status) {
			this.status = status;
		}

		public Status status() {
			return status;
		}
	}
}
