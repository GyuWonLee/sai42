package a509.sai42.analysis.llm.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import java.io.InputStream;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource;
import a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource.ApprovalSource;
import a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource.CandidateMapping;
import a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource.CitationSpan;
import a509.sai42.analysis.input.NoticeFixedInputSource;
import a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput;
import a509.sai42.analysis.llm.api.AssessmentDocument;
import a509.sai42.analysis.llm.api.DocumentExtractionInput;
import a509.sai42.analysis.llm.api.DocumentExtractionResponse;
import a509.sai42.common.domain.DataBasis;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 187 승인 재생(§3, 병합 뒤): BE2 대응기가 표본 8개를 모두 대응한 결과(BE2 `PostprocessResultStoreTest`의 기대값과 같은 대응)를
 * BE3 승인 경로에 넣어 조립 단계까지 가는지 본다.
 * <ul>
 *   <li>고정 입력: BE2 표본 `3_ready_with_evidence.json`의 {@code be3Port}</li>
 *   <li>추출: BE3 표본 `1_ready_with_evidence_extraction.json`(후보 8개)</li>
 *   <li>대응: elig-1 → n2, elig-2 → n4(EXACT_TEXT), elig-3 → n9, eval-1~3 → 012 제목 일치(TITLE_EXACT), task-1 → D-4, task-2 → T-5</li>
 * </ul>
 * 실제 DB 위의 대응 계산은 BE2 통합 테스트가 본다. 여기서는 그 결과 모양이 BE3 승인 규칙을 통과하는지만 고정한다.
 */
class Be2MappingApprovalReplayTest {

	final JsonMapper json = new JsonMapper();
	FixedInput fixed;
	DocumentExtractionResponse extraction;
	DocumentExtractionInput input;
	JsonNode labels;

	final NoticeExtractionCandidateMappingSource mappings = mock(NoticeExtractionCandidateMappingSource.class);
	final NoticeFixedInputSource fixedInputs = mock(NoticeFixedInputSource.class);
	final MappedNoticeExtractionApproval.ApprovedAssembler assembler = mock(MappedNoticeExtractionApproval.ApprovedAssembler.class);

	JsonNode read(String path) throws Exception {
		try (InputStream in = getClass().getResourceAsStream("/contracts/" + path)) {
			return json.readTree(in);
		}
	}

