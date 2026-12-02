package a509.sai42.notice.structuring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.notice.structuring.NoticeAdoptionService.Adoption;
import a509.sai42.notice.structuring.NoticeAdoptionService.AdoptionChangeListener;
import a509.sai42.notice.structuring.NoticeAdoptionService.InputAdoption;
import a509.sai42.notice.structuring.NoticeAdoptionService.InputItem;
import a509.sai42.notice.structuring.NoticeAdoptionService.Proof;
import a509.sai42.notice.structuring.NoticeAdoptionService.TaskItem;
import a509.sai42.notice.structuring.NoticeAdoptionService.WeightItem;
import a509.sai42.notice.structuring.NoticeResultSetStore.Area;
import a509.sai42.notice.structuring.NoticeResultSetStore.Input;
import a509.sai42.notice.structuring.NoticeResultSetStore.Outcome;
import a509.sai42.notice.structuring.NoticeResultSetStore.Requirement;
import a509.sai42.notice.structuring.NoticeResultSetStore.SetSpec;
import a509.sai42.support.IntegrationTest;

/** DB-03 2부 M4: S1~S4·B 재사용, 채택 포인터 규칙, 불변 보호, BE3 검증 함수, 동기 보호 진입점 롤백. */
@IntegrationTest
@Import(NoticeAdoptionServiceTest.Listener.class)
class NoticeAdoptionServiceTest {

	private static final Instant T = Instant.parse("2026-11-07T02:00:00Z");

	@Autowired
	NoticeAdoptionService adoption;

	@Autowired
	NoticeResultSetStore store;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	a509.sai42.notice.review.NoticeAdoptionReader adoptionReader;

	static final AtomicReference<RuntimeException> failNext = new AtomicReference<>();

	static final List<Adoption> heard = new java.util.concurrent.CopyOnWriteArrayList<>();

	@AfterEach
	void reset() {
		failNext.set(null);
		heard.clear();
	}

	@Test
	void 봉인한_R로_S1부터_B까지_만들고_채택하면_포인터가_1이고_같은_내용은_재사용한다() {
		Fixture f = fixture();

		assertThat(adoption.inputSelection(f.revision, "select/v1", 1, f.inputs)).isEqualTo(f.s1);
		Adoption first = adoption.adopt(f.revision, f.bundle, "SYSTEM", "test", "INITIAL", T);

		assertThat(first.pointerSeq()).isEqualTo(1);
		assertThat(first.previousBundleId()).isNull();
		assertThat(first.changed()).isTrue();
		assertThat(heard).extracting(Adoption::bundleId).containsExactly(f.bundle);
		var current = adoption.current(f.revision).orElseThrow();
		assertThat(adoption.checkCurrent(f.revision, 1, f.bundle, current.bundleContentHash())).isEqualTo("MATCHES");
		assertThat(adoption.checkCurrent(f.revision, 1, f.bundle, "other")).isEqualTo("MISMATCH");
		assertThat(adoption.checkCurrent(f.revision, 0, f.bundle, current.bundleContentHash()))
			.isEqualTo("POINTER_ADVANCED");

		Adoption again = adoption.adopt(f.revision, f.bundle, "SYSTEM", "test", "RETRY", T);
		assertThat(again.changed()).isFalse();
		assertThat(again.pointerSeq()).isEqualTo(1);
	}

	@Test
	void 검수용_채택_읽기는_현재_포인터를_돌려주고_채택_전이면_비어_있다() {
		Fixture f = fixture();
		assertThat(adoptionReader.current(f.revision)).isEmpty();

		adoption.adopt(f.revision, f.bundle, "SYSTEM", "test", "INITIAL", T);

		assertThat(adoptionReader.current(f.revision)).contains(
			new a509.sai42.notice.review.NoticeAdoptionReader.CurrentAdoption(f.bundle, 1));
		assertThat(adoptionReader.current(IdGenerator.newId())).isEmpty();
	}

	@Test
	void 다른_묶음으로_바꾸면_pointerSeq가_1_오르고_이전_묶음을_이력에_남긴다() {
		Fixture f = fixture();
		adoption.adopt(f.revision, f.bundle, "SYSTEM", "test", "INITIAL", T);
		UUID other = adoption.bundle(f.revision, f.s2, null, null, "NO_CORE_TASKS");

		Adoption second = adoption.adopt(f.revision, other, "USER", "reviewer", "REVIEW", T.plusSeconds(60));

		assertThat(second.pointerSeq()).isEqualTo(2);
		assertThat(second.previousBundleId()).isEqualTo(f.bundle);
		assertThat(jdbc.queryForObject("""
			SELECT previous_adoption_bundle_id FROM notice_adoption_pointer_history
			WHERE opportunity_revision_id = ? AND pointer_seq = 2
			""", UUID.class, f.revision)).isEqualTo(f.bundle);
		assertThat(adoption.checkCurrent(f.revision, 1, f.bundle, "x")).isEqualTo("POINTER_ADVANCED");
	}

