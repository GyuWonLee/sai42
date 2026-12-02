package a509.sai42.notice.structuring;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.notice.outbox.NoticeOutboxWriter;
import a509.sai42.notice.version.NoticeCanonicalJson;
import tools.jackson.databind.json.JsonMapper;

/**
 * 공고 채택 구조 — DB-03 2부 M4(S1 입력 선정·S2 검토·S3 핵심 과업·S4 가중치·B 채택 묶음·H 이력·S0 현재 포인터).
 *
 * <ul>
 *   <li>스냅샷(S1~S4·B)은 만든 뒤 불변이고 같은 내용이면 재사용한다: 정규 JSON 본문의 SHA-256이 같은 행이 있고 본문도 같으면 그 id,
 *       해시만 같고 본문이 다르면 거절(초안 4.2). 번호는 버전 안에서 1부터(002 → 003 FOR UPDATE 아래 발급).</li>
 *   <li>해시 입력에 발급 id 자신·번호·시각은 넣지 않는다. 하위 스냅샷은 id와 content_hash를 함께 넣는다. B 해시에 pointerSeq는 없다.</li>
 *   <li>채택({@link #adopt}): 부모 002 → 부모 003 FOR UPDATE → S0 FOR UPDATE. 같은 묶음이면 변경 없음. 아니면 H 추가 + S0 갱신(+1),
 *       같은 TX에서 BE3 동기 보호 진입점({@link AdoptionChangeListener})을 READY 여부와 상관없이 부른다(B3·B4). 리스너가 실패하면
 *       포인터 변경까지 롤백. 채택 변경 139(M5)는 이 클래스 밖.</li>
 *   <li>R·S0는 ANNOUNCEMENT FINALIZED 003에만(B7).</li>
 * </ul>
 */
@Service
public class NoticeAdoptionService {

	public static final String SCHEMA_VERSION = "notice-adoption/v1";

	/** 기본 가중치 방식: 과업 키마다 같은 가중치 1. */
	public static final String WEIGHT_MODE_EQUAL = "EQUAL";

	/** 기본 가중치 정책 버전(AI·BE3 11-07 동의). */
	public static final String EQUAL_WEIGHT_POLICY = "equal-weight/v1";

	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper jsonMapper;
	private final ObjectProvider<AdoptionChangeListener> listeners;
	private final NoticeOutboxWriter outbox;

	public NoticeAdoptionService(NamedParameterJdbcTemplate jdbc, JsonMapper jsonMapper,
		ObjectProvider<AdoptionChangeListener> listeners, NoticeOutboxWriter outbox) {
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
		this.listeners = listeners;
		this.outbox = outbox;
	}

	// ---------------------------------------------------------------- S1

	@Transactional
	public UUID inputSelection(UUID revisionId, String policyVersion, Integer requiredDocumentCount, List<InputItem> items) {
		lockAnnouncement(revisionId);
		int undetermined = (int) items.stream().filter(i -> "UNDETERMINED".equals(i.requiredness())).count();
		Map<String, Object> content = body(revisionId);
		content.put("policyVersion", policyVersion);
		content.put("requiredDocumentCount", requiredDocumentCount);
		content.put("items", items);
		return createOrReuse("notice_input_selection", "selection_no", revisionId, content, (id, no, hash, json) -> {
			jdbc.update("""
				INSERT INTO notice_input_selection (id, opportunity_revision_id, selection_no, selection_policy_version,
				    required_document_count, undetermined_count, schema_version, content_hash, normalized_content)
				VALUES (:id, :rev, :no, :policy, :required, :undetermined, :schema, :hash, CAST(:json AS jsonb))
				""", new MapSqlParameterSource("id", id).addValue("rev", revisionId).addValue("no", no)
				.addValue("policy", policyVersion).addValue("required", requiredDocumentCount)
				.addValue("undetermined", undetermined).addValue("schema", SCHEMA_VERSION).addValue("hash", hash)
				.addValue("json", json));
			for (InputItem item : items) {
				jdbc.update("""
					INSERT INTO notice_input_selection_item (input_selection_id, input_key, input_kind, content_fingerprint,
					    requiredness, expected_areas_json, reason, evidence_refs_json)
					VALUES (:id, :key, :kind, :fp, :req, CAST(:areas AS jsonb), :reason, CAST(:refs AS jsonb))
					""", new MapSqlParameterSource("id", id).addValue("key", item.inputKey()).addValue("kind", item.inputKind())
					.addValue("fp", item.contentFingerprint()).addValue("req", item.requiredness())
					.addValue("areas", write(item.expectedAreas())).addValue("reason", item.reason())
					.addValue("refs", item.evidenceRefs() == null ? null : write(item.evidenceRefs())));
			}
		});
	}

