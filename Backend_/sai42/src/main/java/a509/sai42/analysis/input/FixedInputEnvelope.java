package a509.sai42.analysis.input;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import tools.jackson.databind.JsonNode;

/**
 * BE3 전체 고정 봉투 {@code be3-fixed-input/v1}(§10 초안, 2026-11-09)의 형식 검사와 입력 해시.
 * <p>필수 키 누락·추가 키를 거절하고, 선택 값은 키를 둔 {@code null}만 허용한다. 소수는 지수 없는 정규 문자열, 정수는 0 이상,
 * 집합 배열은 정렬 키 오름차순·중복 금지, 순서 배열은 {@code ordinal} 0부터 연속이다. 시각·실행 식별자·원문 텍스트는 키가 없으므로 넣을 수 없다.
 * <p>해시는 {@link JcsCanonicalizer} 정규형의 SHA-256 소문자 hex다.
 */
public final class FixedInputEnvelope {

	public static final String SCHEMA_VERSION = "be3-fixed-input/v1";

	private static final Pattern UUID_TEXT = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
	private static final Pattern DECIMAL = Pattern.compile("-?(0|[1-9][0-9]*)(\\.[0-9]*[1-9])?");

	@FunctionalInterface
	private interface Spec {
		void check(String path, JsonNode node);
	}

	private static final Spec SCHEMA = buildSchema();

	private FixedInputEnvelope() {
	}

	/** @throws IllegalArgumentException 형식 위반(경로 포함) */
	public static void validate(JsonNode envelope) {
		SCHEMA.check("$", envelope);
		Set<String> tasks = new HashSet<>();
		for (JsonNode task : envelope.get("tasks")) tasks.add(task.get("taskId").asString());
		Set<String> weighted = new HashSet<>();
		for (var entry : envelope.get("weights").get("values").properties()) weighted.add(entry.getKey());
		if (!tasks.equals(weighted)) fail("$.weights.values", "keys must equal the task set");
	}

	/** 형식 검사 뒤 입력 해시(소문자 hex 64). */
	public static String inputHash(JsonNode envelope) {
		validate(envelope);
		return JcsCanonicalizer.sha256(envelope);
	}

	private static Spec buildSchema() {
		Spec uuid = (p, n) -> { if (n == null || !n.isString() || !UUID_TEXT.matcher(n.asString()).matches()) fail(p, "lower-case UUID required"); };
		Spec text = (p, n) -> { if (n == null || !n.isString() || n.asString().isEmpty()) fail(p, "non-empty string required"); };
		Spec bool = (p, n) -> { if (n == null || !n.isBoolean()) fail(p, "boolean required"); };
		Spec decimal = (p, n) -> {
			if (n == null || !n.isString() || !DECIMAL.matcher(n.asString()).matches() || "-0".equals(n.asString())) fail(p, "canonical decimal string required");
		};
		Spec natural = integer(0);
		Spec positive = integer(1);
		Spec uuidSet = (p, n) -> {
			if (n == null || !n.isArray()) fail(p, "array required");
			String previous = null;
			int i = 0;
			for (JsonNode e : n) {
				uuid.check(p + "[" + i++ + "]", e);
				if (previous != null && previous.compareTo(e.asString()) >= 0) fail(p, "set must be strictly ascending");
				previous = e.asString();
			}
		};
		Spec resultSet = object(fields("resultSetId", uuid, "sealSchemaVersion", text, "sealHash", text));
		Spec task = object(fields("taskId", uuid, "noticeEvidenceIds", uuidSet));
		Spec rule = object(fields("ruleId", uuid, "parentRuleId", nullable(uuid), "ordinal", natural, "kind", text,
			"logicalOperator", nullable(text), "mandatory", bool, "noticeEvidenceIds", uuidSet));
		Spec criterion = object(fields("criterionId", uuid, "parentId", nullable(uuid), "ordinal", natural,
			"maxScore", nullable(decimal), "method", nullable(text)));
		Spec limit = object(fields("limitId", uuid, "source", text, "kind", text, "operator", text, "unit", nullable(text),
			"value", nullable(decimal)));
		Spec companyEvidence = object(fields("evidenceId", uuid, "contentHash", text));
		Spec weightValues = (p, n) -> {
			if (n == null || !n.isObject()) fail(p, "object required");
			for (var entry : n.properties()) {
				uuid.check(p + ".<key>", tools.jackson.databind.node.StringNode.valueOf(entry.getKey()));
				decimal.check(p + "." + entry.getKey(), entry.getValue());
			}
		};
		Spec version = (p, n) -> { if (n == null || !n.isString() || !SCHEMA_VERSION.equals(n.asString())) fail(p, SCHEMA_VERSION + " required"); };
		return object(fields(
			"envelopeSchemaVersion", version,
			"subject", object(fields("companyId", uuid, "opportunityId", uuid, "dataBasis", text)),
			"notice", object(fields("noticeVersionId", uuid, "versionNo", positive)),
			"adoption", object(fields("bundleId", uuid, "pointerSeq", positive, "bundleContentHash", text,
				"resultSets", set(resultSet, "resultSetId"))),
			"tasks", set(task, "taskId"),
			"weights", object(fields("mode", text, "policy", text, "values", weightValues)),
			"eligibilityRules", ordered(rule),
			"evaluationCriteria", ordered(criterion),
			"structuredLimits", set(limit, "limitId"),
			"profile", object(fields("profileVersion", positive, "companyEvidence", set(companyEvidence, "evidenceId"))),
			"catalog", object(fields("criteriaCatalogVersion", text, "reasonCodeVersion", text))));
	}

