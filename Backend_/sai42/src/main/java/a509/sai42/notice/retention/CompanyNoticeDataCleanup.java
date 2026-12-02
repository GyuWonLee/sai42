package a509.sai42.notice.retention;

import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 마지막 회원이 떠난 기업의 BE2 공고 이용 기록 정리(BE1 122 30일 정리 협의 2026-11-06).
 *
 * <ul>
 *   <li>대상: 저장 공고(103 {@code saved_opportunities}), 준비·체크리스트(107·108 및 하위 연결·이벤트·검증), 기업 마감 처리 상태,
 *       남은 개인 공고 상태(149), 공고 팀 메모(148 {@code company_notice_memos}).</li>
 *   <li>지우지 않는 것: 공고 자체(002·003 등 공공 원천), BE3 분석·추천 결과(BE3 정책).</li>
 *   <li>FK가 모두 RESTRICT라 하위부터 지운다. BE1 이탈 기업 정리(122)와 <b>같은 트랜잭션</b>에서 부른다(MANDATORY).
 *       BE1 문서 삭제는 DELETED 표시이고 체크리스트 문서 연결은 문서 삭제 때 {@link ChecklistDocumentLinkReleaser}가 먼저 풀므로,
 * BE1 문서·보완값 삭제 전후 어느 쪽에서 불러도 된다(BE1 쪽 삭제는 이 정리를 뒤에서 부름). 외부 호출이 없어 가입 트랜잭션 안에서 불려도 된다.</li>
 *   <li>다시 불러도 남은 행이 없으면 모두 0(멱등).</li>
 * </ul>
 */
@Service
public class CompanyNoticeDataCleanup {

	private final NamedParameterJdbcTemplate jdbc;

	public CompanyNoticeDataCleanup(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	@Transactional(propagation = Propagation.MANDATORY)
	public Summary purgeCompany(UUID companyId) {
		Objects.requireNonNull(companyId, "companyId");
		MapSqlParameterSource p = new MapSqlParameterSource("company", companyId);
		String items = """
			SELECT i.id FROM application_checklist_items i
			JOIN application_checklists c ON c.id = i.application_checklist_id WHERE c.company_id = :company""";
		String checklists = "SELECT id FROM application_checklists WHERE company_id = :company";

		int deadlineStates = jdbc.update("""
			DELETE FROM company_deadline_states
			WHERE company_id = :company OR application_checklist_item_id IN (%s)""".formatted(items), p);
		int documentLinks = jdbc.update(
			"DELETE FROM checklist_document_links WHERE application_checklist_item_id IN (%s)".formatted(items), p);
		int itemEvents = jdbc.update(
			"DELETE FROM checklist_item_status_events WHERE application_checklist_item_id IN (%s)".formatted(items), p);
		int itemEvidence = jdbc.update(
			"DELETE FROM application_checklist_item_evidence WHERE application_checklist_item_id IN (%s)".formatted(items), p);
		int checklistItems = jdbc.update(
			"DELETE FROM application_checklist_items WHERE application_checklist_id IN (%s)".formatted(checklists), p);
		int verifications = jdbc.update(
			"DELETE FROM application_checklist_verifications WHERE application_checklist_id IN (%s)".formatted(checklists), p);
		int preparationEvents = jdbc.update(
			"DELETE FROM preparation_status_events WHERE application_checklist_id IN (%s)".formatted(checklists), p);
		int checklistRows = jdbc.update("DELETE FROM application_checklists WHERE company_id = :company", p);
		int savedNotices = jdbc.update("DELETE FROM saved_opportunities WHERE company_id = :company", p);
		int noticeStates = jdbc.update("DELETE FROM user_notice_states WHERE company_id = :company", p);
		// 팀 메모(148): 회원이 작성한 기업 자료라 soft delete된 것까지 실제로 지운다(BE1 122 요청 2026-11-06)
		int memos = jdbc.update("DELETE FROM company_notice_memos WHERE company_id = :company", p);
		return new Summary(savedNotices, checklistRows, checklistItems, documentLinks + itemEvents + itemEvidence
			+ verifications + preparationEvents, deadlineStates, noticeStates, memos);
	}

	/**
	 * @param checklistRecords 체크리스트 하위 기록(문서 연결·항목 이벤트·항목 근거·검증·준비 이벤트) 합계
	 * @param memos            팀 메모(삭제 표시된 것 포함)
	 */
	public record Summary(int savedNotices, int checklists, int checklistItems, int checklistRecords, int deadlineStates,
						  int noticeStates, int memos) {
	}
}
