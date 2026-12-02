package a509.sai42.analysis.notice;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;

import a509.sai42.analysis.input.NoticeAdoptedEvidenceSource;
import a509.sai42.analysis.input.NoticeFixedInputSource;
import a509.sai42.analysis.llm.application.AdoptedNoticePreparation;

/**
 * 원문 추출 모드(11-17): 공고 추출 행으로 만든 고정 입력이 채택 경로 관문({@link AdoptedNoticePreparation})을 그대로 통과하고,
 * 묶음 ID로 BE2 포트와 추출 행을 고르는지.
 */
class ExtractedNoticeInputsTest {

	static final UUID VERSION = UUID.fromString("00000000-0000-0000-0000-0000000000ee");
	final NoticeExtractionRepository repository = mock(NoticeExtractionRepository.class);
	final NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
	final NoticeFixedInputSource be2 = mock(NoticeFixedInputSource.class);
	final NoticeAdoptedEvidenceSource be2Evidence = mock(NoticeAdoptedEvidenceSource.class);

	NoticeExtractionRepository.Row row() {
		var items = new NoticeExtractionResponseReader().read(NoticeExtractionResponseReaderTest.response(null),
			NoticeExtractionResponseReaderTest.REQUEST, NoticeExtractionResponseReaderTest.EXTRACTION, NoticeExtractionResponseReaderTest.MANIFEST);
		return new NoticeExtractionRepository.Row(NoticeExtractionResponseReaderTest.EXTRACTION, UUID.randomUUID(), "a".repeat(64), "model", "notice-extraction-v1",
			"SUCCEEDED", 1, NoticeExtractionResponseReaderTest.REQUEST, null, items, items.checksum(), NoticeExtractionResponseReaderTest.MANIFEST);
	}

	ExtractedNoticeInputs inputs(boolean useParsedData, NoticeExtractionRepository.Row row) {
		when(jdbc.queryForObject(anyString(), any(SqlParameterSource.class), eq(Long.class))).thenReturn(4L);
		when(repository.find(row.id())).thenReturn(Optional.of(row));
		return new ExtractedNoticeInputs(be2, be2Evidence, repository, jdbc, null, useParsedData, v -> Optional.of(row));
	}

	@Test
	void 추출_입력은_채택_경로_관문을_통과한다() {
		var row = row();
		var inputs = inputs(false, row);
		var fixed = inputs.fixedInputs().fixedInput(VERSION).orElseThrow();
		assertThat(fixed.bundleId()).isEqualTo(row.id());
		assertThat(fixed.pointerSeq()).isEqualTo(1);
		assertThat(fixed.contentHash()).isEqualTo(row.itemsChecksum());
		assertThat(fixed.revisionNo()).isEqualTo(4L);
		assertThat(fixed.ready()).isTrue();
		assertThat(fixed.tasksArea().taskEvidenceState()).isEqualTo(NoticeFixedInputSource.TaskEvidenceState.ADOPTED_013);
		assertThat(fixed.weights()).allMatch(w -> ExtractedNoticeInputs.WEIGHT_POLICY.equals(w.weightVersion()) && w.weight().signum() > 0);
		var evidence = inputs.evidence().current(VERSION, row.id(), 1);

		var prepared = new AdoptedNoticePreparation(fixed, evidence);

		// 가격 잎은 서버 방식(PRICE), 나머지 배점 잎은 추출 방식으로 채운다
		assertThat(prepared.methodTargets()).extracting(NoticeFixedInputSource.EvaluationCriterion::criterionId)
			.containsExactlyInAnyOrderElementsOf(ExtractedNoticeInputs.methods(row.items()).keySet());
		assertThat(prepared.leaves()).hasSize(3);
		verify(be2, never()).fixedInput(any());
	}

	/** 배점 미확인 추출(평가 항목 0건): 채택 경로와 같이 평가 영역 EMPTY_CONFIRMED(증명 = 추출 행)로 넘긴다. */
	@Test
	void 배점_미확인_추출은_평가_영역을_EMPTY_CONFIRMED로_넘긴다() {
		String ratioOnly = """
			[{"localId":"c1","parentLocalId":null,"stage":"TECHNICAL","title":"기술능력평가","detail":"반영비율 90%%","points":null,"unit":"%%","method":null,"scoringMethodText":null,"citations":%s}]
			""".formatted(NoticeExtractionResponseReaderTest.citation("기술능력평가 90%"));
		var items = new NoticeExtractionResponseReader().read(NoticeExtractionResponseReaderTest.response(ratioOnly),
			NoticeExtractionResponseReaderTest.REQUEST, NoticeExtractionResponseReaderTest.EXTRACTION, NoticeExtractionResponseReaderTest.MANIFEST);
		var row = new NoticeExtractionRepository.Row(NoticeExtractionResponseReaderTest.EXTRACTION, UUID.randomUUID(), "a".repeat(64), "model", "notice-extraction-v1",
			"SUCCEEDED", 1, NoticeExtractionResponseReaderTest.REQUEST, null, items, items.checksum(), NoticeExtractionResponseReaderTest.MANIFEST);
		var fixed = inputs(false, row).fixedInputs().fixedInput(VERSION).orElseThrow();
		assertThat(fixed.criteria()).isEmpty();
		assertThat(fixed.criteriaArea().status()).isEqualTo(NoticeFixedInputSource.AreaStatus.EMPTY_CONFIRMED);
		assertThat(fixed.criteriaArea().proofRef()).isEqualTo(row.id());
		assertThat(fixed.ready()).isTrue();
	}