	@Test
	void 스냅샷과_이력은_바꿀_수_없고_포인터는_해제하거나_건너뛸_수_없다() {
		Fixture f = fixture();
		adoption.adopt(f.revision, f.bundle, "SYSTEM", "test", "INITIAL", T);

		assertThatThrownBy(() -> jdbc.update("UPDATE notice_adoption_bundle SET task_readiness = 'X' WHERE id = ?", f.bundle))
			.isInstanceOf(DataAccessException.class);
		assertThatThrownBy(() -> jdbc.update("DELETE FROM notice_input_selection_item WHERE input_selection_id = ?", f.s1))
			.isInstanceOf(DataAccessException.class);
		assertThatThrownBy(() -> jdbc.update("DELETE FROM notice_adoption_pointer WHERE opportunity_revision_id = ?",
			f.revision)).isInstanceOf(DataAccessException.class);
		assertThatThrownBy(() -> jdbc.update("UPDATE notice_adoption_pointer SET pointer_seq = 5 WHERE opportunity_revision_id = ?",
			f.revision)).isInstanceOf(DataAccessException.class);
	}

	@Test
	void BE3_동기_보호가_실패하면_포인터와_이력도_남지_않는다() {
		Fixture f = fixture();
		failNext.set(new IllegalStateException("BE3 보호 실패"));

		assertThatThrownBy(() -> adoption.adopt(f.revision, f.bundle, "SYSTEM", "test", "INITIAL", T))
			.hasMessageContaining("BE3 보호 실패");
		assertThat(adoption.current(f.revision)).isEmpty();
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_adoption_pointer_history WHERE opportunity_revision_id = ?",
			Integer.class, f.revision)).isZero();
		assertThat(adoption.checkCurrent(f.revision, 1, f.bundle, "h")).isEqualTo("NO_ADOPTION");
	}

	@Test
	void 검토는_봉인되지_않은_R을_채택할_수_없고_다른_버전의_묶음은_채택할_수_없다() {
		Fixture f = fixture();
		UUID open = store.open(f.revision, null, spec(), List.of(new Input("BODY", "BODY", null, null, null, "fp", Map.of())));
		store.storeItems(open, List.of(new Outcome("BODY", "PROCESSED", true, Map.of())),
			List.of(new Area("TASK", "SUCCEEDED", 0)), List.of());

		assertThatThrownBy(() -> adoption.reviewSnapshot(f.revision, f.s1, "agg/v1", true, 0,
			List.of(new InputAdoption("BODY", open, List.of("TASK"))), List.of(), Map.of("x", 1)))
			.isInstanceOf(DataAccessException.class);
		Fixture other = fixture();
		assertThatThrownBy(() -> adoption.adopt(f.revision, other.bundle, "SYSTEM", "t", "X", T))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 기본_균등_가중치는_채택_과업_키마다_1이고_같은_S3면_재사용하며_키가_바뀌면_새_번호다() {
		UUID revision = revision();
		UUID a = IdGenerator.newId();
		UUID b = IdGenerator.newId();
		UUID c = IdGenerator.newId();
		UUID set = store.open(revision, null, spec(), List.of(new Input("BODY", "BODY", null, null, null, "fp", Map.of())));
		store.storeItems(set, List.of(new Outcome("BODY", "PROCESSED", true, Map.of())),
			List.of(new Area("TASK", "SUCCEEDED", 3)),
			List.of(new Requirement(a, null, "task/1", 0, "TASK", "가", "가 과업", true, "/tasks/0"),
				new Requirement(b, null, "task/2", 1, "TASK", "나", "나 과업", true, "/tasks/1"),
				new Requirement(c, null, "task/3", 2, "TASK", "다", "다 과업", true, "/tasks/2")));
		store.seal(set, "c-" + set);
		UUID s1 = adoption.inputSelection(revision, "select/v1", 1,
			List.of(new InputItem("BODY", "BODY", "fp", "REQUIRED", List.of("TASK"), null, null)));
		UUID s2 = adoption.reviewSnapshot(revision, s1, "agg/v1", true, 0,
			List.of(new InputAdoption("BODY", set, List.of("TASK"))),
			List.of(new Proof("REQUIRED_INPUTS_COMPLETE", "PROVEN", Map.of("inputs", 1))), Map.of());
		UUID s3 = adoption.coreTaskSelection(revision, s2, "task/v1", List.of(
			new TaskItem(a, set, "ADOPTED", "core-b", null, null, List.of()),
			new TaskItem(b, set, "ADOPTED", "core-a", null, null, List.of()),
			new TaskItem(c, set, "EXCLUDED", null, null, "범위 밖", List.of())), 0, null);

		UUID first = adoption.equalWeightPackage(revision, s3).orElseThrow();

		assertThat(jdbc.queryForMap("SELECT package_no, weight_mode, weight_policy_version FROM notice_weight_package"
			+ " WHERE id = ?", first)).containsEntry("package_no", 1L)
			.containsEntry("weight_mode", NoticeAdoptionService.WEIGHT_MODE_EQUAL)
			.containsEntry("weight_policy_version", NoticeAdoptionService.EQUAL_WEIGHT_POLICY);
		assertThat(jdbc.queryForList("""
			SELECT core_task_key || ':' || weight_text || ':' || weight::text || ':' || coalesce(source_value, '-')
			    || ':' || source_refs_json::text
			FROM notice_weight_package_item WHERE weight_package_id = ? ORDER BY core_task_key
			""", String.class, first)).containsExactly("core-a:1:1.0000:-:[]", "core-b:1:1.0000:-:[]");
		assertThat(adoption.equalWeightPackage(revision, s3)).contains(first);

		UUID s3b = adoption.coreTaskSelection(revision, s2, "task/v1", List.of(
			new TaskItem(a, set, "ADOPTED", "core-b", null, null, List.of()),
			new TaskItem(b, set, "ADOPTED", "core-a", null, null, List.of()),
			new TaskItem(c, set, "ADOPTED", "core-c", null, null, List.of())), 0, null);
		UUID second = adoption.equalWeightPackage(revision, s3b).orElseThrow();
		assertThat(second).isNotEqualTo(first);
		assertThat(jdbc.queryForObject("SELECT package_no FROM notice_weight_package WHERE id = ?", Long.class, second))
			.isEqualTo(2L);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_weight_package_item WHERE weight_package_id = ?",
			Integer.class, second)).isEqualTo(3);

		UUID none = adoption.coreTaskSelection(revision, s2, "task/v1",
			List.of(new TaskItem(c, set, "EXCLUDED", null, null, "범위 밖", List.of())), 0, null);
		assertThat(adoption.equalWeightPackage(revision, none)).isEmpty();

		assertThatThrownBy(() -> adoption.equalWeightPackage(revision(), s3))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> adoption.equalWeightPackage(revision, IdGenerator.newId()))
			.isInstanceOf(IllegalArgumentException.class);
	}

	// ---- 도우미 ----

	private record Fixture(UUID revision, List<InputItem> inputs, UUID s1, UUID s2, UUID s3, UUID s4, UUID bundle) {
	}

	private Fixture fixture() {
		UUID revision = revision();
		UUID set = store.open(revision, null, spec(), List.of(new Input("BODY", "BODY", null, null, null, "fp", Map.of())));
		UUID task = IdGenerator.newId();
		store.storeItems(set, List.of(new Outcome("BODY", "PROCESSED", true, Map.of())),
			List.of(new Area("TASK", "SUCCEEDED", 1), new Area("ELIGIBILITY", "SUCCEEDED", 0)),
			List.of(new Requirement(task, null, "task/1", 0, "TASK", "플랫폼 구축", "통합 플랫폼 구축", true, "/tasks/0")));
		store.seal(set, "c-" + set);
		List<InputItem> inputs = List.of(new InputItem("BODY", "BODY", "fp", "REQUIRED", List.of("TASK", "ELIGIBILITY"),
			null, null));
		UUID s1 = adoption.inputSelection(revision, "select/v1", 1, inputs);
		UUID s2 = adoption.reviewSnapshot(revision, s1, "agg/v1", true, 0,
			List.of(new InputAdoption("BODY", set, List.of("TASK", "ELIGIBILITY"))),
			List.of(new Proof("REQUIRED_INPUTS_COMPLETE", "PROVEN", Map.of("inputs", 1))), Map.of());
		UUID s3 = adoption.coreTaskSelection(revision, s2, "task/v1",
			List.of(new TaskItem(task, set, "ADOPTED", "core-1", null, null, List.of())), 0, null);
		UUID s4 = adoption.weightPackage(revision, s3, "SAME_WEIGHT", "weight/v1",
			List.of(new WeightItem("core-1", "1", null, null, List.of())));
		UUID bundle = adoption.bundle(revision, s2, s3, s4, "READY");
		assertThat(adoption.bundle(revision, s2, s3, s4, "READY")).isEqualTo(bundle);
		return new Fixture(revision, inputs, s1, s2, s3, s4, bundle);
	}

	private static SetSpec spec() {
		return new SetSpec("BE2_NORMALIZER", "be2-1", "structuring-result/v1", Map.of(), null, null);
	}

	private UUID revision() {
		UUID opportunity = IdGenerator.newId();
		String key = "R26AD" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", opportunity, key, Timestamp.from(T), Timestamp.from(T), key);
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status, finalized_at)
			VALUES (?, ?, 1, '000', '채택 시험', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', 'FINALIZED', ?)
			""", id, opportunity, "in-" + id, "cn-" + id, Timestamp.from(T));
		return id;
	}

	@TestConfiguration
	static class Listener {

		@Bean
		AdoptionChangeListener testAdoptionListener() {
			return (adoption, occurredAt) -> {
				RuntimeException failure = failNext.get();
				if (failure != null) {
					throw failure;
				}
				heard.add(adoption);
			};
		}
	}
}
