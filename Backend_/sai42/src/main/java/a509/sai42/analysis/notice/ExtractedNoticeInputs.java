package a509.sai42.analysis.notice;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import a509.sai42.analysis.api.AnalysisNoticeSource;
import a509.sai42.analysis.input.NoticeAdoptedEvidenceSource;
import a509.sai42.analysis.input.NoticeFixedInputSource;
import a509.sai42.analysis.input.NoticeFixedInputSource.Area;
import a509.sai42.analysis.input.NoticeFixedInputSource.AreaStatus;
import a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput;

/**
 * 원문 추출 모드(11-17): 공고 추출 행으로 BE2 고정 입력과 같은 모양의 값을 만들고, 분석이 고정한 채택 묶음 ID가 추출 ID인지로
 * BE2 포트와 이 값을 고른다. 분석 실행·9.6·8.2가 모두 이 경로를 쓰므로 모드와 무관하게 "분석 당시 고정한 묶음"을 다시 읽는다.
 * <ul>
 *   <li>채택 묶음 = 추출 행 ID, 포인터 = 1, 내용 해시 = 추출 항목 해시(DB fn_be3_notice_extraction_input과 같은 규칙).</li>
 *   <li>영역: 자격 규칙·과업이 없으면 EMPTY_CONFIRMED(증명 = 추출 ID), 평가 항목은 늘 있다(없으면 추출이 거절됨).</li>
 *   <li>과업 근거 = 과업 인용(ADOPTED_013 자리), 가중치 = BE3 동일 비중({@value #WEIGHT_POLICY}).</li>
 *   <li>공고 날짜는 BE2 공고 버전 날짜(채택과 무관한 003 값)를 그대로 쓴다.</li>
 * </ul>
 * BE2 포트를 대신하는 빈이 아니다(BE2 공고 요약은 계속 BE2 포트를 쓴다). BE3 분석 쪽만 {@link #fixedInputs()}·{@link #evidence()}를 쓴다.
 */
public final class ExtractedNoticeInputs {

	public static final String WEIGHT_POLICY = "be3-equal-weight/v1";
	public static final String WEIGHT_MODE = "EQUAL";

	/** 공고 날짜 조회(BE2 NoticeBidDeadlines와 같은 값). 없으면 날짜 없음. */
	@FunctionalInterface
	public interface Dates {
		NoticeFixedInputSource.NoticeDates of(UUID noticeVersionId);
	}

	private final NoticeFixedInputSource be2;
	private final NoticeAdoptedEvidenceSource be2Evidence;
	private final NoticeExtractionRepository repository;
	private final NamedParameterJdbcTemplate jdbc;
	private final Dates dates;
	private final boolean useParsedData;
	private final Function<UUID, Optional<NoticeExtractionRepository.Row>> current;

	/**
	 * @param be2           BE2 고정 입력 포트(없으면 null: 추출 묶음만 읽는다)
	 * @param useParsedData 스위치(true면 새 분석의 현재 입력은 BE2 채택, false면 공고 추출)
	 * @param current       공고 버전 → 이 실행 구성의 현재 성공 추출(원문 추출 모드에서만 부른다)
	 */
	public ExtractedNoticeInputs(NoticeFixedInputSource be2, NoticeAdoptedEvidenceSource be2Evidence, NoticeExtractionRepository repository,
		NamedParameterJdbcTemplate jdbc, Dates dates, boolean useParsedData, Function<UUID, Optional<NoticeExtractionRepository.Row>> current) {
		this.be2 = be2;
		this.be2Evidence = be2Evidence;
		this.repository = Objects.requireNonNull(repository);
		this.jdbc = Objects.requireNonNull(jdbc);
		this.dates = dates == null ? v -> NoticeFixedInputSource.NoticeDates.UNKNOWN : dates;
		this.useParsedData = useParsedData;
		this.current = Objects.requireNonNull(current);
	}

	public boolean useParsedData() {
		return useParsedData;
	}

	/** 묶음 ID가 성공한 공고 추출인지. */
	public Optional<NoticeExtractionRepository.Row> extraction(UUID bundleId) {
		return bundleId == null ? Optional.empty() : repository.find(bundleId).filter(r -> "SUCCEEDED".equals(r.status()));
	}

