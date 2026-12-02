package a509.sai42.analysis.worker;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

import a509.sai42.analysis.llm.api.ClassificationInput;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 기준 카탈로그 공급자: {@code analysis-rules/{version}.json}(예: {@code criteria-catalog-v1.json}). 파일의 {@code version}이 요청 버전과 같아야 한다.
 * v1은 빈 카탈로그(AI 확인 11-12). 카탈로그를 바꾸면 파일·버전을 새로 만들고 실행 구성의 카탈로그 버전을 올린다(같은 버전 내용 변경 금지).
 */
public final class ClasspathCriteriaCatalog implements OperationalApprovedAssembler.CatalogSource {

	private static final Pattern VERSION = Pattern.compile("[a-z0-9][a-z0-9.-]{0,63}");
	private final JsonMapper json = new JsonMapper();

	@Override
	public List<ClassificationInput.CatalogCriterion> catalog(String version) {
		Objects.requireNonNull(version);
		if (!VERSION.matcher(version).matches()) throw new IllegalArgumentException("Invalid criteria catalog version: " + version);
		try (InputStream in = ClasspathCriteriaCatalog.class.getResourceAsStream("/analysis-rules/" + version + ".json")) {
			if (in == null) throw new IllegalStateException("Criteria catalog not found: " + version);
			JsonNode root = json.readTree(in);
			if (!version.equals(root.path("version").asString(null))) throw new IllegalStateException("Criteria catalog version mismatch: " + version);
			List<ClassificationInput.CatalogCriterion> criteria = new ArrayList<>();
			for (JsonNode c : root.path("criteria")) {
				List<String> exclusions = new ArrayList<>();
				c.path("exclusionRules").forEach(e -> exclusions.add(e.asString()));
				criteria.add(new ClassificationInput.CatalogCriterion(c.path("code").asString(null), c.path("definition").asString(null),
					c.path("allowedUse").asString(null), exclusions));
			}
			return List.copyOf(criteria);
		} catch (IOException e) {
			throw new IllegalStateException("Criteria catalog unreadable: " + version, e);
		}
	}
}