	/** 해군 AI 조교 공고 실제 응답(기술 원배점 100 + 가격 10, 11-17): 채택 관문과 공식 채점 정책의 배점 규칙을 통과한다. */
	@Test
	void 기술_100_가격_10_공고도_채택_관문과_채점_정책을_통과한다() throws Exception {
		String content = new String(getClass().getResourceAsStream("/notice-extraction/navy-ai-assistant-response.json").readAllBytes(),
			java.nio.charset.StandardCharsets.UTF_8);
		var manifest = java.util.List.of(
			new NoticeExtractionResponseReader.ManifestDocument(UUID.fromString("ac44f2fb-6e25-7760-adaa-0814f1185dc9"), "STANDARD_NOTICE", "1. 재공고문.pdf"),
			new NoticeExtractionResponseReader.ManifestDocument(UUID.fromString("adbdbe6b-0fe8-73bc-a92b-809e79a39850"), "SPECIFICATION_ATTACHMENT", "4. 제안요청서.pdf"));
		UUID extraction = UUID.randomUUID();
		var items = new NoticeExtractionResponseReader().read(content, UUID.fromString("fd5b9f2e-68c7-76ee-a97e-69aa65db17d0"), extraction, manifest);
		var row = new NoticeExtractionRepository.Row(extraction, UUID.randomUUID(), "a".repeat(64), "model", "notice-extraction-v1", "SUCCEEDED", 1,
			UUID.randomUUID(), null, items, items.checksum(), manifest);
		var inputs = inputs(false, row);

		var prepared = new AdoptedNoticePreparation(inputs.fixedInputs().fixedInput(VERSION).orElseThrow(), inputs.evidence().current(VERSION, row.id(), 1));

		assertThat(prepared.leaves()).hasSize(22);
		assertThat(prepared.methodTargets()).hasSize(21);
		// 공식 채점 정책: 가격 잎은 PRICE, 기술 잎은 추출 방식. 잎 합 110이지만 기술 잎 합 100이라 통과한다
		var policy = new java.util.LinkedHashMap<UUID, a509.sai42.analysis.llm.api.OfficialScoringPolicy.Criterion>();
		var official = new java.util.ArrayList<a509.sai42.analysis.llm.api.ClassificationInput.OfficialCriterion>();
		var methods = ExtractedNoticeInputs.methods(items);
		for (var c : prepared.leaves()) {
			String method = prepared.price(c) ? "PRICE" : methods.get(c.criterionId());
			official.add(new a509.sai42.analysis.llm.api.ClassificationInput.OfficialCriterion(c.criterionId(), null, c.title(), c.officialPoints(), c.unit(),
				method, prepared.refs(c.criterionId())));
			policy.put(c.criterionId(), new a509.sai42.analysis.llm.api.OfficialScoringPolicy.Criterion("QUALITATIVE".equals(method)
				? a509.sai42.analysis.llm.api.OfficialScoringPolicy.Kind.QUALITATIVE : a509.sai42.analysis.llm.api.OfficialScoringPolicy.Kind.QUANTITATIVE, null));
		}
		new a509.sai42.analysis.llm.api.OfficialScoringPolicy(policy).validate(official);
		assertThat(a509.sai42.analysis.llm.api.OfficialScoringPolicy.pointsComplete(new java.math.BigDecimal("110"), new java.math.BigDecimal("110"), false))
			.as("가격 잎 없이 110이면 거절").isFalse();
	}

	@Test
	void 묶음_ID로_BE2와_추출을_고른다() {
		var row = row();
		var inputs = inputs(true, row);
		UUID be2Bundle = UUID.randomUUID();
		when(repository.find(be2Bundle)).thenReturn(Optional.empty());
		when(be2.fixedInput(VERSION)).thenReturn(Optional.empty());
		when(be2.fixedInput(VERSION, be2Bundle, 7)).thenReturn(Optional.empty());

		assertThat(inputs.fixedInputs().fixedInput(VERSION)).as("BE2 채택 모드의 현재 입력은 BE2 포트").isEmpty();
		verify(be2).fixedInput(VERSION);
		assertThat(inputs.fixedInputs().fixedInput(VERSION, row.id(), 1)).as("모드와 무관하게 고정한 추출 묶음은 추출 행").isPresent();
		assertThat(inputs.fixedInputs().fixedInput(VERSION, row.id(), 2)).isEmpty();
		inputs.fixedInputs().fixedInput(VERSION, be2Bundle, 7);
		verify(be2).fixedInput(VERSION, be2Bundle, 7);
	}

	@Test
	void 조건_줄_정보는_분류_내용_첫_인용을_준다() {
		var row = row();
		var conditions = inputs(false, row).conditions(row);
		var license = row.items().eligibilityRules().get(1);
		var condition = conditions.get(license.id());
		assertThat(condition.category()).isEqualTo("INDUSTRY_LICENSE");
		assertThat(condition.requirement()).isEqualTo("소프트웨어사업자(1468)");
		assertThat(condition.noticeEvidenceReadable()).isTrue();
		@SuppressWarnings("unchecked")
		var evidence = (java.util.Map<String, Object>) condition.noticeEvidence();
		assertThat(evidence).containsEntry("page", 3).containsEntry("fileName", "제안요청서.pdf").containsEntry("quote", "업종 1468");
		var group = conditions.get(row.items().eligibilityRules().getFirst().id());
		assertThat(group.category()).isEqualTo("LOGICAL");
		assertThat(group.noticeEvidence()).isNull();
	}
}