	/** 분석 실행·9.6·8.2용 고정 입력 포트. */
	public NoticeFixedInputSource fixedInputs() {
		return new NoticeFixedInputSource() {
			@Override
			public Optional<FixedInput> fixedInput(UUID noticeVersionId) {
				if (useParsedData) return be2 == null ? Optional.empty() : be2.fixedInput(noticeVersionId);
				return current.apply(noticeVersionId).map(row -> build(noticeVersionId, row));
			}

			@Override
			public Optional<FixedInput> fixedInput(UUID noticeVersionId, UUID bundleId, long pointerSeq) {
				var row = extraction(bundleId);
				if (row.isPresent()) return pointerSeq == 1 ? Optional.of(build(noticeVersionId, row.get())) : Optional.empty();
				return be2 == null ? Optional.empty() : be2.fixedInput(noticeVersionId, bundleId, pointerSeq);
			}
		};
	}

	/** 근거 구간 포트: 추출 묶음이면 추출 인용, 아니면 BE2 013→009. */
	public NoticeAdoptedEvidenceSource evidence() {
		return (noticeVersionId, bundleId, pointerSeq) -> {
			var row = extraction(bundleId);
			if (row.isPresent()) {
				if (pointerSeq != 1) throw new IllegalStateException("Notice extraction pointer is always 1");
				return snapshot(noticeVersionId, row.get());
			}
			if (be2Evidence == null) throw new IllegalStateException("BE2 adopted evidence port is not bound");
			return be2Evidence.current(noticeVersionId, bundleId, pointerSeq);
		};
	}

	/** 추출 항목의 BE3 방식 코드(가격이 아닌 배점 잎만). 분석별 1단계 호출 대신 쓴다. */
	public static Map<UUID, String> methods(NoticeExtractionItems items) {
		Map<UUID, String> methods = new LinkedHashMap<>();
		for (var c : items.criteria()) {
			if (c.points() != null && c.method() != null && "TECHNICAL".equals(c.stage())) methods.put(c.id(), c.method());
		}
		return methods;
	}

	FixedInput build(UUID noticeVersionId, NoticeExtractionRepository.Row row) {
		var items = row.items();
		long revisionNo = jdbc.queryForObject("SELECT revision_no FROM opportunity_revision WHERE id=:id",
			new MapSqlParameterSource("id", noticeVersionId), Long.class);
		List<NoticeFixedInputSource.EligibilityRule> rules = new ArrayList<>();
		for (var r : items.eligibilityRules()) {
			rules.add(new NoticeFixedInputSource.EligibilityRule(r.id(), r.parentId(), r.kind(), r.logicalOperator(), r.mandatory(), r.requirement(),
				r.applicationScope(), r.comparison(), r.requiredValue(), NoticeExtractionItems.SCHEMA_VERSION, row.promptVersion(), r.citationIds(),
				r.ruleType()));
		}
		Set<UUID> parents = new HashSet<>();
		items.criteria().forEach(c -> { if (c.parentId() != null) parents.add(c.parentId()); });
		List<NoticeFixedInputSource.EvaluationCriterion> criteria = new ArrayList<>();
		for (var c : items.criteria()) {
			criteria.add(new NoticeFixedInputSource.EvaluationCriterion(c.id(), c.parentId(), c.stage(), c.title(), c.detail(), c.points(), c.unit(),
				c.scoringMethodText(), !parents.contains(c.id()), c.order()));
		}
		List<NoticeFixedInputSource.CoreTask> tasks = new ArrayList<>();
		List<NoticeFixedInputSource.TaskWeight> weights = new ArrayList<>();
		for (var t : items.tasks()) {
			tasks.add(new NoticeFixedInputSource.CoreTask(t.id(), t.purpose(), t.technology(), t.deliverables(), t.scope(), t.citationIds()));
			weights.add(new NoticeFixedInputSource.TaskWeight(t.id(), BigDecimal.ONE, WEIGHT_POLICY, WEIGHT_MODE));
		}
		UUID proof = row.id();
		Area eligibilityArea = rules.isEmpty() ? new Area(AreaStatus.EMPTY_CONFIRMED, proof) : new Area(AreaStatus.READY_DATA, null);
		// 배점 미확인 추출(평가 항목 0건, 11-17): 채택 경로와 같이 평가 영역 EMPTY_CONFIRMED로 넘겨 점수 없이 분석한다
		Area criteriaArea = NoticeExtractionResponseReader.pointsUnconfirmed(items) ? new Area(AreaStatus.EMPTY_CONFIRMED, proof)
			: new Area(AreaStatus.READY_DATA, null);
		Area tasksArea = tasks.isEmpty() ? new Area(AreaStatus.EMPTY_CONFIRMED, proof)
			: new Area(AreaStatus.READY_DATA, null, null, null, NoticeFixedInputSource.TaskEvidenceState.ADOPTED_013);
		return new FixedInput(noticeVersionId, revisionNo, row.id(), 1, row.itemsChecksum(), eligibilityArea, rules, criteriaArea, criteria,
			stages(items), tasksArea, tasks, weights, null, dates.of(noticeVersionId));
	}