	// ---------------------------------------------------------------- S2

	@Transactional
	public UUID reviewSnapshot(UUID revisionId, UUID inputSelectionId, String aggregationPolicyVersion,
		boolean eligibilityAreaComplete, Integer mandatoryRootRuleCount, List<InputAdoption> inputs, List<Proof> proofs,
		Map<String, Object> unresolved) {
		lockAnnouncement(revisionId);
		Map<String, Object> content = body(revisionId);
		content.put("inputSelection", ref("notice_input_selection", inputSelectionId));
		content.put("aggregationPolicyVersion", aggregationPolicyVersion);
		content.put("eligibilityAreaComplete", eligibilityAreaComplete);
		content.put("mandatoryRootRuleCount", mandatoryRootRuleCount);
		content.put("inputs", inputs);
		content.put("proofs", proofs);
		content.put("unresolved", unresolved == null ? Map.of() : unresolved);
		return createOrReuse("notice_review_snapshot", "review_no", revisionId, content, (id, no, hash, json) -> {
			jdbc.update("""
				INSERT INTO notice_review_snapshot (id, opportunity_revision_id, review_no, input_selection_id,
				    aggregation_policy_version, eligibility_area_complete, mandatory_root_rule_count, schema_version,
				    content_hash, normalized_content)
				VALUES (:id, :rev, :no, :sel, :policy, :complete, :rules, :schema, :hash, CAST(:json AS jsonb))
				""", new MapSqlParameterSource("id", id).addValue("rev", revisionId).addValue("no", no)
				.addValue("sel", inputSelectionId).addValue("policy", aggregationPolicyVersion)
				.addValue("complete", eligibilityAreaComplete).addValue("rules", mandatoryRootRuleCount)
				.addValue("schema", SCHEMA_VERSION).addValue("hash", hash).addValue("json", json));
			for (InputAdoption input : inputs) {
				jdbc.update("""
					INSERT INTO notice_review_input_adoption (review_snapshot_id, input_selection_id, input_key, result_set_id)
					VALUES (:id, :sel, :key, :set)
					""", new MapSqlParameterSource("id", id).addValue("sel", inputSelectionId)
					.addValue("key", input.inputKey()).addValue("set", input.resultSetId()));
				for (String area : input.areas()) {
					jdbc.update("""
						INSERT INTO notice_review_area_adoption (review_snapshot_id, input_key, area, result_set_id)
						VALUES (:id, :key, :area, :set)
						""", new MapSqlParameterSource("id", id).addValue("key", input.inputKey()).addValue("area", area)
						.addValue("set", input.resultSetId()));
				}
			}
			for (Proof proof : proofs) {
				jdbc.update("""
					INSERT INTO notice_review_proof (review_snapshot_id, proof_kind, proof_status, proof_json)
					VALUES (:id, :kind, :status, CAST(:json AS jsonb))
					""", new MapSqlParameterSource("id", id).addValue("kind", proof.kind()).addValue("status", proof.status())
					.addValue("json", write(proof.detail())));
			}
		});
	}

