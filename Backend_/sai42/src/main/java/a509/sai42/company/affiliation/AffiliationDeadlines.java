package a509.sai42.company.affiliation;

import java.time.Duration;
import java.time.Instant;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import a509.sai42.company.affiliation.AffiliationEnums.Status;

/**
 * 소속 확인 서류 제출 기한(API 명세 6.6). 기한이 지나면 요청만 EXPIRED로 닫고 서류를 파기한다(관리자 후보 자격은 유지, 재신청 가능).
 * <ul>
 *   <li>서류 제출 대기(DOCUMENTS_REQUIRED): 요청이 생긴 때(가입·재신청)부터 {@code documents-due}(기본 30일)</li>
 *   <li>재제출 요청(RESUBMISSION_REQUIRED): 운영자가 재제출을 요청한 때(reviewed_at, 없으면 요청이 생긴 때)부터
 *       {@code resubmission-due}(기본 14일)</li>
 *   <li>운영자 검토 대기는 기한이 없다</li>
 * </ul>
 */
@Component
public class AffiliationDeadlines {

	private final Duration documentsDue;
	private final Duration resubmissionDue;

	AffiliationDeadlines(@Value("${sai42.affiliation.documents-due:30d}") Duration documentsDue,
		@Value("${sai42.affiliation.resubmission-due:14d}") Duration resubmissionDue) {
		this.documentsDue = documentsDue;
		this.resubmissionDue = resubmissionDue;
	}

	/**
	 * @return 서류 제출 기한. 기한이 없는 상태면 null
	 */
	Instant dueAt(CompanyAffiliationRequest request) {
		return dueAt(request.getStatus(), request.getCreatedAt(), request.getReviewedAt());
	}

	/**
	 * @return 서류 제출 기한. 기한이 없는 상태면 null(운영자 목록처럼 엔티티 없이 계산할 때)
	 */
	public Instant dueAt(Status status, Instant createdAt, Instant reviewedAt) {
		if (status == Status.DOCUMENTS_REQUIRED) {
			return createdAt.plus(documentsDue);
		}
		if (status == Status.RESUBMISSION_REQUIRED) {
			return (reviewedAt != null ? reviewedAt : createdAt).plus(resubmissionDue);
		}
		return null;
	}

	boolean isOverdue(CompanyAffiliationRequest request, Instant now) {
		Instant dueAt = dueAt(request);
		return dueAt != null && dueAt.isBefore(now);
	}

	/**
	 * 이 시각 전에 생긴 서류 제출 대기 요청은 기한이 지났다.
	 */
	Instant documentsRequiredBefore(Instant now) {
		return now.minus(documentsDue);
	}

	/**
	 * 이 시각 전에 재제출을 요청받은 요청은 기한이 지났다.
	 */
	Instant resubmissionRequestedBefore(Instant now) {
		return now.minus(resubmissionDue);
	}
}