	/** 평가 묶음 합산표(대조용, BE3는 잎 배점으로 다시 계산한다). */
	static List<NoticeFixedInputSource.StageSummary> stages(NoticeExtractionItems items) {
		Map<String, BigDecimal[]> sums = new LinkedHashMap<>();
		Map<String, Integer> unscored = new HashMap<>();
		Set<UUID> parents = new HashSet<>();
		items.criteria().forEach(c -> { if (c.parentId() != null) parents.add(c.parentId()); });
		for (var c : items.criteria()) {
			var sum = sums.computeIfAbsent(c.stage(), k -> new BigDecimal[] {BigDecimal.ZERO, BigDecimal.ZERO});
			boolean leaf = !parents.contains(c.id());
			if (leaf && c.points() != null) sum[0] = sum[0].add(c.points());
			if (c.parentId() == null && c.points() != null) sum[1] = sum[1].add(c.points());
			if (leaf && c.points() == null) unscored.merge(c.stage(), 1, Integer::sum);
		}
		List<NoticeFixedInputSource.StageSummary> out = new ArrayList<>();
		sums.forEach((stage, sum) -> out.add(new NoticeFixedInputSource.StageSummary(stage,
			"PRICE".equals(stage) ? NoticeFixedInputSource.StageKind.PRICE : NoticeFixedInputSource.StageKind.TECHNICAL, sum[0], sum[1],
			unscored.getOrDefault(stage, 0))));
		return out;
	}

	NoticeAdoptedEvidenceSource.Snapshot snapshot(UUID noticeVersionId, NoticeExtractionRepository.Row row) {
		var items = row.items();
		Map<UUID, NoticeExtractionItems.Citation> citations = new HashMap<>();
		items.citations().forEach(c -> citations.put(c.id(), c));
		Map<UUID, List<NoticeAdoptedEvidenceSource.Span>> byEntity = new LinkedHashMap<>();
		Function<List<UUID>, List<NoticeAdoptedEvidenceSource.Span>> spans = ids -> ids.stream().map(citations::get).filter(Objects::nonNull)
			.map(c -> new NoticeAdoptedEvidenceSource.Span(c.id(), c.documentId(), c.page(), c.location(), c.quote())).toList();
		items.criteria().forEach(c -> { if (!c.citationIds().isEmpty()) byEntity.put(c.id(), spans.apply(c.citationIds())); });
		items.eligibilityRules().forEach(r -> { if (!r.citationIds().isEmpty()) byEntity.put(r.id(), spans.apply(r.citationIds())); });
		items.tasks().forEach(t -> byEntity.put(t.id(), spans.apply(t.citationIds())));
		return new NoticeAdoptedEvidenceSource.Snapshot(noticeVersionId, row.id(), 1, byEntity);
	}

	/**
	 * 8.2 조건 줄 정보(분류·조건 내용·원문 인용·쪽·파일 이름). 원문 추출 모드로 만든 분석의 규칙 ID는 BE2 상세 어댑터에 없으므로
	 * 분석이 고정한 추출 행에서 채운다. 인용은 이 서버가 원문 첨부에서 받은 공개 공고 문장이라 읽기 가능으로 둔다.
	 */
	public Map<UUID, AnalysisNoticeSource.Condition> conditions(NoticeExtractionRepository.Row row) {
		var items = row.items();
		Map<UUID, NoticeExtractionItems.Citation> citations = new HashMap<>();
		items.citations().forEach(c -> citations.put(c.id(), c));
		Map<UUID, AnalysisNoticeSource.Condition> out = new LinkedHashMap<>();
		for (var r : items.eligibilityRules()) {
			// FE 8.2는 근거를 객체 하나({quote, page})로 읽는다. 첫 인용을 주고 파일 이름·위치를 함께 싣는다
			Map<String, Object> evidence = null;
			for (UUID id : r.citationIds()) {
				var c = citations.get(id);
				if (c == null) continue;
				evidence = new LinkedHashMap<>();
				evidence.put("documentId", c.documentId());
				evidence.put("fileName", c.fileName());
				evidence.put("page", c.page());
				evidence.put("location", c.location());
				evidence.put("quote", c.quote());
				break;
			}
			out.put(r.id(), new AnalysisNoticeSource.Condition(r.category() == null ? r.kind() : r.category(), r.requirement(),
				evidence, referenceDateType(r), null, evidence != null));
		}
		return out;
	}

	private static String referenceDateType(NoticeExtractionItems.Rule rule) {
		if (rule.comparison() == null || !rule.comparison().path("referenceBasis").isString()) return null;
		return rule.comparison().path("referenceBasis").asString();
	}
}