	// ---------------------------------------------------------------- S3

	@Transactional
	public UUID coreTaskSelection(UUID revisionId, UUID reviewSnapshotId, String policyVersion, List<TaskItem> items,
		int unresolvedCount, Map<String, Object> completionProof) {
		lockAnnouncement(revisionId);
		int coreTasks = (int) items.stream().filter(i -> i.coreTaskKey() != null).count();
		Map<String, Object> content = body(revisionId);
		content.put("reviewSnapshot", ref("notice_review_snapshot", reviewSnapshotId));
		content.put("policyVersion", policyVersion);
		content.put("items", items);
		content.put("unresolvedCount", unresolvedCount);
		content.put("completionProof", completionProof);
		return createOrReuse("notice_core_task_selection", "selection_no", revisionId, content, (id, no, hash, json) -> {
			jdbc.update("""
				INSERT INTO notice_core_task_selection (id, opportunity_revision_id, selection_no, review_snapshot_id,
				    task_selection_policy_version, core_task_count, unresolved_count, completion_proof_json, schema_version,
				    content_hash, normalized_content)
				VALUES (:id, :rev, :no, :review, :policy, :count, :unresolved, CAST(:proof AS jsonb), :schema, :hash,
				        CAST(:json AS jsonb))
				""", new MapSqlParameterSource("id", id).addValue("rev", revisionId).addValue("no", no)
				.addValue("review", reviewSnapshotId).addValue("policy", policyVersion).addValue("count", coreTasks)
				.addValue("unresolved", unresolvedCount)
				.addValue("proof", completionProof == null ? null : write(completionProof)).addValue("schema", SCHEMA_VERSION)
				.addValue("hash", hash).addValue("json", json));
			for (TaskItem item : items) {
				jdbc.update("""
					INSERT INTO notice_core_task_selection_item (task_selection_id, requirement_id, result_set_id, disposition,
					    core_task_key, merged_into_key, reason, evidence_refs_json)
					VALUES (:id, :req, :set, :disposition, :key, :merged, :reason, CAST(:refs AS jsonb))
					""", new MapSqlParameterSource("id", id).addValue("req", item.requirementId())
					.addValue("set", item.resultSetId()).addValue("disposition", item.disposition())
					.addValue("key", item.coreTaskKey()).addValue("merged", item.mergedIntoKey())
					.addValue("reason", item.reason()).addValue("refs", write(item.evidenceRefs())));
			}
		});
	}

	// ---------------------------------------------------------------- S4

	@Transactional
	public UUID weightPackage(UUID revisionId, UUID taskSelectionId, String weightMode, String policyVersion,
		List<WeightItem> items) {
		lockAnnouncement(revisionId);
		Map<String, Object> content = body(revisionId);
		content.put("taskSelection", ref("notice_core_task_selection", taskSelectionId));
		content.put("weightMode", weightMode);
		content.put("policyVersion", policyVersion);
		content.put("items", items);
		return createOrReuse("notice_weight_package", "package_no", revisionId, content, (id, no, hash, json) -> {
			jdbc.update("""
				INSERT INTO notice_weight_package (id, opportunity_revision_id, package_no, task_selection_id, weight_mode,
				    weight_policy_version, schema_version, content_hash, normalized_content)
				VALUES (:id, :rev, :no, :task, :mode, :policy, :schema, :hash, CAST(:json AS jsonb))
				""", new MapSqlParameterSource("id", id).addValue("rev", revisionId).addValue("no", no)
				.addValue("task", taskSelectionId).addValue("mode", weightMode).addValue("policy", policyVersion)
				.addValue("schema", SCHEMA_VERSION).addValue("hash", hash).addValue("json", json));
			for (WeightItem item : items) {
				jdbc.update("""
					INSERT INTO notice_weight_package_item (weight_package_id, task_selection_id, core_task_key, weight_text,
					    weight, source_value, source_unit, source_refs_json)
					VALUES (:id, :task, :key, :text, CAST(:text AS numeric), :value, :unit, CAST(:refs AS jsonb))
					""", new MapSqlParameterSource("id", id).addValue("task", taskSelectionId)
					.addValue("key", item.coreTaskKey()).addValue("text", item.weightText())
					.addValue("value", item.sourceValue()).addValue("unit", item.sourceUnit())
					.addValue("refs", write(item.sourceRefs())));
			}
		});
	}

