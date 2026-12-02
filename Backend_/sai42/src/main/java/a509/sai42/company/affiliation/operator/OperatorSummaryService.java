package a509.sai42.company.affiliation.operator;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;

import a509.sai42.common.response.CursorCodec;
import a509.sai42.common.response.CursorPage;
import a509.sai42.company.affiliation.operator.OperatorSummaryRepository.Position;
import a509.sai42.company.api.MembershipQueryService;

/**
 * 운영자 요약과 가입 회사 목록(OPS-001 보조). 서비스 운영자만. 기업 단위 숫자만 주고
 * 회원 개인정보는 주지 않는다. 조회만 하므로 감사 이력은 남기지 않는다.
 */
@Service
public class OperatorSummaryService {

	private final MembershipQueryService memberships;
	private final OperatorSummaryRepository summaries;

	OperatorSummaryService(MembershipQueryService memberships, OperatorSummaryRepository summaries) {
		this.memberships = memberships;
		this.summaries = summaries;
	}

	public Summary summary(UUID operatorId) {
		memberships.requireOperator(operatorId);
		return summaries.summary(operatorId);
	}

	/**
	 * 최근 가입한 기업부터(이번 연결 시작일 역순).
	 *
	 * @param keyword 사업자번호(하이픈 허용)나 기업명 일부. 없으면 전체
	 */
	public CursorPage<CompanyItem> companies(UUID operatorId, String keyword, String cursor, int size) {
		memberships.requireOperator(operatorId);
		Position before = cursor == null ? null : CursorCodec.decode(cursor, 2,
			parts -> new Position(Instant.parse(parts[0]), UUID.fromString(parts[1])));
		String trimmed = keyword == null || keyword.isBlank() ? null : keyword.strip();
		// 숫자·하이픈만이면 사업자번호로, 아니면 기업명으로 찾는다
		boolean brn = trimmed != null && trimmed.matches("[0-9-]+");
		List<CompanyItem> rows = summaries.companies(before, brn ? trimmed.replace("-", "") : null,
			brn ? null : trimmed, size + 1);
		boolean hasNext = rows.size() > size;
		List<CompanyItem> items = rows.stream().limit(size).toList();
		CompanyItem last = items.isEmpty() ? null : items.getLast();
		return new CursorPage<>(items, hasNext ? CursorCodec.encode(last.createdAt(), last.companyId()) : null, hasNext);
	}

	/**
	 * @param reviewPendingAssignedToMe 검토 대기 중 나에게 배정된 수
	 * @param reviewPendingUnassigned   검토 대기 중 아직 아무도 맡지 않은 수
	 * @param disposalFailed            제출 서류 파기에 실패해 다시 시도 중인 요청 수(0이 아니면 저장소 확인)
	 */
	public record Summary(long documentsRequired, long reviewPending, long resubmissionRequired,
						  long reviewPendingAssignedToMe, long reviewPendingUnassigned, long disposalFailed) {
	}

	/**
	 * @param createdAt             가입일: 이번 연결이 시작된 날(정리가 끝난 기업에 다시 가입하면 그날)
	 * @param memberCount           연결 완료 회원 수(관리자 + 일반 회원)
	 * @param candidateCount        관리자 후보 수
	 * @param openVerificationCount 진행 중 소속 확인 요청 수
	 */
	public record CompanyItem(UUID companyId, String businessRegistrationNo, String name, Instant createdAt,
							  long memberCount, long candidateCount, VerificationStatus verificationStatus,
							  long openVerificationCount) {
	}

	public enum VerificationStatus {
		// 확인된 관리자가 있음
		ADMIN_CONFIRMED,
		// 관리자 후보만 있음(소속 확인 필요)
		CANDIDATE_ONLY,
		// 연결 회원은 있지만 관리자가 없음(정상 흐름에서는 생기지 않음)
		NO_ADMIN,
		// 연결 회원·후보가 없음(예: 모두 탈퇴)
		NO_MEMBER
	}
}
