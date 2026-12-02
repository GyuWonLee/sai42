package a509.sai42.analysis.input;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import a509.sai42.analysis.input.NoticeFixedInputSource.EligibilityRule;
import a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput;
import a509.sai42.analysis.input.NoticeFixedInputSource.TaskWeight;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 고정 입력 → 전체 고정 봉투 {@code be3-fixed-input/v1}(§10, D1~D5 확정 11-11). 값을 만들기만 하고 형식 검사·해시는
 * {@link FixedInputEnvelope}가 한다. 교환 벡터 E1·E4(generate-vectors.mjs)와 같은 대응을 쓴다.
 * <ul>
 *   <li>과업 근거(D4): 대표 011 UUID + 그 과업의 013 DIRECT·EQUIVALENT가 가리키는 009 UUID({@link NoticeFixedInputSource.CoreTask#evidenceSpanIds()}).</li>
 *   <li>정형 한도(D2): {@code BE2_010}은 010 행의 {@code comparison}에서 만들고 {@code limitId = ruleId}. {@code BE3_EXTRACTION}은 호출자가 넘긴다.
 *       면허·지역(D3)도 원천 ID를 남기려고 넣는다(판정은 정형 제한에서만).</li>
 *   <li>자격 규칙 근거: 010 규칙 노드의 DIRECT·EQUIVALENT가 가리키는 009 UUID({@link NoticeFixedInputSource.EligibilityRule#evidenceSpanIds()}).</li>
 *   <li>기업 근거(D4): 확정 프로필의 BE1 056 행 UUID와 그 행의 해시 원문.</li>
 * </ul>
 * 시각·실행 식별자·원문 텍스트는 넣지 않는다. 소수는 D1 정규 문자열로 바꾼다.
 */
public final class FixedInputEnvelopeAssembler {

	public static final String SOURCE_BE2_010 = "BE2_010";
	public static final String SOURCE_BE3_EXTRACTION = "BE3_EXTRACTION";

	private static final JsonMapper JSON = new JsonMapper();

	public record Subject(UUID companyId, UUID opportunityId, String dataBasis) {
		public Subject { Objects.requireNonNull(companyId); Objects.requireNonNull(opportunityId); Objects.requireNonNull(dataBasis); }
	}

	/** 채택 묶음이 쓰는 결과 묶음(R) 하나. 봉인 해시·형식은 BE2 값 원문. */
	public record ResultSetSeal(UUID resultSetId, String sealSchemaVersion, String sealHash) {
		public ResultSetSeal { Objects.requireNonNull(resultSetId); }
	}

	/** 확정 프로필의 BE1 056 근거. */
	public record CompanyEvidence(UUID evidenceId, String contentHash) {
		public CompanyEvidence { Objects.requireNonNull(evidenceId); }
	}

	public record StructuredLimit(UUID limitId, String source, String kind, String operator, String unit, String value) {
		public StructuredLimit { Objects.requireNonNull(limitId); }
	}

	public record Catalog(String criteriaCatalogVersion, String reasonCodeVersion) {
	}

	private FixedInputEnvelopeAssembler() {
	}

	/** 봉투를 만들고 형식 검사까지 한다. @throws IllegalArgumentException 봉투를 만들 수 없는 입력(경로 포함) */
	public static ObjectNode envelope(Subject subject, FixedInput input, List<ResultSetSeal> resultSets, long profileVersion,
		List<CompanyEvidence> companyEvidence, List<StructuredLimit> extractionLimits, Catalog catalog) {
		ObjectNode root = JSON.createObjectNode();
		root.put("envelopeSchemaVersion", FixedInputEnvelope.SCHEMA_VERSION);
		ObjectNode s = root.putObject("subject");
		s.put("companyId", subject.companyId().toString());
		s.put("opportunityId", subject.opportunityId().toString());
		s.put("dataBasis", subject.dataBasis());
		ObjectNode notice = root.putObject("notice");
		notice.put("noticeVersionId", input.noticeVersionId().toString());
		notice.put("versionNo", input.revisionNo());

		ObjectNode adoption = root.putObject("adoption");
		adoption.put("bundleId", input.bundleId().toString());
		adoption.put("pointerSeq", input.pointerSeq());
		adoption.put("bundleContentHash", input.contentHash());
		ArrayNode sets = adoption.putArray("resultSets");
		for (ResultSetSeal r : sortedBy(resultSets, x -> x.resultSetId().toString())) {
			if (r.sealSchemaVersion() == null || r.sealHash() == null) {
				throw new IllegalArgumentException("$.adoption.resultSets: result set " + r.resultSetId() + " has no seal hash or seal schema version");
			}
			sets.addObject().put("resultSetId", r.resultSetId().toString()).put("sealSchemaVersion", r.sealSchemaVersion())
				.put("sealHash", r.sealHash());
		}

		ArrayNode tasks = root.putArray("tasks");
		for (var task : sortedBy(input.tasks(), t -> t.taskId().toString())) {
			ArrayNode ids = tasks.addObject().put("taskId", task.taskId().toString()).putArray("noticeEvidenceIds");
			task.evidenceSpanIds().forEach(id -> ids.add(id.toString()));
		}
		weights(root.putObject("weights"), input);

		ArrayNode rules = root.putArray("eligibilityRules");
		int ordinal = 0;
		for (EligibilityRule rule : input.eligibilityRules()) {
			ObjectNode r = rules.addObject();
			r.put("ruleId", rule.ruleId().toString());
			putUuid(r, "parentRuleId", rule.parentRuleId());
			r.put("ordinal", ordinal++);
			r.put("kind", rule.kind());
			r.put("logicalOperator", rule.logicalOperator());
			r.put("mandatory", rule.mandatory());
			ArrayNode ruleEvidence = r.putArray("noticeEvidenceIds");
			rule.evidenceSpanIds().forEach(id -> ruleEvidence.add(id.toString()));
		}
		ArrayNode criteria = root.putArray("evaluationCriteria");
		ordinal = 0;
		for (var c : input.criteria()) {
			ObjectNode n = criteria.addObject();
			n.put("criterionId", c.criterionId().toString());
			putUuid(n, "parentId", c.parentId());
			n.put("ordinal", ordinal++);
			n.put("maxScore", c.officialPoints() == null ? null : decimal(c.officialPoints()));
			n.put("method", c.scoringMethodText());
		}

		List<StructuredLimit> limits = new ArrayList<>(be2Limits(input.eligibilityRules()));
		if (extractionLimits != null) limits.addAll(extractionLimits);
		ArrayNode limitArray = root.putArray("structuredLimits");
		for (StructuredLimit l : sortedBy(limits, x -> x.limitId().toString())) {
			limitArray.addObject().put("limitId", l.limitId().toString()).put("source", l.source()).put("kind", l.kind())
				.put("operator", l.operator()).put("unit", l.unit()).put("value", l.value());
		}

		ObjectNode profile = root.putObject("profile");
		profile.put("profileVersion", profileVersion);
		ArrayNode evidence = profile.putArray("companyEvidence");
		for (CompanyEvidence e : sortedBy(companyEvidence, x -> x.evidenceId().toString())) {
			evidence.addObject().put("evidenceId", e.evidenceId().toString()).put("contentHash", e.contentHash());
		}
		root.putObject("catalog").put("criteriaCatalogVersion", catalog.criteriaCatalogVersion())
			.put("reasonCodeVersion", catalog.reasonCodeVersion());
		FixedInputEnvelope.validate(root);
		return root;
	}

	/**
	 * 010 비교 칸이 있는 규칙을 정형 한도({@code BE2_010}, {@code limitId = ruleId})로 옮긴다. 대상·연산자가 글자로 있는 행만 넣고,
	 * 값은 {@code requiredValue}가 숫자(또는 숫자 문자열)일 때만 D1 소수 문자열로 넣는다(객체·배열·글자는 null, 비교 원문은 R 봉인 해시가 덮는다).
	 */
	public static List<StructuredLimit> be2Limits(List<EligibilityRule> rules) {
		List<StructuredLimit> limits = new ArrayList<>();
		for (EligibilityRule rule : rules) {
			JsonNode c = rule.comparison();
			if (c == null) continue;
			String subject = text(c, "subject"), operator = text(c, "operator");
			if (subject == null || operator == null) continue;
			limits.add(new StructuredLimit(rule.ruleId(), SOURCE_BE2_010, subject, operator, text(c, "unit"), number(rule.requiredValue())));
		}
		return limits;
	}

	/** D1 정규 소수 문자열: 지수·선행 {@code +}·끝 0 없음, 정수면 소수점 없음, 0은 {@code "0"}. */
	public static String decimal(BigDecimal value) {
		BigDecimal stripped = value.stripTrailingZeros();
		if (stripped.signum() == 0) return "0";
		if (stripped.scale() < 0) stripped = stripped.setScale(0);
		return stripped.toPlainString();
	}

	/**
	 * 가중치. 모든 과업이 같은 방식({@code basis})·정책({@code weightVersion})이어야 하고 값이 있어야 한다(공식 비중 없음 확인 행은 봉투를 만들지 않는다).
	 * 과업이 없으면(증명된 빈 과업) 방식은 {@code EQUAL}, 정책은 S4 규칙 버전(없으면 {@code equal-weight/v1}) — 벡터 E4와 같다.
	 */
	private static void weights(ObjectNode node, FixedInput input) {
		List<TaskWeight> weights = input.weights();
		if (weights.isEmpty()) {
			String policy = input.ruleVersions() != null && input.ruleVersions().weights() != null ? input.ruleVersions().weights() : "equal-weight/v1";
			node.put("mode", "EQUAL").put("policy", policy).putObject("values");
			return;
		}
		String mode = weights.getFirst().basis(), policy = weights.getFirst().weightVersion();
		ObjectNode values = JSON.createObjectNode();
		for (TaskWeight w : sortedBy(weights, x -> x.taskId().toString())) {
			if (!Objects.equals(mode, w.basis()) || !Objects.equals(policy, w.weightVersion())) {
				throw new IllegalArgumentException("$.weights: tasks use different weight modes or policies");
			}
			if (w.weight() == null) throw new IllegalArgumentException("$.weights.values." + w.taskId() + ": weight is not set");
			values.put(w.taskId().toString(), decimal(w.weight()));
		}
		node.put("mode", mode).put("policy", policy).set("values", values);
	}

	private static String number(JsonNode value) {
		if (value == null || value.isNull()) return null;
		try {
			if (value.isIntegralNumber()) return decimal(new BigDecimal(value.bigIntegerValue()));
			if (value.isNumber()) return decimal(value.decimalValue());
			if (value.isString() && value.asString().matches("-?[0-9]+(\\.[0-9]+)?")) return decimal(new BigDecimal(value.asString()));
		} catch (NumberFormatException e) {
			return null;
		}
		return null;
	}

	private static String text(JsonNode node, String field) {
		JsonNode v = node.get(field);
		return v != null && v.isString() && !v.asString().isBlank() ? v.asString() : null;
	}

	private static void putUuid(ObjectNode node, String field, UUID value) {
		node.put(field, value == null ? null : value.toString());
	}

	private static <T> List<T> sortedBy(List<T> list, java.util.function.Function<T, String> key) {
		if (list == null) return List.of();
		List<T> copy = new ArrayList<>(list);
		copy.sort(Comparator.comparing(key));
		return copy;
	}
}