	/**
	 * 기본 균등 가중치 묶음(11-07 합의: 과업 키마다 1, {@value #WEIGHT_MODE_EQUAL}·{@value #EQUAL_WEIGHT_POLICY}).
	 * S3에서 채택한 과업 키(core_task_key가 있는 항목)마다 {@code weight_text="1"}, 원문 배점·근거는 비운다(배점은 별도 보관).
	 * 같은 S3면 같은 내용이라 재사용하고, 키 집합이 다른 S3면 새 package_no. 채택 과업 키가 없으면 묶음을 만들지 않는다(가중치 미준비 유지).
	 * 가중치를 바꿀 때는 이 메서드가 아니라 {@link #weightPackage}로 새 묶음을 만들어 채택한다.
	 */
	@Transactional
	public Optional<UUID> equalWeightPackage(UUID revisionId, UUID taskSelectionId) {
		UUID owner = jdbc.query("SELECT opportunity_revision_id FROM notice_core_task_selection WHERE id = :id",
			new MapSqlParameterSource("id", taskSelectionId), rs -> rs.next() ? rs.getObject(1, UUID.class) : null);
		if (owner == null) {
			throw new IllegalArgumentException("핵심 과업 선택이 없습니다: " + taskSelectionId);
		}
		if (!owner.equals(revisionId)) {
			throw new IllegalArgumentException("다른 버전의 핵심 과업 선택입니다: " + taskSelectionId);
		}
		List<String> keys = jdbc.queryForList("""
			SELECT core_task_key FROM notice_core_task_selection_item
			WHERE task_selection_id = :id AND core_task_key IS NOT NULL
			""", new MapSqlParameterSource("id", taskSelectionId), String.class).stream().distinct().sorted().toList();
		if (keys.isEmpty()) {
			return Optional.empty();
		}
		List<WeightItem> items = keys.stream().map(k -> new WeightItem(k, "1", null, null, List.of())).toList();
		return Optional.of(weightPackage(revisionId, taskSelectionId, WEIGHT_MODE_EQUAL, EQUAL_WEIGHT_POLICY, items));
	}

	// ---------------------------------------------------------------- B

	@Transactional
	public UUID bundle(UUID revisionId, UUID reviewSnapshotId, UUID taskSelectionId, UUID weightPackageId,
		String taskReadiness) {
		lockAnnouncement(revisionId);
		Map<String, Object> content = body(revisionId);
		content.put("taskReadiness", taskReadiness);
		content.put("reviewSnapshot", ref("notice_review_snapshot", reviewSnapshotId));
		content.put("taskSelection", taskSelectionId == null ? null : ref("notice_core_task_selection", taskSelectionId));
		content.put("weightPackage", weightPackageId == null ? null : ref("notice_weight_package", weightPackageId));
		return createOrReuse("notice_adoption_bundle", null, revisionId, content, (id, no, hash, json) ->
			jdbc.update("""
				INSERT INTO notice_adoption_bundle (id, opportunity_revision_id, review_snapshot_id, task_selection_id,
				    weight_package_id, task_readiness, schema_version, content_hash, normalized_content)
				VALUES (:id, :rev, :review, :task, :weight, :readiness, :schema, :hash, CAST(:json AS jsonb))
				""", new MapSqlParameterSource("id", id).addValue("rev", revisionId).addValue("review", reviewSnapshotId)
				.addValue("task", taskSelectionId).addValue("weight", weightPackageId).addValue("readiness", taskReadiness)
				.addValue("schema", SCHEMA_VERSION).addValue("hash", hash).addValue("json", json)));
	}

