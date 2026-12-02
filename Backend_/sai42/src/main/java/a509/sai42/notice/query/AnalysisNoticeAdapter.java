package a509.sai42.notice.query;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.analysis.api.AnalysisNoticeSource;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.notice.fixedinput.NoticeRuleTargetService;
import a509.sai42.notice.preparation.SubmissionRequirementSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * BE3 분석 조회용 공고 포트({@link AnalysisNoticeSource})의 BE2 구현(DB-10 1단계). 구현이 없으면 BE3 분석 상세·요약 API가
 * 500을 낸다.
 *
 * <ul>
 *   <li>{@link #findNotices}: 002 공고·신청 단위 id와 record_status. 없는 id는 빠진다(BE3가 404로 처리).</li>
 *   <li>{@link #detail}: <b>분석에 고정된 공고 버전</b>(최신이 아님) 기준. 신청 단위 버전이면 부모 공고 버전의 항목도 함께 본다(B7: R·S0는
 *       부모 공고 003). 버전이 그 공고의 것이 아니면 404.</li>
 *   <li>조건(010): id → 분류·요건 문구. 분류는 구조화 매핑표(11-06) {@code predicate_json.ruleType}, 없으면 rule_kind.
 *       기준일 종류는 {@code predicate_json.referenceTime}이 문자열일 때만. 추정하지 않는다.</li>
 *   <li>공고 근거({@code noticeEvidence}): 규칙의 013 근거가 모두 열람 가능일 때만 대표 근거 {@code {evidenceId, documentId,
 *       quote, page, fileName}}과 {@code noticeEvidenceReadable=true}. 근거가 없거나 하나라도 열람 불가, 또는 근거 조회가 실패하면
 * null·false(포트 계약). 근거는 표시용이라 조회 실패로 8.2 전체를 막지 않는다(BE3 리뷰).
 *       권장 조치({@code suggestedAction})는 BE3 정책이라 null.</li>
 *   <li>제출 서류(106): 준비 항목과 같은 범위 규칙(채택된 제출 영역 R, 채택 전이면 결과 세트 밖 기존 행).</li>
 *   <li>대표 기준일: 대표 마감 정책(NTC-007 3.12) 합의 전이라 null(공고 목록·상세와 같음).</li>
 * </ul>
 */
@Component
public class AnalysisNoticeAdapter implements AnalysisNoticeSource {

	private static final Logger log = LoggerFactory.getLogger(AnalysisNoticeAdapter.class);

	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper jsonMapper;
	// 필수 주입: 빠지면 기동 때 바로 드러난다("010 대상 없음"과 "연결 누락"을 빈 결과로 섞지 않는다, BE3 리뷰)
	private final NoticeRuleTargetService ruleTargetService;
	/**
	 * 근거 조회 전용 읽기 트랜잭션(REQUIRES_NEW). 같은 트랜잭션에서 SQL이 실패하면 PostgreSQL이 트랜잭션을 중단 상태로 두어
	 * 뒤 조회와 호출자(BE3) 트랜잭션까지 실패하므로, 실패해도 바깥 트랜잭션에 영향이 없게 떼어 둔다.
	 */
	private final TransactionTemplate evidenceReads;

	public AnalysisNoticeAdapter(NamedParameterJdbcTemplate jdbc, JsonMapper jsonMapper,
		NoticeRuleTargetService ruleTargetService, PlatformTransactionManager transactions) {
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
		this.ruleTargetService = java.util.Objects.requireNonNull(ruleTargetService, "ruleTargetService");
		this.evidenceReads = new TransactionTemplate(transactions);
		this.evidenceReads.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
		this.evidenceReads.setReadOnly(true);
	}

	@Override
	@Transactional(readOnly = true)
	public Map<UUID, Notice> findNotices(Set<UUID> noticeIds) {
		Map<UUID, Notice> found = new HashMap<>();
		if (noticeIds == null || noticeIds.isEmpty()) {
			return found;
		}
		jdbc.query("SELECT id, record_status FROM opportunity WHERE id IN (:ids)",
			new MapSqlParameterSource("ids", noticeIds), rs -> {
				UUID id = rs.getObject("id", UUID.class);
				found.put(id, new Notice(id, rs.getString("record_status")));
			});
		return found;
	}

	/**
	 * 회사 단위 필요 정보 API(BE3 §14)의 010 대상. {@link NoticeRuleTargetService}(채택 묶음 010, 신청 단위면
	 * 부모 채택)를 그대로 쓰고, BE3가 넘긴 신청 단위 noticeId별로 담는다. 같은 버전을 쓰는 신청 단위가 여럿이면 각 noticeId에 같은 목록을
	 * 담고, 각 대상의 noticeId는 키와 같게 맞춘다(BE3 11-12 1안). 모르는·준비 안 된 버전의 공고는 키가 없다.
	 */
	@Override
	@Transactional(readOnly = true)
	public Map<UUID, List<RuleTarget>> ruleTargets(Map<UUID, UUID> notices) {
		if (notices.size() > 200) {
			throw new IllegalArgumentException("ruleTargets accepts at most 200 notices");
		}
		if (notices.isEmpty()) {
			return Map.of();
		}
		Map<UUID, List<NoticeRuleTargetService.RuleTarget>> byVersion =
			ruleTargetService.ruleTargets(notices.values());
		Map<UUID, List<RuleTarget>> result = new LinkedHashMap<>();
		notices.forEach((noticeId, version) -> {
			var rules = byVersion.get(version);
			if (rules == null) {
				return;
			}
			result.put(noticeId, rules.stream().map(r -> new RuleTarget(r.ruleId(), noticeId, r.parentNoticeId(), r.category(),
				r.subject(), r.requirement(), r.mandatory(), r.ruleKind(),
				r.targets().stream().map(t -> new Target(t.code(), t.name())).toList())).toList());
		});
		return result;
	}

	@Override
	@Transactional(readOnly = true)
	public DetailMetadata detail(UUID noticeId, UUID noticeVersionId) {
		List<Map<String, Object>> versions = jdbc.queryForList("""
			SELECT r.id, r.parent_opportunity_revision_id FROM opportunity_revision r
			WHERE r.id = :rev AND r.opportunity_id = :notice
			""", new MapSqlParameterSource("rev", noticeVersionId).addValue("notice", noticeId));
		if (versions.isEmpty()) {
			throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);
		}
		UUID parent = (UUID) versions.getFirst().get("parent_opportunity_revision_id");
		// 요구(010·106)를 읽을 버전: 신청 단위면 부모 공고 버전(B7). 자기 버전 행도 함께 본다(구조화 도입 전 행).
		UUID requirementRevision = parent == null ? noticeVersionId : parent;
		MapSqlParameterSource p = new MapSqlParameterSource("rev", noticeVersionId)
			.addValue("reqRev", requirementRevision);

		Map<UUID, Condition> conditions = new LinkedHashMap<>();
		// 순서(BE3 11-12 1안): 현재 채택 묶음이 자격 영역으로 채택한 R의 행을 먼저(rule_order, item_id), 나머지(재시도·채택 안 된 R,
		// 구조화 도입 전 행)는 그 뒤. 조회용 map에는 지금처럼 모든 행을 둔다(재채택 뒤에도 예전 분석의 ruleId를 찾을 수 있게)
		jdbc.query("""
			SELECT e.id, e.rule_kind, e.title, e.description, e.predicate_json::text AS predicate
			FROM eligibility_rule e
			WHERE e.opportunity_revision_id IN (:rev, :reqRev)
			ORDER BY CASE WHEN e.result_set_id IN (
			             SELECT a.result_set_id FROM notice_adoption_pointer ptr
			             JOIN notice_adoption_bundle b ON b.id = ptr.adoption_bundle_id
			             JOIN notice_review_area_adoption a ON a.review_snapshot_id = b.review_snapshot_id AND a.area = 'ELIGIBILITY'
			             WHERE ptr.opportunity_revision_id = :reqRev) THEN 0 ELSE 1 END,
			         e.rule_order, e.item_id
			""", p, rs -> {
			JsonNode predicate = rs.getString("predicate") == null ? null : jsonMapper.readTree(rs.getString("predicate"));
			String category = text(predicate, "ruleType");
			// 표시용 글은 원문 제어문자(U+0001 등)를 공백으로 바꾸고 맨 앞 글머리 기호("○" 등)는 떼서 내려준다(저장 값은 그대로, NoticeDisplayText)
			String conditionTitle = NoticeDisplayText.label(rs.getString("title"));
			String conditionDescription = NoticeDisplayText.label(rs.getString("description"));
			conditions.put(rs.getObject("id", UUID.class), new Condition(
				category == null ? rs.getString("rule_kind") : category,
				conditionDescription == null ? conditionTitle : conditionTitle + " — " + conditionDescription,
				null, NoticeDisplayText.text(text(predicate, "referenceTime")), null, false));
		});
		Map<UUID, Map<String, Object>> evidence;
		try {
			evidence = evidenceReads.execute(status -> readableEvidence(conditions.keySet(), noticeVersionId, requirementRevision));
		} catch (RuntimeException e) {
			// 포트 계약: 조회 실패는 noticeEvidenceReadable=false. 조건 판정 표시까지 막지 않는다
			log.warn("8.2 조건 근거 조회 실패 — 근거 없이 응답 version={}", noticeVersionId, e);
			evidence = Map.of();
		}
		evidence.forEach((ruleId, e) -> {
			Condition c = conditions.get(ruleId);
			conditions.put(ruleId, new Condition(c.category(), c.requirement(), e, c.referenceDateType(),
				c.suggestedAction(), true));
		});

		List<Map<String, Object>> submissionItems = new ArrayList<>();
		jdbc.query("""
			SELECT s.id, s.title, s.description, s.is_required, s.requiredness, s.required_condition, s.submission_phase,
			       s.due_at, s.accepted_formats_json::text AS formats
			FROM submission_requirements s WHERE %s
			ORDER BY s.submission_phase, s.item_id
			""".formatted(SubmissionRequirementSource.USABLE), p, rs -> {
			Map<String, Object> item = new LinkedHashMap<>();
			item.put("submissionItemId", rs.getObject("id", UUID.class));
			item.put("name", NoticeDisplayText.label(rs.getString("title")));
			item.put("description", NoticeDisplayText.text(rs.getString("description")));
			// required는 호환용(MANDATORY·CONDITIONAL만 true). 판단·표시 기준은 requiredness(106, AI 11-07 합의)
			item.put("required", rs.getBoolean("is_required"));
			item.put("requiredness", rs.getString("requiredness"));
			item.put("requiredCondition", rs.getString("required_condition"));
			item.put("phase", rs.getString("submission_phase"));
			Timestamp due = rs.getTimestamp("due_at");
			item.put("deadline", due == null ? null : due.toInstant());
			item.put("formats", rs.getString("formats") == null ? null
				: jsonMapper.readValue(rs.getString("formats"), List.class));
			submissionItems.add(item);
		});
		return new DetailMetadata(conditions, submissionItems, null);
	}

	/**
	 * 8.2 조건 근거(FE 11-16): 규칙 노드 자신의 013(ELIGIBILITY_RULE, DIRECT·EQUIVALENT)이 가리키는 009. 분석 입력
	 * ({@code CoreTaskEvidenceSpans#ruleEvidenceSpanIds})과 같은 연결이고, 010·013은 봉인 뒤 바뀌지 않으므로 분석 당시 근거와 같다.
	 * 연결된 근거가 하나 이상이고 <b>모두</b> 3.12 공개 기준({@link NoticeEvidenceService#status})으로 AVAILABLE일 때만
	 * {@code noticeEvidenceReadable=true}이고, 대표 근거(009 id 소문자 문자열 오름차순 첫째, 분석 입력 순서와 같음)의
	 * {@code {evidenceId, documentId, quote, page, fileName}}을 준다. 그 밖에는 근거를 넣지 않는다(포트 계약).
	 * 품질 차단은 요청 버전과 요구 버전(신청 단위면 부모 공고 버전, 010·근거 문서가 속한 버전) 중 하나라도 BLOCKED면 차단이다(BE3 리뷰).
	 *
	 * @return 열람 가능한 규칙 id → 대표 근거(열람 불가·근거 없는 규칙은 키 없음)
	 */
	private Map<UUID, Map<String, Object>> readableEvidence(Set<UUID> ruleIds, UUID noticeVersionId, UUID requirementRevision) {
		Map<UUID, Map<String, Object>> result = new HashMap<>();
		if (ruleIds.isEmpty()) {
			return result;
		}
		boolean qualityBlocked = Boolean.TRUE.equals(jdbc.queryForObject(
			"SELECT bool_or(overall_status = 'BLOCKED') FROM opportunity_revision WHERE id IN (:rev, :reqRev)",
			new MapSqlParameterSource("rev", noticeVersionId).addValue("reqRev", requirementRevision), Boolean.class));
		Map<UUID, List<Map<String, Object>>> byRule = new HashMap<>();
		jdbc.query("""
			SELECT DISTINCT l.entity_id, s.id, s.document_id, s.quote_text, s.page_no, s.availability_status,
			       d.document_status, d.original_name, o.storage_status
			FROM entity_evidence l
			JOIN evidence_span s ON s.id = l.evidence_span_id
			JOIN document d ON d.id = s.document_id
			LEFT JOIN stored_object o ON o.id = d.stored_object_id
			WHERE l.entity_type = 'ELIGIBILITY_RULE' AND l.link_role IN ('DIRECT', 'EQUIVALENT') AND l.entity_id IN (:ids)
			""", new MapSqlParameterSource("ids", ruleIds), rs -> {
			Map<String, Object> span = new HashMap<>();
			span.put("id", rs.getObject("id", UUID.class));
			span.put("documentId", rs.getObject("document_id", UUID.class));
			span.put("quote", NoticeDisplayText.text(rs.getString("quote_text")));
			span.put("page", rs.getObject("page_no"));
			span.put("fileName", rs.getString("original_name"));
			span.put("available", NoticeEvidenceService.status(rs.getString("availability_status"),
				rs.getString("document_status"), rs.getString("storage_status"), qualityBlocked)
				== NoticeEvidenceService.Status.AVAILABLE);
			byRule.computeIfAbsent(rs.getObject("entity_id", UUID.class), k -> new ArrayList<>()).add(span);
		});
		byRule.forEach((ruleId, spans) -> {
			if (!spans.stream().allMatch(s -> (Boolean) s.get("available"))) {
				return;
			}
			spans.sort(java.util.Comparator.comparing(s -> s.get("id").toString()));
			Map<String, Object> first = spans.getFirst();
			Map<String, Object> evidence = new LinkedHashMap<>();
			evidence.put("evidenceId", first.get("id"));
			evidence.put("documentId", first.get("documentId"));
			evidence.put("quote", first.get("quote"));
			evidence.put("page", first.get("page"));
			evidence.put("fileName", first.get("fileName"));
			result.put(ruleId, evidence);
		});
		return result;
	}

	private static String text(JsonNode node, String field) {
		JsonNode value = node == null ? null : node.get(field);
		return value != null && value.isString() && !value.asString().isBlank() ? value.asString() : null;
	}
}