	private static Map<String, Spec> fields(Object... pairs) {
		Map<String, Spec> map = new LinkedHashMap<>();
		for (int i = 0; i < pairs.length; i += 2) map.put((String) pairs[i], (Spec) pairs[i + 1]);
		return map;
	}

	private static Spec object(Map<String, Spec> fields) {
		return (p, n) -> {
			if (n == null || !n.isObject()) fail(p, "object required");
			Set<String> keys = new TreeSet<>();
			for (var entry : n.properties()) keys.add(entry.getKey());
			if (!keys.equals(new TreeSet<>(fields.keySet()))) fail(p, "keys must be exactly " + new TreeSet<>(fields.keySet()) + " but were " + keys);
			fields.forEach((key, spec) -> spec.check(p + "." + key, n.get(key)));
		};
	}

	private static Spec nullable(Spec spec) {
		return (p, n) -> { if (n == null) fail(p, "key required (use null)"); if (!n.isNull()) spec.check(p, n); };
	}

	private static Spec integer(long min) {
		return (p, n) -> {
			if (n == null || !n.isIntegralNumber()) fail(p, "integer required");
			if (n.bigIntegerValue().compareTo(java.math.BigInteger.valueOf(min)) < 0
				|| n.bigIntegerValue().compareTo(JcsCanonicalizer.MAX_SAFE) > 0) fail(p, "integer out of range");
		};
	}

	private static Spec set(Spec element, String key) {
		return (p, n) -> {
			if (n == null || !n.isArray()) fail(p, "array required");
			String previous = null;
			int i = 0;
			for (JsonNode e : n) {
				String path = p + "[" + i++ + "]";
				element.check(path, e);
				String current = e.get(key).asString();
				if (previous != null && previous.compareTo(current) >= 0) fail(p, "set must be strictly ascending by " + key);
				previous = current;
			}
		};
	}

	private static Spec ordered(Spec element) {
		return (p, n) -> {
			if (n == null || !n.isArray()) fail(p, "array required");
			int i = 0;
			for (JsonNode e : n) {
				String path = p + "[" + i + "]";
				element.check(path, e);
				if (e.get("ordinal").longValue() != i) fail(path + ".ordinal", "ordinal must be " + i);
				i++;
			}
		};
	}

	private static void fail(String path, String message) {
		throw new IllegalArgumentException(path + ": " + message);
	}
}