	// ---------------------------------------------------------------- 채택(S0·H)

	/**
	 * 묶음 채택. 같은 묶음이 이미 현재면 변경 없음(이벤트 없음). 묶음이 다른 버전 것이거나 버전이 공고 확정 버전이 아니면 거절.
	 * 호출자 트랜잭션이 있으면 거기에 참여한다(BE3 진입점·139와 같은 TX).
	 */
	@Transactional(propagation = Propagation.REQUIRED)
	public Adoption adopt(UUID revisionId, UUID bundleId, String actorType, String actorRef, String reasonCode,
		Instant adoptedAt) {
		lockAnnouncement(revisionId);
		Integer owned = jdbc.queryForObject("""
			SELECT count(*) FROM notice_adoption_bundle WHERE id = :bundle AND opportunity_revision_id = :rev
			""", new MapSqlParameterSource("bundle", bundleId).addValue("rev", revisionId), Integer.class);
		if (owned == null || owned != 1) {
			throw new IllegalArgumentException("이 공고 버전의 채택 묶음이 아닙니다: " + bundleId);
		}
		List<Map<String, Object>> current = jdbc.queryForList("""
			SELECT adoption_bundle_id, pointer_seq FROM notice_adoption_pointer WHERE opportunity_revision_id = :rev FOR UPDATE
			""", new MapSqlParameterSource("rev", revisionId));
		UUID previous = current.isEmpty() ? null : (UUID) current.getFirst().get("adoption_bundle_id");
		long previousSeq = current.isEmpty() ? 0 : ((Number) current.getFirst().get("pointer_seq")).longValue();
		if (bundleId.equals(previous)) {
			return new Adoption(revisionId, bundleId, previousSeq, previous, false);
		}
		long seq = previousSeq + 1;
		jdbc.update("""
			INSERT INTO notice_adoption_pointer_history (opportunity_revision_id, pointer_seq, adoption_bundle_id,
			    previous_adoption_bundle_id, adopted_at, actor_type, actor_ref, reason_code)
			VALUES (:rev, :seq, :bundle, :previous, :at, :actorType, :actorRef, :reason)
			""", new MapSqlParameterSource("rev", revisionId).addValue("seq", seq).addValue("bundle", bundleId)
			.addValue("previous", previous).addValue("at", Timestamp.from(adoptedAt)).addValue("actorType", actorType)
			.addValue("actorRef", actorRef).addValue("reason", reasonCode));
		MapSqlParameterSource p = new MapSqlParameterSource("rev", revisionId).addValue("seq", seq)
			.addValue("bundle", bundleId).addValue("at", Timestamp.from(adoptedAt));
		if (previous == null) {
			jdbc.update("""
				INSERT INTO notice_adoption_pointer (opportunity_revision_id, adoption_bundle_id, pointer_seq, updated_at)
				VALUES (:rev, :bundle, :seq, :at)
				""", p);
		} else {
			jdbc.update("""
				UPDATE notice_adoption_pointer SET adoption_bundle_id = :bundle, pointer_seq = :seq, updated_at = :at
				WHERE opportunity_revision_id = :rev
				""", p);
		}
		Adoption adoption = new Adoption(revisionId, bundleId, seq, previous, true);
		// BE3 동기 보호(B3·B4): READY 여부와 상관없이 같은 TX. 실패하면 포인터 변경까지 롤백
		listeners.orderedStream().forEach(listener -> listener.adoptionChanged(adoption, adoptedAt));
		// 채택 변경 이벤트(B4): 부모 공고가 READY일 때만 단위 버전마다 두 basis 행. READY가 아니면 다음 READY가 그때 묶음을 전달
		String overall = jdbc.queryForObject("SELECT overall_status FROM opportunity_revision WHERE id = :rev",
			new MapSqlParameterSource("rev", revisionId), String.class);
		if ("READY".equals(overall)) {
			for (Map<String, Object> unit : jdbc.queryForList("""
				SELECT id, opportunity_id, revision_no FROM opportunity_revision
				WHERE parent_opportunity_revision_id = :rev AND revision_status = 'FINALIZED' ORDER BY opportunity_id
				""", new MapSqlParameterSource("rev", revisionId))) {
				outbox.recordAnalysisInputChanged(new NoticeOutboxWriter.AnalysisInputChanged(
					(UUID) unit.get("opportunity_id"), (UUID) unit.get("id"), ((Number) unit.get("revision_no")).longValue(),
					seq, adoptedAt));
			}
		}
		return adoption;
	}

