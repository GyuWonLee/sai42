package a509.sai42.notice.query;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import a509.sai42.analysis.input.NoticeFixedInputSource;
import a509.sai42.analysis.input.NoticeFixedInputSource.AreaStatus;

/**
 * 공고 기본 상세(7.2)의 {@code basicSummary}(DTL-001A 정형 기본 요약). 새 저장 없이 이미 있는 값으로 만든다.
 *
 * <ul>
 *   <li>{@code majorTasks}: 그 버전의 <b>현재 채택 묶음</b>의 핵심 과업 제목 — BE3 고정 입력({@link NoticeFixedInputSource})의
 *       {@code tasks[].purpose}와 같은 값·같은 순서(대표 011 제목). 채택이 없거나 과업 영역이 준비되지 않았으면(미채택·핵심 과업
 *       미선정·과업 근거 없음) 빈 배열이다. 임의로 만들거나 공고명으로 채우지 않는다.</li>
 *   <li>공개 기준: 버전 품질이 BLOCKED면 과업을 싣지 않는다(추천 카드의 근거 열람 가능 기준과 같다). 과업 제목은 AI 추출을 자동
 *       채택한 값이다.</li>
 *   <li>근거 공개 제한(AI 11-11 회신): 과업에 근거(009)가 있으면 그 근거가 모두 공개 근거 조회({@link NoticeEvidenceService#status})
 *       기준으로 AVAILABLE일 때만 싣는다. 원문 삭제·문서 비활성·파일 미저장 근거가 하나라도 있으면 그 과업 제목을 뺀다(공개 근거
 *       조회가 인용문을 숨기는 문서의 내용을 요약으로 내보내지 않게). 근거가 없는 과업(목록 원문 등 문서가 아닌 입력에서 나온 과업)은
 *       그대로 싣는다.</li>
 *   <li>{@code contractMethod}·{@code submissionMethod}: 목록 원문의 계약 방법({@code cntrctCnclsMthdNm})·입찰 방식
 *       ({@code bidMethdNm}) — 상세의 {@code bidInfo.contractMethodName}·{@code bidMethodName}과 같은 값. 원문이 없으면 null.</li>
 *   <li>{@code purpose}: 원천이 정해지지 않아 null(공고 한 줄 요약 저장 구조가 정해지면 다시 정한다).</li>
 * </ul>
 */
@Component
public class NoticeBasicSummaryReader {

	private final NamedParameterJdbcTemplate jdbc;
	private final NoticeFixedInputSource fixedInputs;

	public NoticeBasicSummaryReader(NamedParameterJdbcTemplate jdbc, NoticeFixedInputSource fixedInputs) {
		this.jdbc = jdbc;
		this.fixedInputs = fixedInputs;
	}

	/**
	 * @param revisionId 공고 현재 확정 버전
	 * @param bidInfo    같은 버전의 {@link NoticeBidInfoReader#read} 결과(없으면 null)
	 */
	public Map<String, Object> read(UUID revisionId, Map<String, Object> bidInfo) {
		Map<String, Object> summary = new LinkedHashMap<>();
		summary.put("purpose", null);
		summary.put("majorTasks", majorTasks(revisionId));
		summary.put("contractMethod", bidInfo == null ? null : bidInfo.get("contractMethodName"));
		summary.put("submissionMethod", bidInfo == null ? null : bidInfo.get("bidMethodName"));
		return summary;
	}

	private List<String> majorTasks(UUID revisionId) {
		List<String> statuses = jdbc.queryForList("SELECT overall_status FROM opportunity_revision WHERE id = :rev",
			new MapSqlParameterSource("rev", revisionId), String.class);
		if (statuses.isEmpty() || "BLOCKED".equals(statuses.getFirst())) {
			return List.of();
		}
		return fixedInputs.fixedInput(revisionId)
			.filter(input -> input.tasksArea().status() == AreaStatus.READY_DATA)
			.map(input -> visibleTasks(input.tasks()))
			.orElse(List.of());
	}

	/** 근거가 모두 공개 가능한 과업(근거가 없는 과업 포함)의 제목, 순서 그대로. */
	List<String> visibleTasks(List<NoticeFixedInputSource.CoreTask> tasks) {
		Set<UUID> spans = new HashSet<>();
		tasks.forEach(t -> spans.addAll(t.evidenceSpanIds()));
		Set<UUID> available = new HashSet<>();
		if (!spans.isEmpty()) {
			jdbc.query("""
				SELECT s.id, s.availability_status, d.document_status, o.storage_status
				FROM evidence_span s
				JOIN document d ON d.id = s.document_id
				LEFT JOIN stored_object o ON o.id = d.stored_object_id
				WHERE s.id IN (:ids)
				""", new MapSqlParameterSource("ids", spans), rs -> {
				if (NoticeEvidenceService.status(rs.getString("availability_status"), rs.getString("document_status"),
					rs.getString("storage_status"), false) == NoticeEvidenceService.Status.AVAILABLE) {
					available.add(rs.getObject("id", UUID.class));
				}
			});
		}
		// 표시용 이름: 원문 제어문자는 공백으로, 맨 앞 글머리 기호·끝 마침표·끝에 붙은 요구사항 표 항목 이름은 떼고,
		// 글자·숫자가 없는 줄("-----")과 표 항목 이름뿐인 줄("요구사항 ID")은 뺀다(NoticeDisplayText).
		// 저장된 채택 결과는 그대로이며, 새로 채택되는 과업은 저장 때 같은 규칙이 적용된다
		return tasks.stream().filter(t -> available.containsAll(t.evidenceSpanIds()))
			.map(t -> NoticeDisplayText.name(t.purpose())).filter(java.util.Objects::nonNull).toList();
	}
}