	@BeforeEach
	void load() throws Exception {
		var be2 = read("be2-adoption-manifest/3_ready_with_evidence.json");
		fixed = json.treeToValue(be2.get("be3Port"), FixedInput.class);
		labels = be2.get("labels");
		var tree = (ObjectNode) read("be3-extraction/1_ready_with_evidence_extraction.json");
		tree.remove("_note");
		extraction = json.treeToValue(tree, DocumentExtractionResponse.class);
		List<AssessmentDocument> documents = new ArrayList<>();
		int n = 0;
		for (var d : extraction.documents()) {
			documents.add(new AssessmentDocument(d.documentId(), fixed.noticeVersionId(), n == 0 ? "STANDARD_NOTICE" : "SPECIFICATION_ATTACHMENT",
				String.valueOf((char) ('a' + n++)).repeat(64), 100, "application/pdf", URI.create("https://fixture.test/" + d.documentId()),
				Instant.EPOCH.plusSeconds(300)));
		}
		input = new DocumentExtractionInput(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), DataBasis.COMPANY_SHARED,
			UUID.randomUUID(), fixed.noticeVersionId(), documents);
		when(fixedInputs.fixedInput(fixed.noticeVersionId())).thenReturn(Optional.of(fixed));
	}

	UUID rule(String requirement) {
		return fixed.eligibilityRules().stream().filter(r -> requirement.equals(r.requirement())).findFirst().orElseThrow().ruleId();
	}

	UUID criterion(String title) {
		return fixed.criteria().stream().filter(c -> title.equals(c.title())).findFirst().orElseThrow().criterionId();
	}

	/** BE2 대응기 출력과 같은 모양: 후보 8개 전부, 인용마다 009 하나(위치는 인용 원문 그대로). */
	CandidateMapping fullMapping() {
		Map<String, UUID> ids = new LinkedHashMap<>();
		ids.put("elig-1", rule("소프트웨어사업자 등록"));
		ids.put("elig-2", rule("최근 3년 이내 유사 사업 실적 1건 이상"));
		ids.put("elig-3", rule("부정당업자 제재 기간 중"));
		ids.put("eval-1", criterion("사업 이해도"));
		ids.put("eval-2", criterion("수행 방법론"));
		ids.put("eval-3", criterion("입찰가격"));
		ids.put("task-1", UUID.fromString(labels.get("D-4").asString()));
		ids.put("task-2", UUID.fromString(labels.get("T-5").asString()));
		Map<String, List<CitationSpan>> spans = new LinkedHashMap<>();
		for (var c : extraction.candidates()) {
			List<CitationSpan> list = new ArrayList<>();
			int order = 0;
			for (var citation : c.citations()) {
				list.add(new CitationSpan(citation.documentId(), citation.page(), citation.location(),
					UUID.nameUUIDFromBytes((c.candidateId() + citation.location()).getBytes(java.nio.charset.StandardCharsets.UTF_8)), order++));
			}
			spans.put(c.candidateId(), list);
		}
		return new CandidateMapping(ids, fixed.bundleId(), fixed.pointerSeq(), Instant.parse("2026-11-10T00:00:00Z"), ApprovalSource.AUTO_MATCH, spans);
	}

	@Test
	void 표본_8개가_모두_대응되면_승인_조립까지_간다() {
		assertThat(extraction.candidates()).hasSize(8);
		var mapping = fullMapping();
		when(mappings.findMapping(input.noticeVersionId(), extraction)).thenReturn(Optional.of(mapping));
		when(assembler.assemble(any(), any(), any(), any(), any())).thenAnswer(call -> new NoticeExtractionApproval.Approved(extraction.checksum(),
			a509.sai42.analysis.llm.AssessmentFixtures.seed(), mapping.candidateIds(), call.getArgument(4), Map.of(), null, null, mapping.citationSpans()));

		var approved = new MappedNoticeExtractionApproval(mappings, fixedInputs, assembler).findApproved(input, extraction);

		assertThat(approved).isPresent();
		@SuppressWarnings("unchecked") ArgumentCaptor<Map<UUID, String>> methods = ArgumentCaptor.forClass(Map.class);
		verify(assembler).assemble(eq(input), eq(extraction), eq(fixed), eq(mapping), methods.capture());
		// 방식 코드는 BE3가 정한다. 이 표본은 BE2 평가 단계 저장() 전이라 모든 항목이 UNSPECIFIED 단계다.
		// 그래서 입찰가격은 추출 종류 기본값(QUANTITATIVE)이 된다. 가격 묶음이 표시된 경우는 아래 테스트에서 본다.
		assertThat(methods.getValue()).containsEntry(criterion("입찰가격"), "QUANTITATIVE").containsEntry(criterion("사업 이해도"), "QUALITATIVE")
			.containsEntry(criterion("수행 방법론"), "QUALITATIVE");
		// 추출 후보가 없는 채택 010(LOGICAL 묶음·구성원 조건·인증 조건)이 있어도 승인을 막지 않는다
		assertThat(fixed.eligibilityRules()).hasSize(9);
		assertThat(mapping.candidateIds().values()).doesNotContain(rule("정보보호 관리체계 인증 보유"));
		assertThat(approved.orElseThrow().candidateIds()).isEqualTo(mapping.candidateIds());
	}

	/** BE2가 평가 단계를 주면(가격평가 묶음 = PRICE) 그 묶음의 잎은 PRICE 방식이라 모델 채점 대상에서 빠진다. */
	@Test
	void 가격_묶음으로_표시된_항목은_PRICE_방식이다() {
		List<NoticeFixedInputSource.EvaluationCriterion> criteria = fixed.criteria().stream().map(c ->
			List.of("가격평가", "입찰가격").contains(c.title())
				? new NoticeFixedInputSource.EvaluationCriterion(c.criterionId(), c.parentId(), "PRICE_EVAL", c.title(), c.detail(), c.officialPoints(),
					c.unit(), c.scoringMethodText(), c.leaf(), c.displayOrder())
				: c).toList();
		var stages = List.of(
			new NoticeFixedInputSource.StageSummary("UNSPECIFIED", NoticeFixedInputSource.StageKind.OTHER, new java.math.BigDecimal("70"),
				new java.math.BigDecimal("70"), 0),
			new NoticeFixedInputSource.StageSummary("PRICE_EVAL", NoticeFixedInputSource.StageKind.PRICE, new java.math.BigDecimal("30"),
				new java.math.BigDecimal("30"), 0));
		var withPrice = new FixedInput(fixed.noticeVersionId(), fixed.revisionNo(), fixed.bundleId(), fixed.pointerSeq(), fixed.contentHash(),
			fixed.eligibilityArea(), fixed.eligibilityRules(), fixed.criteriaArea(), criteria, stages, fixed.tasksArea(), fixed.tasks(), fixed.weights());
		var methods = MappedNoticeExtractionApproval.methods(extraction, fullMapping(), withPrice);
		assertThat(methods).containsEntry(criterion("입찰가격"), "PRICE").containsEntry(criterion("사업 이해도"), "QUALITATIVE");
	}

	@Test
	void 후보가_하나라도_남거나_묶음_세대가_다르면_승인_대기다() {
		var full = fullMapping();
		// BE2 계약상 부분 대응은 empty지만, 덜 대응된 값이 와도 BE3는 승인 대기로 처리한다
		Map<String, UUID> partialIds = new LinkedHashMap<>(full.candidateIds());
		partialIds.remove("eval-3");
		Map<String, List<CitationSpan>> partialSpans = new LinkedHashMap<>(full.citationSpans());
		partialSpans.remove("eval-3");
		var partial = new CandidateMapping(partialIds, full.bundleId(), full.pointerSeq(), full.approvedAt(), ApprovalSource.AUTO_MATCH, partialSpans);
		var stale = new CandidateMapping(full.candidateIds(), full.bundleId(), full.pointerSeq() + 1, full.approvedAt(), ApprovalSource.AUTO_MATCH,
			full.citationSpans());
		when(mappings.findMapping(input.noticeVersionId(), extraction)).thenReturn(Optional.empty(), Optional.of(partial), Optional.of(stale));
		var approval = new MappedNoticeExtractionApproval(mappings, fixedInputs, assembler);

		assertThat(approval.findApproved(input, extraction)).as("BE2가 empty(PENDING_REVIEW)를 준 경우").isEmpty();
		assertThat(approval.findApproved(input, extraction)).as("덜 대응된 값").isEmpty();
		assertThat(approval.findApproved(input, extraction)).as("재채택으로 포인터 세대가 바뀐 대응").isEmpty();
		verifyNoInteractions(assembler);
	}
}