	/** 현재 채택(S0). 없으면 빈 값. */
	@Transactional(readOnly = true)
	public Optional<Current> current(UUID revisionId) {
		return jdbc.query("""
			SELECT p.adoption_bundle_id, p.pointer_seq, b.content_hash, b.task_readiness
			FROM notice_adoption_pointer p
			JOIN notice_adoption_bundle b ON b.id = p.adoption_bundle_id
			WHERE p.opportunity_revision_id = :rev
			""", new MapSqlParameterSource("rev", revisionId), (rs, n) -> new Current(revisionId,
			rs.getObject("adoption_bundle_id", UUID.class), rs.getLong("pointer_seq"), rs.getString("content_hash"),
			rs.getString("task_readiness"))).stream().findFirst();
	}

	/** BE3 SQL 최종화 검증과 같은 함수({@code fn_be2_check_current_adoption}). MATCHES·POINTER_ADVANCED·MISMATCH·NO_ADOPTION. */
	@Transactional(readOnly = true)
	public String checkCurrent(UUID revisionId, long pointerSeq, UUID bundleId, String bundleContentHash) {
		return jdbc.queryForObject("SELECT fn_be2_check_current_adoption(:rev, :seq, :bundle, :hash)",
			new MapSqlParameterSource("rev", revisionId).addValue("seq", pointerSeq).addValue("bundle", bundleId)
				.addValue("hash", bundleContentHash), String.class);
	}

	// ---------------------------------------------------------------- 내부

	/** 부모 002 → 003 FOR UPDATE. ANNOUNCEMENT FINALIZED만(B7). */
	private void lockAnnouncement(UUID revisionId) {
		List<Map<String, Object>> rows = jdbc.queryForList("""
			SELECT r.opportunity_id, o.unit_type FROM opportunity_revision r JOIN opportunity o ON o.id = r.opportunity_id
			WHERE r.id = :rev
			""", new MapSqlParameterSource("rev", revisionId));
		if (rows.isEmpty()) {
			throw new IllegalArgumentException("공고 버전이 없습니다: " + revisionId);
		}
		jdbc.queryForList("SELECT id FROM opportunity WHERE id = :id FOR UPDATE",
			new MapSqlParameterSource("id", rows.getFirst().get("opportunity_id")), UUID.class);
		String status = jdbc.queryForObject("SELECT revision_status FROM opportunity_revision WHERE id = :rev FOR UPDATE",
			new MapSqlParameterSource("rev", revisionId), String.class);
		if (!"ANNOUNCEMENT".equals(rows.getFirst().get("unit_type")) || !"FINALIZED".equals(status)) {
			throw new IllegalStateException("채택은 공고(ANNOUNCEMENT)의 확정 버전에만 합니다: " + revisionId);
		}
	}

	private Map<String, Object> body(UUID revisionId) {
		Map<String, Object> content = new LinkedHashMap<>();
		content.put("schemaVersion", SCHEMA_VERSION);
		content.put("opportunityRevisionId", revisionId.toString());
		return content;
	}

