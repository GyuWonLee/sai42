package a509.sai42.notice.classification;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.notice.attachment.NoticeAttachmentInventory;
import a509.sai42.notice.attachment.NoticeAttachmentInventory.SourceItem;
import tools.jackson.databind.json.JsonMapper;

/**
 * 공고 버전 하나를 {@link NoticeScopeClassifier}로 분류해 124 {@code opportunity_classifications}에 한 행 남긴다(NTC-002 v1).
 *
 * <ul>
 *   <li>입력: 그 버전의 공고명과, 봉인된 목록 항목 원문(041)이 남아 있으면 공공조달분류명(대·중·세). 원문이 없으면(보관 기한 지남 등)
 *       공고명만 쓰고 basis에 그 사실이 드러난다.</li>
 *   <li>신청 단위 버전(부모 버전이 있는 003)은 자기 원문 위치가 없으므로 부모 버전의 원문을 쓴다. 공고명은 단위 버전 것을 쓴다.</li>
 *   <li>이미 행이 있으면 그대로 둔다(v1은 버전당 한 번, 재분류·채택 이력은 별도 협의). 호출자 트랜잭션 안에서만(MANDATORY).</li>
 * </ul>
 */
@Component
public class NoticeClassificationWriter {

	static final String CANONICAL_PATH = "classification/TECH_SCOPE";
	private static final List<String> PROCUREMENT_FIELDS = List.of("pubPrcrmntLrgClsfcNm", "pubPrcrmntMidClsfcNm",
		"pubPrcrmntClsfcNm");

	private final NamedParameterJdbcTemplate jdbc;
	private final NoticeAttachmentInventory inventory;
	private final JsonMapper jsonMapper;

	public NoticeClassificationWriter(NamedParameterJdbcTemplate jdbc, NoticeAttachmentInventory inventory,
		JsonMapper jsonMapper) {
		this.jdbc = jdbc;
		this.inventory = inventory;
		this.jsonMapper = jsonMapper;
	}

	/** @return 새로 기록했으면 true, 이미 있었으면 false */
	@Transactional(propagation = Propagation.MANDATORY)
	public boolean classify(UUID revisionId) {
		List<Map<String, Object>> rows = jdbc.queryForList("""
			SELECT notice_title, parent_opportunity_revision_id FROM opportunity_revision WHERE id = :rev
			""", new MapSqlParameterSource("rev", revisionId));
		if (rows.isEmpty()) {
			throw new IllegalArgumentException("공고 버전이 없습니다: " + revisionId);
		}
		Boolean exists = jdbc.queryForObject(
			"SELECT EXISTS (SELECT 1 FROM opportunity_classifications WHERE opportunity_revision_id = :rev)",
			new MapSqlParameterSource("rev", revisionId), Boolean.class);
		if (Boolean.TRUE.equals(exists)) {
			return false;
		}
		String title = (String) rows.getFirst().get("notice_title");
		UUID parent = (UUID) rows.getFirst().get("parent_opportunity_revision_id");
		UUID sourceRevision = parent == null ? revisionId : parent;
		Optional<SourceItem> source = inventory.listItem(sourceRevision);
		Map<String, String> classes = new LinkedHashMap<>();
		source.ifPresent(s -> PROCUREMENT_FIELDS.forEach(field -> {
			if (s.item().get(field) instanceof String value && !value.isBlank()) {
				classes.put(field, value);
			}
		}));
		NoticeScopeClassifier.Result result = NoticeScopeClassifier.classify(title, classes);

		List<Map<String, Object>> codes = new ArrayList<>();
		for (NoticeScopeClassifier.Code code : result.codes()) {
			Map<String, Object> c = new LinkedHashMap<>();
			c.put("code", code.code());
			c.put("parentCode", code.parentCode());
			c.put("level", code.level().name());
			c.put("matched", code.matched());
			codes.add(c);
		}
		List<Map<String, Object>> basis = new ArrayList<>();
		if (result.usedFields().contains(NoticeScopeClassifier.TITLE_FIELD)) {
			basis.add(Map.of("type", "NOTICE_REVISION_FIELD", "opportunity_revision_id", revisionId.toString(),
				"field", NoticeScopeClassifier.TITLE_FIELD));
		}
		if (source.isPresent()) {
			for (String field : classes.keySet()) {
				basis.add(Map.of("type", "SOURCE_LIST_ITEM_FIELD", "api_call_id", source.get().apiCallId().toString(),
					"item_index", source.get().itemIndex(), "field", field));
			}
		} else {
			basis.add(Map.of("type", "SOURCE_LIST_ITEM_UNAVAILABLE", "opportunity_revision_id", sourceRevision.toString()));
		}
		int inserted = jdbc.update("""
			INSERT INTO opportunity_classifications (id, opportunity_revision_id, scope_status, business_field_codes_json,
			                                         classification_reason, basis_refs_json, model_version, rules_version,
			                                         canonical_path)
			VALUES (:id, :rev, :status, CAST(:codes AS jsonb), :reason, CAST(:basis AS jsonb), NULL, :rules, :path)
			ON CONFLICT (opportunity_revision_id) DO NOTHING
			""", new MapSqlParameterSource()
			.addValue("id", IdGenerator.newId()).addValue("rev", revisionId).addValue("status", result.status().name())
			.addValue("codes", jsonMapper.writeValueAsString(codes)).addValue("reason", result.reason())
			.addValue("basis", jsonMapper.writeValueAsString(basis))
			.addValue("rules", NoticeScopeClassifier.RULES_VERSION).addValue("path", CANONICAL_PATH));
		return inserted == 1;
	}
}