	/** 하위 스냅샷 참조: id와 content_hash를 함께(초안 4.2). */
	private Map<String, Object> ref(String table, UUID id) {
		String hash = jdbc.queryForObject("SELECT content_hash FROM " + table + " WHERE id = :id",
			new MapSqlParameterSource("id", id), String.class);
		Map<String, Object> ref = new LinkedHashMap<>();
		ref.put("id", id.toString());
		ref.put("contentHash", hash);
		return ref;
	}

	private UUID createOrReuse(String table, String noColumn, UUID revisionId, Map<String, Object> content, Insert insert) {
		Object normalized = jsonMapper.readValue(jsonMapper.writeValueAsString(content), Object.class);
		String hash = NoticeCanonicalJson.sha256Hex(normalized);
		String json = new String(NoticeCanonicalJson.serialize(normalized), java.nio.charset.StandardCharsets.UTF_8);
		List<Map<String, Object>> existing = jdbc.queryForList("SELECT id, normalized_content::text AS body FROM " + table
			+ " WHERE opportunity_revision_id = :rev AND content_hash = :hash",
			new MapSqlParameterSource("rev", revisionId).addValue("hash", hash));
		if (!existing.isEmpty()) {
			Object stored = jsonMapper.readValue((String) existing.getFirst().get("body"), Object.class);
			if (!Objects.equals(stored, normalized)) {
				throw new IllegalStateException(table + " 같은 해시에 다른 본문이 있습니다(정합성 경고): " + hash);
			}
			return (UUID) existing.getFirst().get("id");
		}
		Long no = null;
		if (noColumn != null) {
			no = jdbc.queryForObject("SELECT COALESCE(max(" + noColumn + "), 0) + 1 FROM " + table
				+ " WHERE opportunity_revision_id = :rev", new MapSqlParameterSource("rev", revisionId), Long.class);
		}
		UUID id = IdGenerator.newId();
		insert.run(id, no, hash, json);
		return id;
	}

	private String write(Object value) {
		return jsonMapper.writeValueAsString(value);
	}

	@FunctionalInterface
	private interface Insert {
		void run(UUID id, Long no, String hash, String json);
	}

	/** BE3 동기 보호 진입점(B3). 채택 TX 안에서 불린다. 예외를 던지면 채택 전체가 롤백된다. */
	public interface AdoptionChangeListener {
		void adoptionChanged(Adoption adoption, Instant occurredAt);
	}

	/**
	 * @param changed 이번에 포인터가 바뀌었는지(같은 묶음 재채택이면 false)
	 */
	public record Adoption(UUID revisionId, UUID bundleId, long pointerSeq, UUID previousBundleId, boolean changed) {
	}

	public record Current(UUID revisionId, UUID bundleId, long pointerSeq, String bundleContentHash,
						  String taskReadiness) {
	}

	/** @param requiredness REQUIRED / OPTIONAL / NOT_APPLICABLE / UNDETERMINED(후보) */
	public record InputItem(String inputKey, String inputKind, String contentFingerprint, String requiredness,
							List<String> expectedAreas, String reason, List<Map<String, Object>> evidenceRefs) {
	}

	/** S2i·S2a: 입력 하나를 R 하나로, 그 R의 영역들 */
	public record InputAdoption(String inputKey, UUID resultSetId, List<String> areas) {
	}

	public record Proof(String kind, String status, Map<String, Object> detail) {
	}

	/** @param disposition ADOPTED / EXCLUDED / MERGED(후보). 채택이면 coreTaskKey 필수 */
	public record TaskItem(UUID requirementId, UUID resultSetId, String disposition, String coreTaskKey,
						   String mergedIntoKey, String reason, List<Map<String, Object>> evidenceRefs) {
	}

	/** @param weightText 정규 10진 문자열(끝 0 없음, 지수 없음) */
	public record WeightItem(String coreTaskKey, String weightText, String sourceValue, String sourceUnit,
							 List<Map<String, Object>> sourceRefs) {
	}
}
