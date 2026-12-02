package a509.sai42.analysis.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import a509.sai42.analysis.result.AnalysisFinalizationRepository;
import a509.sai42.analysis.worker.AnalysisItemClaimRepository;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.company.api.MembershipQueryService;

/**
 * V202611081000_03 sp_finalize_analysis(체크리스트 §4·§5·§2)를 실제 마이그레이션에서 검증한다.
 * <ul>
 *   <li>정상 완료: 111 점유 항목 → 101 결과 저장 → 별도 TX 최종화로 101 SUCCEEDED·113 VISIBLE·114 INITIAL·111/작업 SUCCEEDED</li>
 *   <li>잠금 아래 재확인: 채택 포인터·묶음·해시, S3 대표 011 집합·S2 TASK 채택 R, 빈 과업 보류, 품질 전이, 고정 입력 형식</li>
 *   <li>동시 실행: 차단(품질 하향)·채택 전환과 최종화가 서로 기다리고, 먼저 확정된 쪽을 뒤쪽이 반영한다</li>
 *   <li>권한: 앱 역할 비공개, 런타임 설정기로만 실행</li>
 * </ul>
 */
@Testcontainers
class Be3FinalizeAnalysisMigrationTest {
	@Container static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:16-alpine");
	static final String FINALIZE = "SELECT sp_finalize_analysis(?::uuid,?::uuid,?::uuid,?::text)";
	static final String QUALITY = "{\"collection_status\":\"SUCCEEDED\",\"extraction_status\":\"SUCCEEDED\","
		+ "\"normalization_status\":\"SUCCEEDED\",\"review_status\":\"APPROVED\"}";
	static final String REJECTED = QUALITY.replace("APPROVED", "REJECTED");
	static final String COMPONENTS = "{\"schema\":\"v1\",\"components\":{\"list_item\":{\"status\":\"EMPTY\",\"content_sha256\":null},"
		+ "\"basis_amount\":{\"status\":\"EMPTY\",\"content_sha256\":null},\"license_limit\":{\"status\":\"EMPTY\",\"content_sha256\":null},"
		+ "\"participation_region\":{\"status\":\"EMPTY\",\"content_sha256\":null}}}";
	static final String DECISION = "{\"schema_version\":1,\"start\":{\"policy_version\":\"v1\",\"allowed_for_analysis\":true,"
		+ "\"allowed_for_publication\":true,\"reason_code\":null},\"final\":{\"policy_version\":\"v1\",\"allowed_for_analysis\":true,"
		+ "\"allowed_for_publication\":true,\"reason_code\":null}}";
	static final String SUMMARY = "{\"schema_version\":1,\"reasons\":[],\"company_strengths\":[],\"required_actions\":[],"
		+ "\"flags\":{\"needs_company_input\":false,\"needs_source_review\":true},"
		+ "\"sorting_basis\":{\"task_fit_score\":null,\"eligibility_confirmation_ratio\":null,\"effective_deadline_at\":null}}";
	static final String CONTEXT = "{\"schema_version\":1,\"application_role\":\"PARTICIPATING_COMPANY\",\"application_scope\":\"SINGLE\"}";

	static JdbcTemplate jdbc;
	static AnalysisItemClaimRepository claims;
	static TransactionTemplate tx;

	@BeforeAll static void migrate() throws Exception {
		try (var c = connect(); var s = c.createStatement()) {
			s.execute("CREATE ROLE sai42_app NOLOGIN");
			s.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT,INSERT,UPDATE,DELETE ON TABLES TO sai42_app");
			s.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT EXECUTE ON FUNCTIONS TO sai42_app");
		}
		var flyway = Flyway.configure().dataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword())
			.locations("classpath:db/migration").load();
		flyway.migrate();
		flyway.validate();
		var ds = new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
		jdbc = new JdbcTemplate(ds);
		tx = new TransactionTemplate(new JdbcTransactionManager(ds));
		claims = new AnalysisItemClaimRepository(new NamedParameterJdbcTemplate(ds));
	}

	static Connection connect() throws SQLException {
		return DriverManager.getConnection(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
	}

	/** 공고·신청 단위·채택 묶음·111 점유 항목·결과 저장까지 마친 RUNNING 101 하나. */
	record Scenario(UUID company, UUID parentRevision, UUID unit, UUID unitRevision, UUID unitTransition, UUID bundle,
					UUID taskA, UUID taskB, UUID merged, UUID otherAreaTask, UUID job, UUID item, UUID analysis) {
		String finalize(String eventKey) {
			return jdbc.queryForObject(FINALIZE, String.class, analysis, UUID.randomUUID(), UUID.randomUUID(), eventKey);
		}
		Map<String, Object> analysisRow() {
			return jdbc.queryForMap("SELECT analysis_status,publication_outcome,analysis_version FROM company_opportunity_analyses WHERE id=?", analysis);
		}
		long recommendations() {
			return jdbc.queryForObject("SELECT count(*) FROM current_recommendations WHERE analysis_id=?", Long.class, analysis);
		}
	}

	/** 시나리오의 데이터 기준. 기업 이탈 정리 시험만 공개 기준으로 바꿨다가 되돌린다. */
	static String scenarioBasis = "COMPANY_SHARED";

	static Scenario scenario() { return scenario("READY_DATA", null, false); }

	static Scenario scenario(String taskAreaStatus) { return scenario(taskAreaStatus, null, false); }

	/** @param fixedOverride 101 fixed_input_json(불변)을 바꿔 넣을 값, @param onlyTaskA 대상 선언을 대표A 하나로 줄인다 */
	static Scenario scenario(String taskAreaStatus, String fixedOverride, boolean onlyTaskA) {
		UUID company = UUID.randomUUID(), profile = UUID.randomUUID();
		jdbc.update("INSERT INTO companies(id,business_registration_no,company_status) VALUES(?,?,'ACTIVE')", company,
			String.format("%010d", Math.abs(company.getLeastSignificantBits() % 10_000_000_000L)));
		jdbc.update("""
			INSERT INTO company_profile_revisions(id,company_id,revision_no,schema_version,profile_status,profile_hash,
			    features_json,frozen_inputs_json,generation_policy_version,basis_at,finalized_at,change_reason,data_basis)
			VALUES(?,?,1,'v1','FINALIZED',?,'{"schema_version":1,"collection_state":{}}','{}','profile/v1',now(),now(),'TEST',?)
			""", profile, company, "a".repeat(64), scenarioBasis);
		UUID parent = UUID.randomUUID(), parentRevision = UUID.randomUUID(), unit = UUID.randomUUID(), unitRevision = UUID.randomUUID();
		String noticeNo = "FIN-" + parent;
		notice(parent, parentRevision, null, noticeNo);
		notice(unit, unitRevision, parentRevision, noticeNo);
		transition(parentRevision, 1, "{\"initial\":true}", QUALITY);
		UUID unitTransition = transition(unitRevision, 1, "{\"initial\":true}", QUALITY);
		UUID[] adoption = adoption(parentRevision);
		UUID bundle = adoption[0], taskA = adoption[1], taskB = adoption[2], merged = adoption[3], otherAreaTask = adoption[4];

		UUID job = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO analysis_jobs(id,company_id,data_basis,trigger_type,application_context_json,application_context_hash,rules_version,requested_at)
			VALUES(?,?,?,'ON_DEMAND_REQUESTED',fn_be3_normalize_application_context(?::jsonb),
			    fn_be3_application_context_hash(?::jsonb),'task-fit-v1',now())
			""", job, company, scenarioBasis, CONTEXT, CONTEXT);
		jdbc.update("""
			INSERT INTO analysis_job_items(id,analysis_job_id,company_id,opportunity_id,data_basis,request_sequence)
			VALUES(?,?,?,?,?,1)""", UUID.randomUUID(), job, company, unit, scenarioBasis);
		var claim = tx.execute(s -> claims.claim(100)).stream().filter(c -> c.jobId().equals(job)).findFirst().orElseThrow();

		UUID analysis = UUID.randomUUID();
		String fixed = fixedOverride != null ? fixedOverride : "{\"adoption\":{\"bundleId\":\"" + bundle + "\",\"pointerSeq\":1,\"contentHash\":\"fixture-" + bundle
			+ "\",\"tasksArea\":{\"status\":\"" + taskAreaStatus + "\",\"proofRef\":null}}}";
		jdbc.update("""
			INSERT INTO company_opportunity_analyses(id,opportunity_revision_id,company_profile_revision_id,data_basis,analysis_status,
			    request_sequence,publication_outcome,policy_version,model_version,prompt_version,input_hash,fixed_input_json,
			    target_item_ids_json,application_context_json,analysis_job_id,analysis_job_item_id,start_quality_transition_id)
			VALUES(?,?,?,?,'RUNNING',1,'PENDING','v1','fixture','v1',?,?::jsonb,?::jsonb,fn_be3_normalize_application_context(?::jsonb),?,?,?)
			""", analysis, unitRevision, profile, scenarioBasis, "b".repeat(64), fixed, onlyTaskA ? "[\"" + taskA + "\"]" : "[\"" + taskA + "\",\"" + taskB + "\"]", CONTEXT,
			job, claim.itemId(), unitTransition);
		// 결과 저장 TX(§2 SAVE_RESULTS): 103 대표 두 건과 101 판정 후보. 게시는 하지 않는다.
		tx.executeWithoutResult(s -> {
			for (UUID task : List.of(taskA, taskB))
				jdbc.update("""
					INSERT INTO requirement_results(id,analysis_id,requirement_id,relevance_status,reason_text,missing_information_json,
					    input_refs_json,policy_version) VALUES(?,?,?,'NO_EVIDENCE','fixture','[]','[]','v1')""", UUID.randomUUID(), analysis, task);
			jdbc.update("""
				UPDATE company_opportunity_analyses SET final_quality_transition_id=?,quality_decision_json=?::jsonb,model_output_json='{}',
				    eligibility_summary='SOURCE_REVIEW_REQUIRED',task_fit_summary='UNDETERMINED',recommendation_group='ENRICHMENT_REQUIRED',
				    primary_reason='FIXTURE',result_summary_json=?::jsonb,decision_basis_at=now() WHERE id=?""",
				unitTransition, DECISION, SUMMARY, analysis);
		});
		return new Scenario(company, parentRevision, unit, unitRevision, unitTransition, bundle, taskA, taskB, merged, otherAreaTask,
			job, claim.itemId(), analysis);
	}

	static void notice(UUID id, UUID revision, UUID parentRevision, String noticeNo) {
		jdbc.update("""
			INSERT INTO opportunity(id,source_system,source_record_key,first_seen_at,last_seen_at,record_status,opportunity_kind,unit_type,source_unit_key)
			VALUES(?,'G2B',?,now(),now(),'ACTIVE','PROCUREMENT',?,?)""",
			id, noticeNo, parentRevision == null ? "ANNOUNCEMENT" : "APPLICATION_UNIT", parentRevision == null ? "" : id.toString());
		jdbc.update("""
			INSERT INTO opportunity_revision(id,opportunity_id,parent_opportunity_revision_id,revision_no,notice_title,schema_version,
			    structure_version,input_hash,canonical_hash,canonical_payload,input_source_refs_json,quality_state_json,overall_status,
			    current_transition_seq,history_completeness,revision_status,finalized_at,input_components_json)
			VALUES(?,?,?,1,'Finalize fixture','v1','notice-structure/v1',?,?,'{}','[]',?::jsonb,'READY',1,'COMPLETE','FINALIZED',now(),?::jsonb)
			""", revision, id, parentRevision, "in-" + revision, "cn-" + revision, QUALITY, COMPONENTS);
	}

	static UUID transition(UUID revision, long seq, String previous, String next) {
		UUID id = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO processing_run(id,opportunity_revision_id,event_type,policy_version,transition_seq,idempotency_key,
			    previous_quality_json,next_quality_json,actor_type,actor_ref,occurred_at,reason_code,reason_text)
			VALUES(?,?,'QUALITY_TRANSITION','notice-quality/v1',?,?,?::jsonb,
			    jsonb_build_object('overall_status','READY','quality_state_json',?::jsonb),'SYSTEM','fixture',now(),'FIXTURE','Fixture')
			""", id, revision, seq, "fixture:" + revision + ":" + seq, previous, next);
		return id;
	}

	/** check_llm_ledger.py seed_task_adoption과 같은 S1·S2·S3·채택 묶음·포인터. [묶음, 대표A(본문), 대표B(첨부), 병합 비대표, 다른 영역 011] */
	static UUID[] adoption(UUID parent) {
		UUID body = UUID.randomUUID(), attachment = UUID.randomUUID(), other = UUID.randomUUID();
		UUID taskA = UUID.randomUUID(), taskB = UUID.randomUUID(), merged = UUID.randomUUID(), otherTask = UUID.randomUUID();
		UUID selection = UUID.randomUUID(), review = UUID.randomUUID(), taskSelection = UUID.randomUUID(), bundle = UUID.randomUUID();
		String[][] inputs = {{"BODY", "BODY", body.toString(), "TASK", "2"}, {"ATTACHMENT:fixture", "DOCUMENT", attachment.toString(), "TASK", "1"},
			{"COMPONENT:list_item", "API_COMPONENT", other.toString(), "EVALUATION", "1"}};
		tx.executeWithoutResult(s -> {
			for (String[] in : inputs) {
				jdbc.update("""
					INSERT INTO notice_result_set(id,opportunity_revision_id,set_status,processor_kind,processor_version,result_schema_version,processing_identity_json)
					VALUES(?::uuid,?,'OPEN','BE2_NORMALIZER','fixture','v1','{}')""", in[2], parent);
				jdbc.update("""
					INSERT INTO notice_result_set_input(result_set_id,opportunity_revision_id,input_key,input_kind,content_fingerprint,requested_scope_json)
					VALUES(?::uuid,?,?,?,'fixture','{}')""", in[2], parent, in[0], in[1]);
				jdbc.update("INSERT INTO notice_result_set_area(result_set_id,area,area_status,item_count) VALUES(?::uuid,?,'SUCCEEDED',?)",
					in[2], in[3], Integer.parseInt(in[4]));
			}
			String req = """
				INSERT INTO requirement(id,opportunity_revision_id,result_set_id,item_id,requirement_order,requirement_type,title,description,
				    is_mandatory,canonical_path) VALUES(?,?,?,?,?,'TASK','Fixture','Fixture',true,?)""";
			jdbc.update(req, taskA, parent, body, "task-1", 1, "/tasks/0");
			jdbc.update(req, taskB, parent, attachment, "task-2", 1, "/tasks/0");
			jdbc.update(req, merged, parent, body, "merged", 2, "/tasks/1");
			jdbc.update(req, otherTask, parent, other, "task-1", 1, "/tasks/0");
			jdbc.update("UPDATE notice_result_set SET set_status='SEALED',content_hash=id::text,seal_schema_version='notice-result-set-seal/be2-normalizer-v1',sealed_at=now() WHERE id IN (?,?,?)", body, attachment, other);
			jdbc.update("""
				INSERT INTO notice_input_selection(id,opportunity_revision_id,selection_no,selection_policy_version,required_document_count,
				    undetermined_count,schema_version,content_hash,normalized_content) VALUES(?,?,1,'fixture',1,0,'v1','fixture','{}')""", selection, parent);
			for (String[] in : inputs) {
				jdbc.update("""
					INSERT INTO notice_input_selection_item(input_selection_id,input_key,input_kind,requiredness,expected_areas_json)
					VALUES(?,?,?,'REQUIRED',jsonb_build_array(?::text))""", selection, in[0], in[1], in[3]);
			}
			jdbc.update("""
				INSERT INTO notice_review_snapshot(id,opportunity_revision_id,review_no,input_selection_id,aggregation_policy_version,
				    eligibility_area_complete,schema_version,content_hash,normalized_content) VALUES(?,?,1,?,'fixture',false,'v1','fixture','{}')""",
				review, parent, selection);
			for (String[] in : inputs) {
				jdbc.update("INSERT INTO notice_review_input_adoption(review_snapshot_id,input_selection_id,input_key,result_set_id) VALUES(?,?,?,?::uuid)",
					review, selection, in[0], in[2]);
				jdbc.update("INSERT INTO notice_review_area_adoption(review_snapshot_id,input_key,area,result_set_id) VALUES(?,?,?,?::uuid)",
					review, in[0], in[3], in[2]);
			}
			jdbc.update("""
				INSERT INTO notice_core_task_selection(id,opportunity_revision_id,selection_no,review_snapshot_id,task_selection_policy_version,
				    core_task_count,unresolved_count,schema_version,content_hash,normalized_content) VALUES(?,?,1,?,'fixture',2,0,'v1','fixture','{}')""",
				taskSelection, parent, review);
			String item = """
				INSERT INTO notice_core_task_selection_item(task_selection_id,requirement_id,result_set_id,disposition,core_task_key,merged_into_key,evidence_refs_json)
				VALUES(?,?,?,?,?,?,'[]')""";
			jdbc.update(item, taskSelection, taskA, body, "ADOPTED", "core-1", null);
			jdbc.update(item, taskSelection, taskB, attachment, "ADOPTED", "core-2", null);
			jdbc.update(item, taskSelection, merged, body, "MERGED", null, "core-1");
			bundle(parent, bundle, review, taskSelection, 1);
		});
		return new UUID[] {bundle, taskA, taskB, merged, otherTask};
	}

	static void bundle(UUID parent, UUID bundle, UUID review, UUID taskSelection, long seq) {
		jdbc.update("""
			INSERT INTO notice_adoption_bundle(id,opportunity_revision_id,review_snapshot_id,task_selection_id,task_readiness,schema_version,
			    content_hash,normalized_content) VALUES(?,?,?,?,'READY','v1',?,'{}')""", bundle, parent, review, taskSelection, "fixture-" + bundle);
		jdbc.update("""
			INSERT INTO notice_adoption_pointer_history(opportunity_revision_id,pointer_seq,adoption_bundle_id,adopted_at,actor_type,actor_ref,reason_code)
			VALUES(?,?,?,now(),'SYSTEM','fixture','FIXTURE')""", parent, seq, bundle);
		if (seq == 1) jdbc.update("INSERT INTO notice_adoption_pointer(opportunity_revision_id,adoption_bundle_id,pointer_seq) VALUES(?,?,1)", parent, bundle);
		else jdbc.update("UPDATE notice_adoption_pointer SET adoption_bundle_id=?,pointer_seq=? WHERE opportunity_revision_id=?", bundle, seq, parent);
	}

	/** 같은 S2에서 S3를 다시 고른 다음 채택 세대(포인터 2). 구성원이 달라야 새 묶음이 된다. */
	static String advanceAdoption(Scenario s) {
		var ids = jdbc.queryForMap("SELECT review_snapshot_id,task_selection_id FROM notice_adoption_bundle WHERE id=?", s.bundle());
		return """
			INSERT INTO notice_core_task_selection(id,opportunity_revision_id,selection_no,review_snapshot_id,task_selection_policy_version,
			    core_task_count,unresolved_count,schema_version,content_hash,normalized_content)
			VALUES('%5$s','%2$s',2,'%3$s','fixture',2,0,'v1','fixture-2','{}');
			INSERT INTO notice_core_task_selection_item(task_selection_id,requirement_id,result_set_id,disposition,core_task_key,merged_into_key,evidence_refs_json)
			SELECT '%5$s',requirement_id,result_set_id,disposition,core_task_key,merged_into_key,evidence_refs_json
			FROM notice_core_task_selection_item WHERE task_selection_id='%4$s';
			INSERT INTO notice_adoption_bundle(id,opportunity_revision_id,review_snapshot_id,task_selection_id,task_readiness,schema_version,
			    content_hash,normalized_content) VALUES('%1$s','%2$s','%3$s','%5$s','READY','v1','fixture-%1$s','{}');
			INSERT INTO notice_adoption_pointer_history(opportunity_revision_id,pointer_seq,adoption_bundle_id,previous_adoption_bundle_id,
			    adopted_at,actor_type,actor_ref,reason_code)
			VALUES('%2$s',2,'%1$s','%6$s',now(),'SYSTEM','fixture','FIXTURE');
			UPDATE notice_adoption_pointer SET adoption_bundle_id='%1$s',pointer_seq=2 WHERE opportunity_revision_id='%2$s';
			""".formatted(UUID.randomUUID(), s.parentRevision(), ids.get("review_snapshot_id"), ids.get("task_selection_id"), UUID.randomUUID(), s.bundle());
	}

	/** BE2 품질 하향 TX: 015 전이 2 기록 → 버전 상태 갱신 → 같은 TX에서 게시 차단. */
	static String downgradeAndBlock(Scenario s) {
		return """
			INSERT INTO processing_run(id,opportunity_revision_id,event_type,policy_version,transition_seq,idempotency_key,
			    previous_quality_json,next_quality_json,actor_type,actor_ref,occurred_at,reason_code,reason_text)
			VALUES('%1$s','%2$s','QUALITY_TRANSITION','notice-quality/v1',2,'fixture:%2$s:2',
			    jsonb_build_object('overall_status','READY','quality_state_json','%3$s'::jsonb),
			    jsonb_build_object('overall_status','BLOCKED','quality_state_json','%4$s'::jsonb),'SYSTEM','fixture',now(),'NOTICE_REVIEW_REJECTED','memo');
			UPDATE opportunity_revision SET overall_status='BLOCKED',quality_state_json='%4$s'::jsonb,current_transition_seq=2 WHERE id='%2$s';
			SELECT sp_block_recommendations('%2$s',2,'NOTICE_REVIEW_REJECTED');
			""".formatted(UUID.randomUUID(), s.unitRevision(), QUALITY, REJECTED);
	}

	static void assertRejected(Scenario s, String message) {
		assertThatThrownBy(() -> s.finalize("analysis:" + s.analysis() + ":1"))
			.hasMessageContaining(message);
		assertThat(s.analysisRow()).containsEntry("analysis_status", "RUNNING").containsEntry("publication_outcome", "PENDING");
		assertThat(s.recommendations()).isZero();
	}

	// ---- 정상 완료(§2·§4) ----

	@Test void finalizationPublishesOnceClosesTheItemAndReplaysOnlyTheSameEvent() {
		Scenario s = scenario();
		String key = "analysis:" + s.analysis() + ":1";
		assertThat(s.finalize(key)).isEqualTo("PUBLISHED");

		assertThat(s.analysisRow()).containsEntry("analysis_status", "SUCCEEDED").containsEntry("publication_outcome", "PUBLISHED")
			.containsEntry("analysis_version", 1L);
		assertThat(jdbc.queryForMap("SELECT publication_status,published_quality_transition_seq FROM current_recommendations WHERE analysis_id=?", s.analysis()))
			.containsEntry("publication_status", "VISIBLE").containsEntry("published_quality_transition_seq", 1L);
		assertThat(jdbc.queryForObject("SELECT change_type FROM recommendation_changes WHERE new_analysis_id=? AND publication_event_key=?",
			String.class, s.analysis(), key)).isEqualTo("INITIAL");
		assertThat(jdbc.queryForObject("SELECT item_status FROM analysis_job_items WHERE id=?", String.class, s.item())).isEqualTo("SUCCEEDED");
		assertThat(jdbc.queryForMap("SELECT job_status,completed_notice_count FROM analysis_jobs WHERE id=?", s.job()))
			.containsEntry("job_status", "SUCCEEDED").containsEntry("completed_notice_count", 1);

		// 같은 사건 재시도는 같은 결과, 다른 사건 키는 다시 노출하지 않는다
		assertThat(s.finalize(key)).isEqualTo("PUBLISHED");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM recommendation_changes WHERE new_analysis_id=?", Long.class, s.analysis())).isEqualTo(1L);
		assertThatThrownBy(() -> s.finalize("analysis:" + s.analysis() + ":2")).hasMessageContaining("never re-expose");
	}

	@Test void javaFinalizerPublishesThroughTheInstalledProcedureAndRollsBackWhenMembershipIsGone() {
		Scenario member = scenario();
		MembershipQueryService connected = org.mockito.Mockito.mock(MembershipQueryService.class);
		org.mockito.Mockito.when(connected.findAnalysisTargetCompanyIds(DataBasis.COMPANY_SHARED)).thenReturn(List.of(member.company()));
		var finalizer = new AnalysisFinalizationRepository(jdbc, connected);
		AnalysisFinalizationRepository.Outcome outcome = tx.execute(st -> finalizer.finalizeAnalysis(member.analysis(),
			UUID.randomUUID(), UUID.randomUUID(), "analysis:" + member.analysis() + ":1"));
		assertThat(outcome).isEqualTo(AnalysisFinalizationRepository.Outcome.PUBLISHED);
		assertThat(member.recommendations()).isEqualTo(1L);

		// 최종화 TX 안에서 기업 자격이 사라졌으면 게시 전체를 되돌린다
		Scenario gone = scenario();
		MembershipQueryService none = org.mockito.Mockito.mock(MembershipQueryService.class);
		org.mockito.Mockito.when(none.findAnalysisTargetCompanyIds(DataBasis.COMPANY_SHARED)).thenReturn(List.of());
		var revoked = new AnalysisFinalizationRepository(jdbc, none);
		assertThatThrownBy(() -> tx.execute(st -> revoked.finalizeAnalysis(gone.analysis(), UUID.randomUUID(), UUID.randomUUID(),
			"analysis:" + gone.analysis() + ":1"))).isInstanceOf(BusinessException.class);
		assertThat(gone.analysisRow()).containsEntry("analysis_status", "RUNNING");
		assertThat(gone.recommendations()).isZero();
		assertThat(jdbc.queryForObject("SELECT item_status FROM analysis_job_items WHERE id=?", String.class, gone.item())).isEqualTo("PROCESSING");
	}

	// ---- 잠금 아래 재확인(§4) ----

	// ---- 증명된 빈 과업(V202611082100_03) ----

	/** [묶음, S2, S3(null 가능), 포인터 차수] */
	record EmptyAdoption(UUID bundle, UUID review, UUID taskSelection, long pointerSeq) {}

	/** NO_CORE_TASKS_CONFIRMED: 기본 채택 뒤, 같은 S2에서 TASK 채택 R의 011 전부를 EXCLUDED + 사유로 둔 새 S3·묶음(포인터 2). */
	static EmptyAdoption noCoreTasksAdoption(UUID parent, String mergedDisposition, long unresolved) {
		UUID[] base = adoption(parent);
		var ids = jdbc.queryForMap("SELECT review_snapshot_id,task_selection_id FROM notice_adoption_bundle WHERE id=?", base[0]);
		UUID review = (UUID) ids.get("review_snapshot_id"), selection = UUID.randomUUID(), bundle = UUID.randomUUID();
		tx.executeWithoutResult(s -> {
			jdbc.update("""
				INSERT INTO notice_core_task_selection(id,opportunity_revision_id,selection_no,review_snapshot_id,task_selection_policy_version,
				    core_task_count,unresolved_count,schema_version,content_hash,normalized_content) VALUES(?,?,2,?,'fixture',0,?,'v1','fixture-empty','{}')""",
				selection, parent, review, unresolved);
			String item = """
				INSERT INTO notice_core_task_selection_item(task_selection_id,requirement_id,result_set_id,disposition,core_task_key,merged_into_key,reason,evidence_refs_json)
				SELECT ?,q.id,q.result_set_id,?,NULL,NULL,?,'[]' FROM requirement q WHERE q.id=?""";
			jdbc.update(item, selection, "EXCLUDED", "핵심 과업 아님", base[1]);
			jdbc.update(item, selection, "EXCLUDED", "핵심 과업 아님", base[2]);
			jdbc.update(item, selection, mergedDisposition, "EXCLUDED".equals(mergedDisposition) ? "핵심 과업 아님" : null, base[3]);
			jdbc.update("""
				INSERT INTO notice_adoption_bundle(id,opportunity_revision_id,review_snapshot_id,task_selection_id,task_readiness,schema_version,
				    content_hash,normalized_content) VALUES(?,?,?,?,'EMPTY_CONFIRMED','v1',?,'{}')""", bundle, parent, review, selection, "fixture-" + bundle);
			jdbc.update("""
				INSERT INTO notice_adoption_pointer_history(opportunity_revision_id,pointer_seq,adoption_bundle_id,previous_adoption_bundle_id,
				    adopted_at,actor_type,actor_ref,reason_code) VALUES(?,2,?,?,now(),'SYSTEM','fixture','FIXTURE')""", parent, bundle, base[0]);
			jdbc.update("UPDATE notice_adoption_pointer SET adoption_bundle_id=?,pointer_seq=2 WHERE opportunity_revision_id=?", bundle, parent);
		});
		return new EmptyAdoption(bundle, review, selection, 2);
	}

	/** NONE_FOUND: TASK로 채택한 본문 R에 011이 하나도 없다(S3 없음). */
	static EmptyAdoption noneFoundAdoption(UUID parent) {
		UUID set = UUID.randomUUID(), selection = UUID.randomUUID(), review = UUID.randomUUID(), bundle = UUID.randomUUID();
		tx.executeWithoutResult(s -> {
			jdbc.update("""
				INSERT INTO notice_result_set(id,opportunity_revision_id,set_status,processor_kind,processor_version,result_schema_version,processing_identity_json)
				VALUES(?,?,'OPEN','BE2_NORMALIZER','fixture','v1','{}')""", set, parent);
			jdbc.update("""
				INSERT INTO notice_result_set_input(result_set_id,opportunity_revision_id,input_key,input_kind,content_fingerprint,requested_scope_json)
				VALUES(?,?,'BODY','BODY','fixture','{}')""", set, parent);
			jdbc.update("INSERT INTO notice_result_set_area(result_set_id,area,area_status,item_count) VALUES(?,'TASK','SUCCEEDED',0)", set);
			jdbc.update("UPDATE notice_result_set SET set_status='SEALED',content_hash=id::text,seal_schema_version='notice-result-set-seal/be2-normalizer-v1',sealed_at=now() WHERE id=?", set);
			jdbc.update("""
				INSERT INTO notice_input_selection(id,opportunity_revision_id,selection_no,selection_policy_version,required_document_count,
				    undetermined_count,schema_version,content_hash,normalized_content) VALUES(?,?,1,'fixture',0,0,'v1','fixture','{}')""", selection, parent);
			jdbc.update("""
				INSERT INTO notice_input_selection_item(input_selection_id,input_key,input_kind,requiredness,expected_areas_json)
				VALUES(?,'BODY','BODY','REQUIRED',jsonb_build_array('TASK'))""", selection);
			jdbc.update("""
				INSERT INTO notice_review_snapshot(id,opportunity_revision_id,review_no,input_selection_id,aggregation_policy_version,
				    eligibility_area_complete,schema_version,content_hash,normalized_content) VALUES(?,?,1,?,'fixture',false,'v1','fixture','{}')""",
				review, parent, selection);
			jdbc.update("INSERT INTO notice_review_input_adoption(review_snapshot_id,input_selection_id,input_key,result_set_id) VALUES(?,?,'BODY',?)",
				review, selection, set);
			jdbc.update("INSERT INTO notice_review_area_adoption(review_snapshot_id,input_key,area,result_set_id) VALUES(?,'BODY','TASK',?)", review, set);
			jdbc.update("""
				INSERT INTO notice_adoption_bundle(id,opportunity_revision_id,review_snapshot_id,task_selection_id,task_readiness,schema_version,
				    content_hash,normalized_content) VALUES(?,?,?,NULL,'EMPTY_CONFIRMED','v1',?,'{}')""", bundle, parent, review, "fixture-" + bundle);
			jdbc.update("""
				INSERT INTO notice_adoption_pointer_history(opportunity_revision_id,pointer_seq,adoption_bundle_id,adopted_at,actor_type,actor_ref,reason_code)
				VALUES(?,1,?,now(),'SYSTEM','fixture','FIXTURE')""", parent, bundle);
			jdbc.update("INSERT INTO notice_adoption_pointer(opportunity_revision_id,adoption_bundle_id,pointer_seq) VALUES(?,?,1)", parent, bundle);
		});
		return new EmptyAdoption(bundle, review, null, 1);
	}

	/**
	 * 빈 과업 분석 하나: 점유 항목 → 101 RUNNING(과업 영역 EMPTY_CONFIRMED 고정) → 결과 저장(103 없음, 과업 0·UNDETERMINED·사유).
	 * @param adoptionKind 채택 모양 "NO_CORE_TASKS_CONFIRMED" 또는 "NONE_FOUND", claimedReason 고정 입력에 적는 사유(교차 검증용으로 다르게 줄 수 있다)
	 */
	static Scenario emptyScenario(String adoptionKind, String claimedReason, String proofOverride, String primaryReason,
								  String mergedDisposition, long unresolved) {
		UUID company = UUID.randomUUID(), profile = UUID.randomUUID();
		jdbc.update("INSERT INTO companies(id,business_registration_no,company_status) VALUES(?,?,'ACTIVE')", company,
			String.format("%010d", Math.abs(company.getLeastSignificantBits() % 10_000_000_000L)));
		jdbc.update("""
			INSERT INTO company_profile_revisions(id,company_id,revision_no,schema_version,profile_status,profile_hash,
			    features_json,frozen_inputs_json,generation_policy_version,basis_at,finalized_at,change_reason,data_basis)
			VALUES(?,?,1,'v1','FINALIZED',?,'{"schema_version":1,"collection_state":{}}','{}','profile/v1',now(),now(),'TEST','COMPANY_SHARED')
			""", profile, company, "a".repeat(64));
		UUID parent = UUID.randomUUID(), parentRevision = UUID.randomUUID(), unit = UUID.randomUUID(), unitRevision = UUID.randomUUID();
		notice(parent, parentRevision, null, "EMPTY-" + parent);
		notice(unit, unitRevision, parentRevision, "EMPTY-" + parent);
		transition(parentRevision, 1, "{\"initial\":true}", QUALITY);
		UUID unitTransition = transition(unitRevision, 1, "{\"initial\":true}", QUALITY);
		EmptyAdoption a = "NONE_FOUND".equals(adoptionKind) ? noneFoundAdoption(parentRevision)
			: noCoreTasksAdoption(parentRevision, mergedDisposition, unresolved);
		UUID job = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO analysis_jobs(id,company_id,data_basis,trigger_type,application_context_json,application_context_hash,rules_version,requested_at)
			VALUES(?,?,'COMPANY_SHARED','ON_DEMAND_REQUESTED',fn_be3_normalize_application_context(?::jsonb),
			    fn_be3_application_context_hash(?::jsonb),'task-fit-v1',now())""", job, company, CONTEXT, CONTEXT);
		jdbc.update("INSERT INTO analysis_job_items(id,analysis_job_id,company_id,opportunity_id,data_basis,request_sequence) VALUES(?,?,?,?,'COMPANY_SHARED',1)",
			UUID.randomUUID(), job, company, unit);
		var claim = tx.execute(s -> claims.claim(100)).stream().filter(c -> c.jobId().equals(job)).findFirst().orElseThrow();
		UUID analysis = UUID.randomUUID();
		String proof = proofOverride != null ? proofOverride : a.review().toString();
		String fixed = "{\"adoption\":{\"bundleId\":\"" + a.bundle() + "\",\"pointerSeq\":" + a.pointerSeq() + ",\"contentHash\":\"fixture-" + a.bundle()
			+ "\",\"tasksArea\":{\"status\":\"EMPTY_CONFIRMED\",\"proofRef\":\"" + proof + "\",\"reason\":\"" + claimedReason + "\",\"taskSelectionId\":"
			+ ("NO_CORE_TASKS_CONFIRMED".equals(claimedReason) ? "\"" + a.taskSelection() + "\"" : "null") + "}}}";
		jdbc.update("""
			INSERT INTO company_opportunity_analyses(id,opportunity_revision_id,company_profile_revision_id,data_basis,analysis_status,
			    request_sequence,publication_outcome,policy_version,model_version,prompt_version,input_hash,fixed_input_json,
			    target_item_ids_json,application_context_json,analysis_job_id,analysis_job_item_id,start_quality_transition_id)
			VALUES(?,?,?,'COMPANY_SHARED','RUNNING',1,'PENDING','v1','fixture','v1',?,?::jsonb,'[]',fn_be3_normalize_application_context(?::jsonb),?,?,?)
			""", analysis, unitRevision, profile, "b".repeat(64), fixed, CONTEXT, job, claim.itemId(), unitTransition);
		jdbc.update("""
			UPDATE company_opportunity_analyses SET final_quality_transition_id=?,quality_decision_json=?::jsonb,model_output_json='{}',
			    eligibility_summary='SOURCE_REVIEW_REQUIRED',task_fit_summary='UNDETERMINED',recommendation_group='ENRICHMENT_REQUIRED',
			    task_fit_total_count=0,task_fit_comparable_count=0,primary_reason=?,result_summary_json=?::jsonb,decision_basis_at=now() WHERE id=?""",
			unitTransition, DECISION, primaryReason, SUMMARY, analysis);
		return new Scenario(company, parentRevision, unit, unitRevision, unitTransition, a.bundle(), null, null, null, null, job, claim.itemId(), analysis);
	}

	@Test void provenEmptyTasksFinalizeWithoutTaskResultsAndStayVisibleForDetail() {
		for (String kind : List.of("NO_CORE_TASKS_CONFIRMED", "NONE_FOUND")) {
			Scenario s = emptyScenario(kind, kind, null, "NO_CORE_TASKS", "EXCLUDED", 0);
			assertThat(s.finalize("analysis:" + s.analysis() + ":1")).as(kind).isEqualTo("PUBLISHED");
			// 113에 기록해 분석 상세·무효화·차단이 그대로 동작한다(추천 목록 조회에서만 뺀다)
			assertThat(jdbc.queryForObject("SELECT publication_status FROM current_recommendations WHERE analysis_id=?", String.class, s.analysis()))
				.as(kind).isEqualTo("VISIBLE");
			assertThat(jdbc.queryForObject("SELECT count(*) FROM requirement_results WHERE analysis_id=?", Long.class, s.analysis())).isZero();
		}
	}

	@Test void provenEmptyTasksRecheckTheBe2ProofUnderTheLock() {
		// ⓓ 병합 표시로 남은 011이 있으면 EXCLUDED 전부가 아니다
		assertRejected(emptyScenario("NO_CORE_TASKS_CONFIRMED", "NO_CORE_TASKS_CONFIRMED", null, "NO_CORE_TASKS", "MERGED", 0), "EMPTY_PROOF_MISMATCH");
		// ⓑ 미해결이 남으면 아니다
		assertRejected(emptyScenario("NO_CORE_TASKS_CONFIRMED", "NO_CORE_TASKS_CONFIRMED", null, "NO_CORE_TASKS", "EXCLUDED", 1), "EMPTY_PROOF_MISMATCH");
		// proofRef가 묶음 S2가 아니면 아니다
		assertRejected(emptyScenario("NO_CORE_TASKS_CONFIRMED", "NO_CORE_TASKS_CONFIRMED", UUID.randomUUID().toString(), "NO_CORE_TASKS", "EXCLUDED", 0),
			"EMPTY_PROOF_MISMATCH");
		// 원천 0건이라 했지만 TASK 채택 R에 011이 있다
		assertRejected(emptyScenario("NO_CORE_TASKS_CONFIRMED", "NONE_FOUND", null, "NO_CORE_TASKS", "EXCLUDED", 0), "EMPTY_PROOF_MISMATCH");
		// 101 사유가 NO_CORE_TASKS가 아니다
		assertRejected(emptyScenario("NONE_FOUND", "NONE_FOUND", null, "FIXTURE", "EXCLUDED", 0), "EMPTY_TASK_RESULT_MISMATCH");
		// 과업이 있는 분석은 NO_CORE_TASKS 사유를 쓸 수 없다
		Scenario ready = scenario();
		jdbc.update("UPDATE company_opportunity_analyses SET primary_reason='NO_CORE_TASKS' WHERE id=?", ready.analysis());
		assertRejected(ready, "EMPTY_TASK_RESULT_MISMATCH");
	}

	// ---- BE2 채택 manifest 표본 재생(contracts/be2-adoption-manifest, BE2 11-08 실제 코드 값) ----

	static final tools.jackson.databind.json.JsonMapper JSON = new tools.jackson.databind.json.JsonMapper();

	static tools.jackson.databind.JsonNode manifestFile(String name) throws Exception {
		try (var in = Be3FinalizeAnalysisMigrationTest.class.getResourceAsStream("/contracts/be2-adoption-manifest/" + name)) {
			return JSON.readTree(java.util.Objects.requireNonNull(in));
		}
	}

	static String text(tools.jackson.databind.JsonNode node) { return node == null || node.isNull() ? null : node.asText(); }

	static UUID id(tools.jackson.databind.JsonNode node) { return node == null || node.isNull() ? null : UUID.fromString(node.asText()); }

	/** manifest 원본 행(R·S1·S2·S3·S4·묶음·포인터)을 BE2 테이블에 같은 id·해시로 넣는다. 011 행은 이름표 id로 만든다. @return 부모 공고 003 */
	static UUID loadManifest(tools.jackson.databind.JsonNode file) {
		return loadManifest(file, (parent, set) -> {});
	}

	/** @param beforeSeal R 봉인 전에 같은 R의 하위 행(010·012 등)을 넣는 자리. [부모 003, R] */
	static UUID loadManifest(tools.jackson.databind.JsonNode file, java.util.function.BiConsumer<UUID, UUID> beforeSeal) {
		var m = file.get("manifest");
		UUID parentRevision = id(m.get("noticeVersionId"));
		notice(UUID.randomUUID(), parentRevision, null, "MANIFEST-" + parentRevision);
		transition(parentRevision, 1, "{\"initial\":true}", QUALITY);
		tx.executeWithoutResult(s -> {
			var s1 = m.get("inputSelection_S1").get(0);
			Map<String, String> inputKinds = new java.util.HashMap<>();
			s1.get("normalized_content").get("items").forEach(i -> inputKinds.put(text(i.get("inputKey")), text(i.get("inputKind"))));
			Map<UUID, tools.jackson.databind.JsonNode> sets = new java.util.LinkedHashMap<>();
			java.util.Set<String> inputs = new java.util.HashSet<>();
			java.util.Set<String> areas = new java.util.HashSet<>();
			UUID taskSet = null;
			for (var r : m.get("resultSets_R")) {
				UUID set = id(r.get("id"));
				if (sets.putIfAbsent(set, r) == null) jdbc.update("""
					INSERT INTO notice_result_set(id,opportunity_revision_id,set_status,processor_kind,processor_version,result_schema_version,processing_identity_json)
					VALUES(?,?,'OPEN',?,?,?,'{}')""", set, parentRevision, text(r.get("processor_kind")), text(r.get("processor_version")),
					text(r.get("result_schema_version")));
				if (inputs.add(set + "|" + text(r.get("input_key")))) jdbc.update("""
					INSERT INTO notice_result_set_input(result_set_id,opportunity_revision_id,input_key,input_kind,content_fingerprint,requested_scope_json)
					VALUES(?,?,?,?,'fixture','{}')""", set, parentRevision, text(r.get("input_key")), inputKinds.get(text(r.get("input_key"))));
				if ("TASK".equals(text(r.get("area")))) taskSet = set;
				if (areas.add(set + "|" + text(r.get("area")))) jdbc.update("INSERT INTO notice_result_set_area(result_set_id,area,area_status,item_count) VALUES(?,?,'SUCCEEDED',?)",
					set, text(r.get("area")), "TASK".equals(text(r.get("area"))) ? file.get("labels").size() : 0);
			}
			int order = 0;
			for (var label : file.get("labels").properties()) {
				order++;
				jdbc.update("""
					INSERT INTO requirement(id,opportunity_revision_id,result_set_id,item_id,requirement_order,requirement_type,title,description,
					    is_mandatory,canonical_path) VALUES(?,?,?,?,?,'TASK',?,?,true,?)""",
					id(label.getValue()), parentRevision, taskSet, "task-" + label.getKey(), order, label.getKey(), label.getKey(), "/tasks/" + order);
			}
			for (UUID set : sets.keySet()) beforeSeal.accept(parentRevision, set);
			boolean sealSchemaInstalled = Boolean.TRUE.equals(jdbc.queryForObject("""
				SELECT to_regprocedure('fn_be2_seal_result_set(uuid,text,text)') IS NOT NULL
				""", Boolean.class));
			for (var entry : sets.entrySet()) {
				UUID set = entry.getKey();
				var row = entry.getValue();
				String hash = row.path("content_hash").asText(set.toString());
				String schema = text(row.get("seal_schema_version"));
				if (sealSchemaInstalled && schema != null) {
					jdbc.update("""
						UPDATE notice_result_set SET set_status='SEALED',content_hash=?,seal_schema_version=?,sealed_at=now()
						WHERE id=?
						""", hash, schema, set);
					assertThat(jdbc.queryForObject("SELECT seal_schema_version FROM notice_result_set WHERE id=?", String.class, set))
						.isEqualTo(schema);
				} else if (sealSchemaInstalled) {
					// 표본에 봉인 형식이 없으면 정규화기 봉인 형식(넓힌 S2 채택 검사, BE2 11-12)
					jdbc.update("UPDATE notice_result_set SET set_status='SEALED',content_hash=?,seal_schema_version='notice-result-set-seal/be2-normalizer-v1',sealed_at=now() WHERE id=?", hash, set);
				} else {
					jdbc.update("UPDATE notice_result_set SET set_status='SEALED',content_hash=?,sealed_at=now() WHERE id=?", hash, set);
				}
			}
			jdbc.update("""
				INSERT INTO notice_input_selection(id,opportunity_revision_id,selection_no,selection_policy_version,required_document_count,
				    undetermined_count,schema_version,content_hash,normalized_content) VALUES(?,?,?,?,?,?,?,?,?::jsonb)""",
				id(s1.get("id")), parentRevision, s1.get("selection_no").asLong(), text(s1.get("selection_policy_version")),
				s1.get("required_document_count").asInt(), s1.get("undetermined_count").asInt(), text(s1.get("schema_version")),
				text(s1.get("content_hash")), JSON.writeValueAsString(s1.get("normalized_content")));
			for (var i : s1.get("normalized_content").get("items")) jdbc.update("""
				INSERT INTO notice_input_selection_item(input_selection_id,input_key,input_kind,requiredness,expected_areas_json)
				VALUES(?,?,?,?,?::jsonb)""", id(s1.get("id")), text(i.get("inputKey")), text(i.get("inputKind")), text(i.get("requiredness")),
				JSON.writeValueAsString(i.get("expectedAreas")));
			var s2 = m.get("reviewSnapshot_S2").get(0);
			jdbc.update("""
				INSERT INTO notice_review_snapshot(id,opportunity_revision_id,review_no,input_selection_id,aggregation_policy_version,
				    eligibility_area_complete,mandatory_root_rule_count,schema_version,content_hash,normalized_content) VALUES(?,?,?,?,?,?,?,?,?,?::jsonb)""",
				id(s2.get("id")), parentRevision, s2.get("review_no").asLong(), id(s2.get("input_selection_id")), text(s2.get("aggregation_policy_version")),
				s2.get("eligibility_area_complete").asBoolean(), s2.get("mandatory_root_rule_count").isNull() ? null : s2.get("mandatory_root_rule_count").asInt(), text(s2.get("schema_version")),
				text(s2.get("content_hash")), JSON.writeValueAsString(s2.get("normalized_content")));
			for (var in : s2.get("normalized_content").get("inputs")) {
				jdbc.update("INSERT INTO notice_review_input_adoption(review_snapshot_id,input_selection_id,input_key,result_set_id) VALUES(?,?,?,?)",
					id(s2.get("id")), id(s1.get("id")), text(in.get("inputKey")), id(in.get("resultSetId")));
				for (var area : in.get("areas")) jdbc.update(
					"INSERT INTO notice_review_area_adoption(review_snapshot_id,input_key,area,result_set_id) VALUES(?,?,?,?)",
					id(s2.get("id")), text(in.get("inputKey")), area.asText(), id(in.get("resultSetId")));
			}
			var s3 = m.get("coreTaskSelection_S3").get(0);
			jdbc.update("""
				INSERT INTO notice_core_task_selection(id,opportunity_revision_id,selection_no,review_snapshot_id,task_selection_policy_version,
				    core_task_count,unresolved_count,schema_version,content_hash,normalized_content) VALUES(?,?,?,?,?,?,?,?,?,?::jsonb)""",
				id(s3.get("id")), parentRevision, s3.get("selection_no").asLong(), id(s3.get("review_snapshot_id")),
				text(s3.get("task_selection_policy_version")), s3.get("core_task_count").asInt(), s3.get("unresolved_count").asInt(),
				text(s3.get("schema_version")), text(s3.get("content_hash")), JSON.writeValueAsString(s3.get("normalized_content")));
			for (var i : m.get("coreTaskSelectionItems_S3")) jdbc.update("""
				INSERT INTO notice_core_task_selection_item(task_selection_id,requirement_id,result_set_id,disposition,core_task_key,merged_into_key,reason,evidence_refs_json)
				VALUES(?,?,?,?,?,?,?,?::jsonb)""", id(i.get("task_selection_id")), id(i.get("requirement_id")), id(i.get("result_set_id")),
				text(i.get("disposition")), text(i.get("core_task_key")), text(i.get("merged_into_key")), text(i.get("reason")),
				JSON.writeValueAsString(i.get("evidence_refs_json")));
			for (var w : m.get("weightPackage_S4")) jdbc.update("""
				INSERT INTO notice_weight_package(id,opportunity_revision_id,package_no,task_selection_id,weight_mode,weight_policy_version,
				    schema_version,content_hash,normalized_content) VALUES(?,?,?,?,?,?,?,?,?::jsonb)""",
				id(w.get("id")), parentRevision, w.get("package_no").asLong(), id(w.get("task_selection_id")), text(w.get("weight_mode")),
				text(w.get("weight_policy_version")), text(w.get("schema_version")), text(w.get("content_hash")), JSON.writeValueAsString(w.get("normalized_content")));
			for (var i : m.get("weightPackageItems_S4")) jdbc.update("""
				INSERT INTO notice_weight_package_item(weight_package_id,task_selection_id,core_task_key,weight_text,weight,source_value,source_unit,source_refs_json)
				VALUES(?,?,?,?,?::numeric,?,?,?::jsonb)""", id(i.get("weight_package_id")), id(i.get("task_selection_id")), text(i.get("core_task_key")),
				text(i.get("weight_text")), text(i.get("weight_text")), text(i.get("source_value")), text(i.get("source_unit")),
				JSON.writeValueAsString(i.get("source_refs_json")));
			var b = m.get("bundle_B").get(0);
			jdbc.update("""
				INSERT INTO notice_adoption_bundle(id,opportunity_revision_id,review_snapshot_id,task_selection_id,weight_package_id,task_readiness,
				    schema_version,content_hash,normalized_content) VALUES(?,?,?,?,?,?,?,?,?::jsonb)""",
				id(b.get("id")), parentRevision, id(b.get("review_snapshot_id")), id(b.get("task_selection_id")), id(b.get("weight_package_id")),
				text(b.get("task_readiness")), text(b.get("schema_version")), text(b.get("content_hash")), JSON.writeValueAsString(b.get("normalized_content")));
			var p = m.get("pointer").get(0);
			jdbc.update("""
				INSERT INTO notice_adoption_pointer_history(opportunity_revision_id,pointer_seq,adoption_bundle_id,adopted_at,actor_type,actor_ref,reason_code)
				VALUES(?,?,?,now(),'SYSTEM','fixture','FIXTURE')""", parentRevision, p.get("pointer_seq").asLong(), id(p.get("adoption_bundle_id")));
			jdbc.update("INSERT INTO notice_adoption_pointer(opportunity_revision_id,adoption_bundle_id,pointer_seq) VALUES(?,?,?)",
				parentRevision, id(p.get("adoption_bundle_id")), p.get("pointer_seq").asLong());
		});
		return parentRevision;
	}

	/** 같은 부모 공고 아래 새 신청 단위·기업·점유 항목. [회사, 단위 003, 단위 전이] + claim */
	record ManifestClaim(UUID unitRevision, UUID unitTransition, a509.sai42.analysis.worker.AnalysisItemClaimRepository.Claim claim) {}

	static ManifestClaim claimUnder(UUID parentRevision) {
		UUID company = UUID.randomUUID(), unit = UUID.randomUUID(), unitRevision = UUID.randomUUID(), job = UUID.randomUUID();
		jdbc.update("INSERT INTO companies(id,business_registration_no,company_status) VALUES(?,?,'ACTIVE')", company,
			String.format("%010d", Math.abs(company.getLeastSignificantBits() % 10_000_000_000L)));
		jdbc.update("""
			INSERT INTO company_profile_revisions(id,company_id,revision_no,schema_version,profile_status,profile_hash,
			    features_json,frozen_inputs_json,generation_policy_version,basis_at,finalized_at,change_reason,data_basis)
			VALUES(?,?,1,'v1','FINALIZED',?,'{"schema_version":1,"collection_state":{}}','{}','profile/v1',now(),now(),'TEST','COMPANY_SHARED')
			""", UUID.randomUUID(), company, "a".repeat(64));
		notice(unit, unitRevision, parentRevision, "MANIFEST-" + parentRevision);
		UUID unitTransition = transition(unitRevision, 1, "{\"initial\":true}", QUALITY);
		jdbc.update("""
			INSERT INTO analysis_jobs(id,company_id,data_basis,trigger_type,application_context_json,application_context_hash,rules_version,requested_at)
			VALUES(?,?,'COMPANY_SHARED','ON_DEMAND_REQUESTED',fn_be3_normalize_application_context(?::jsonb),
			    fn_be3_application_context_hash(?::jsonb),'task-fit-v1',now())""", job, company, CONTEXT, CONTEXT);
		jdbc.update("INSERT INTO analysis_job_items(id,analysis_job_id,company_id,opportunity_id,data_basis,request_sequence) VALUES(?,?,?,?,'COMPANY_SHARED',1)",
			UUID.randomUUID(), job, company, unit);
		var claim = tx.execute(s -> claims.claim(100)).stream().filter(c -> c.jobId().equals(job)).findFirst().orElseThrow();
		return new ManifestClaim(unitRevision, unitTransition, claim);
	}

	/** 결과 저장 TX: 103(주어진 011) + 101 판정 후보. */
	static void saveResults(UUID analysis, UUID transition, List<UUID> tasks, boolean empty) {
		tx.executeWithoutResult(s -> {
			for (UUID task : tasks) jdbc.update("""
				INSERT INTO requirement_results(id,analysis_id,requirement_id,relevance_status,reason_text,missing_information_json,
				    input_refs_json,policy_version) VALUES(?,?,?,'NO_EVIDENCE','fixture','[]','[]','v1')""", UUID.randomUUID(), analysis, task);
			jdbc.update("""
				UPDATE company_opportunity_analyses SET final_quality_transition_id=?,quality_decision_json=?::jsonb,model_output_json='{}',
				    eligibility_summary='SOURCE_REVIEW_REQUIRED',task_fit_summary='UNDETERMINED',recommendation_group='ENRICHMENT_REQUIRED',
				    task_fit_total_count=?,task_fit_comparable_count=0,primary_reason=?,result_summary_json=?::jsonb,decision_basis_at=now() WHERE id=?""",
				transition, DECISION, tasks.size(), empty ? "NO_CORE_TASKS" : "FIXTURE", SUMMARY, analysis);
		});
	}

	@Test void be2ReadyManifestReplaysThroughInputFixingAndFinalization() throws Exception {
		var file = manifestFile("1_ready_manifest.json");
		var port = JSON.treeToValue(file.get("be3Port"), a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput.class);
		UUID a = id(file.get("labels").get("A")), b = id(file.get("labels").get("B")), c = id(file.get("labels").get("C"));
		// 포트: 선택 TASK = S3 core_task_key 행(A·C), B는 병합이라 빠짐, 균등 가중치
		assertThat(port.tasks()).extracting(t -> t.taskId()).containsExactly(a, c);
		assertThat(port.weights()).allSatisfy(w -> assertThat(w.basis()).isEqualTo("EQUAL"));
		// 과업 적합도 입력: 포트 그대로 가중치 EQUAL·equal-weight/v1, 빈 과업 아님
		var rules = new a509.sai42.analysis.rules.AnalysisRules("task-fit-v1", "c".repeat(64), new java.math.BigDecimal("0.5"),
			new java.math.BigDecimal("0.7"), new java.math.BigDecimal("0.4"), Map.of("DIRECT", java.math.BigDecimal.ONE,
			"PARTIAL", new java.math.BigDecimal("0.6"), "INDIRECT", new java.math.BigDecimal("0.3"), "NO_EVIDENCE", java.math.BigDecimal.ZERO));
		var request = new a509.sai42.analysis.taskfit.integration.TaskMatchClient.Request(UUID.randomUUID(), a509.sai42.common.domain.DataBasis.COMPANY_SHARED,
			UUID.randomUUID(), 1, port.noticeVersionId(), port.tasks().stream()
				.map(t -> new a509.sai42.analysis.taskfit.integration.TaskMatchClient.Task(t.taskId(), t.purpose(), java.util.Set.of())).toList(), List.of(), true);
		var eligibility = new a509.sai42.analysis.eligibility.EligibilityComposer.Outcome(a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED,
			Map.of(), 0, false, false, null);
		var taskInput = a509.sai42.analysis.taskfit.TaskFitAssessmentStage.Input.fromFixed(request, port, eligibility, List.of(), null, rules);
		assertThat(taskInput.weightBasis()).isEqualTo(new a509.sai42.analysis.taskfit.TaskFitAssessmentStage.WeightBasis("EQUAL", "equal-weight/v1"));
		assertThat(taskInput.weights()).containsOnlyKeys(a, c);
		assertThat(taskInput.provenEmptyTasks()).isFalse();
		UUID parent = loadManifest(file);
		var fixer = evidencedFixer(new NamedParameterJdbcTemplate(jdbc));

		ManifestClaim good = claimUnder(parent);
		var draft = tx.execute(s -> fixer.fix(good.claim(), port, VERSIONS));
		assertThat(jdbc.queryForMap("""
			SELECT fixed_input_json#>>'{adoption,bundleId}' AS bundle, fixed_input_json#>>'{adoption,contentHash}' AS hash,
			    fixed_input_json#>>'{adoption,pointerSeq}' AS seq, target_item_ids_json AS targets FROM company_opportunity_analyses WHERE id=?""",
			draft.analysisId())).containsEntry("bundle", port.bundleId().toString()).containsEntry("hash", port.contentHash())
			.containsEntry("seq", "1");
		saveResults(draft.analysisId(), good.unitTransition(), List.of(a, c), false);
		assertThat(jdbc.queryForObject(FINALIZE, String.class, draft.analysisId(), UUID.randomUUID(), UUID.randomUUID(),
			"analysis:" + draft.analysisId() + ":1")).isEqualTo("PUBLISHED");

		// 병합된 B를 대표 대신 저장하면 거절
		ManifestClaim wrong = claimUnder(parent);
		var wrongDraft = tx.execute(s -> fixer.fix(wrong.claim(), port, VERSIONS));
		saveResults(wrongDraft.analysisId(), wrong.unitTransition(), List.of(a, b), false);
		assertThatThrownBy(() -> jdbc.queryForObject(FINALIZE, String.class, wrongDraft.analysisId(), UUID.randomUUID(), UUID.randomUUID(),
			"analysis:" + wrongDraft.analysisId() + ":1")).hasMessageContaining("TASK_SET_MISMATCH");
	}

	/**
	 * BE2 11-09 표본(013·허용 009 포함, `3_ready_with_evidence.json`): 실제 BE2 코드로 만든 한 R(6개 영역 공용)·S1~S4·묶음·포인터와 포트 응답.
	 * 대표 D-4(core-1)·T-5(core-2), D-6은 core-1에 병합. 자격 트리(AND·OR·NOT, 컨소시엄 범위)와 평가 2단(70/30)이 포트에 있다.
	 * BE3는 013·009를 아직 읽지 않으므로 묶음 해시·대표 집합·최종화까지 본다.
	 */
	@Test void be2EvidenceManifestReplaysThroughInputFixingAndFinalization() throws Exception {
		var file = replayManifest(manifestFile("3_ready_with_evidence.json"));
		var sealedSet = file.get("manifest").get("resultSet_R").get(0);
		assertThat(text(sealedSet.get("seal_schema_version"))).isEqualTo("notice-result-set-seal/v2");
		var port = JSON.treeToValue(file.get("be3Port"), a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput.class);
		UUID d4 = id(file.get("labels").get("D-4")), t5 = id(file.get("labels").get("T-5")), d6 = id(file.get("labels").get("D-6"));
		assertThat(port.tasks()).extracting(t -> t.taskId()).containsExactly(d4, t5);
		assertThat(port.weights()).allSatisfy(w -> assertThat(w.basis()).isEqualTo("EQUAL"));
		assertThat(port.eligibilityRules()).hasSize(9);
		assertThat(port.criteria()).hasSize(5);
		assertThat(port.contentHash()).isEqualTo(text(file.get("manifest").get("bundle_B").get(0).get("content_hash")));

		UUID parent = evidenceManifestParent(file);
		assertThat(jdbc.queryForObject("SELECT content_hash FROM notice_result_set WHERE id=?", String.class,
			id(sealedSet.get("id")))).isEqualTo(text(sealedSet.get("content_hash")));
		var fixer = evidencedFixer(new NamedParameterJdbcTemplate(jdbc));
		ManifestClaim good = claimUnder(parent);
		var draft = tx.execute(s -> fixer.fix(good.claim(), port, VERSIONS));
		assertThat(jdbc.queryForObject("SELECT fixed_input_json#>>'{adoption,contentHash}' FROM company_opportunity_analyses WHERE id=?",
			String.class, draft.analysisId())).isEqualTo(port.contentHash());
		assertThat(jdbc.queryForObject("SELECT jsonb_array_length(target_item_ids_json) FROM company_opportunity_analyses WHERE id=?",
			Integer.class, draft.analysisId())).isEqualTo(2 + 9 + 5);
		saveRuleAndCriterionResults(draft.analysisId(), port);
		saveResults(draft.analysisId(), good.unitTransition(), List.of(d4, t5), false);
		assertThat(jdbc.queryForObject(FINALIZE, String.class, draft.analysisId(), UUID.randomUUID(), UUID.randomUUID(),
			"analysis:" + draft.analysisId() + ":1")).isEqualTo("PUBLISHED");

		// 병합된 D-6을 대표 대신 저장하면 거절
		ManifestClaim wrong = claimUnder(parent);
		var wrongDraft = tx.execute(s -> fixer.fix(wrong.claim(), port, VERSIONS));
		saveRuleAndCriterionResults(wrongDraft.analysisId(), port);
		saveResults(wrongDraft.analysisId(), wrong.unitTransition(), List.of(d4, d6), false);
		assertThatThrownBy(() -> jdbc.queryForObject(FINALIZE, String.class, wrongDraft.analysisId(), UUID.randomUUID(), UUID.randomUUID(),
			"analysis:" + wrongDraft.analysisId() + ":1")).hasMessageContaining("TASK_SET_MISMATCH");
	}

	static UUID evidenceParent;

	/** 표본(`3_ready_with_evidence.json`)은 ID가 고정이라 한 DB에 한 번만 적재한다. 여러 테스트가 같은 부모 공고를 쓴다. */
	static synchronized UUID evidenceManifestParent(tools.jackson.databind.JsonNode file) throws Exception {
		if (evidenceParent == null) evidenceParent = loadManifest(file, (revision, set) -> evidenceManifestItems(file.get("be3Port"), revision, set));
		return evidenceParent;
	}

	/** 고정 대상마다 결과 한 건(최종화 조건): 자격 규칙은 110 원문 확인, 평가 기준은 106 원문 확인. */
	static void saveRuleAndCriterionResults(UUID analysis, a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput port) {
		tx.executeWithoutResult(s -> {
			for (var rule : port.eligibilityRules()) jdbc.update("""
				INSERT INTO eligibility_results(id,analysis_id,eligibility_rule_id,is_not_applicable,judgment_status,reason_text,application_scope,policy_version)
				VALUES(?,?,?,false,'SOURCE_REVIEW_REQUIRED','fixture',?,'v1')""", UUID.randomUUID(), analysis, rule.ruleId(), rule.applicationScope());
			for (var c : port.criteria()) jdbc.update("""
				INSERT INTO evaluation_preparation_results(id,analysis_id,evaluation_criterion_id,preparation_status,reason_text,missing_information_json,policy_version)
				VALUES(?,?,?,'SOURCE_REVIEW_REQUIRED','fixture','[]','v1')""", UUID.randomUUID(), analysis, c.criterionId());
		});
	}

	/** 11-09 BE2 표본 형식 → 기존 재생 형식: PG jsonb 래퍼({null,type,value})를 풀고, 공용 R을 입력·영역별 행으로 펼친다. */
	static tools.jackson.databind.JsonNode replayManifest(tools.jackson.databind.JsonNode source) {
		var file = (tools.jackson.databind.node.ObjectNode) unwrapPg(source);
		var m = (tools.jackson.databind.node.ObjectNode) file.get("manifest");
		var r = m.get("resultSet_R").get(0);
		var sets = m.putArray("resultSets_R");
		for (var a : m.get("reviewAreaAdoption_S2")) {
			var row = sets.addObject();
			row.set("id", r.get("id"));
			row.set("processor_kind", r.get("processor_kind"));
			row.set("processor_version", r.get("processor_version"));
			row.set("result_schema_version", r.get("result_schema_version"));
			row.set("content_hash", r.get("content_hash"));
			row.set("seal_schema_version", r.get("seal_schema_version"));
			row.set("input_key", a.get("input_key"));
			row.set("area", a.get("area"));
		}
		var labels = JSON.createObjectNode();
		for (var e : file.get("labels").properties()) if (!e.getKey().startsWith("document_")) labels.set(e.getKey(), e.getValue());
		file.set("labels", labels);
		return file;
	}

	static tools.jackson.databind.JsonNode unwrapPg(tools.jackson.databind.JsonNode node) {
		if (node.isObject() && node.has("type") && node.has("value") && node.has("null") && node.size() == 3)
			return unwrapPg(JSON.readTree(node.get("value").asString()));
		if (node.isObject()) {
			var out = JSON.createObjectNode();
			for (var e : node.properties()) out.set(e.getKey(), unwrapPg(e.getValue()));
			return out;
		}
		if (node.isArray()) {
			var out = JSON.createArrayNode();
			node.forEach(n -> out.add(unwrapPg(n)));
			return out;
		}
		return node;
	}

	/** 포트의 자격 트리(010)·평가 기준(012)을 같은 R 하위 행으로 넣는다(부모 먼저). */
	static void evidenceManifestItems(tools.jackson.databind.JsonNode port, UUID revision, UUID set) {
		java.util.Set<UUID> done = new java.util.HashSet<>();
		List<tools.jackson.databind.JsonNode> rules = new java.util.ArrayList<>();
		port.get("eligibilityRules").forEach(rules::add);
		int order = 0;
		while (done.size() < rules.size()) {
			for (var rule : rules) {
				UUID id = id(rule.get("ruleId")), parentRule = id(rule.get("parentRuleId"));
				if (done.contains(id) || parentRule != null && !done.contains(parentRule)) continue;
				jdbc.update("""
					INSERT INTO eligibility_rule(id,opportunity_revision_id,result_set_id,parent_rule_id,item_id,rule_kind,logical_operator,rule_order,title,
					    application_scope,is_mandatory,review_required,canonical_path,subject_role) VALUES(?,?,?,?,?,?,?,?,?,?,?,false,?,'ANY')""",
					id, revision, set, parentRule, "rule-" + order, text(rule.get("kind")), text(rule.get("logicalOperator")), order,
					text(rule.get("requirement")), text(rule.get("applicationScope")), rule.get("mandatory").asBoolean(), "/rules/" + order);
				done.add(id);
				order++;
			}
		}
		done.clear();
		List<tools.jackson.databind.JsonNode> criteria = new java.util.ArrayList<>();
		port.get("criteria").forEach(criteria::add);
		order = 0;
		while (done.size() < criteria.size()) {
			for (var c : criteria) {
				UUID id = id(c.get("criterionId")), parentCriterion = id(c.get("parentId"));
				if (done.contains(id) || parentCriterion != null && !done.contains(parentCriterion)) continue;
				jdbc.update("""
					INSERT INTO evaluation_criterion(id,opportunity_revision_id,result_set_id,parent_criterion_id,item_id,criterion_order,title,canonical_path,
					    official_points,evaluation_stage) VALUES(?,?,?,?,?,?,?,?,?::numeric,?)""",
					id, revision, set, parentCriterion, "criterion-" + order, c.get("displayOrder").asInt(), text(c.get("title")), "/criteria/" + order,
					c.get("officialPoints").asString(), text(c.get("evaluationStage")));
				done.add(id);
				order++;
			}
		}
	}

	@Test void be2NoCoreTasksManifestReplaysAndPassesTheFourConditions() throws Exception {
		var file = manifestFile("2_no_core_tasks_confirmed_manifest.json");
		var port = JSON.treeToValue(file.get("be3Port"), a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput.class);
		assertThat(port.tasksArea().status()).isEqualTo(a509.sai42.analysis.input.NoticeFixedInputSource.AreaStatus.EMPTY_CONFIRMED);
		assertThat(port.tasksArea().reason()).isEqualTo(a509.sai42.analysis.input.NoticeFixedInputSource.TaskAreaReason.NO_CORE_TASKS_CONFIRMED);
		UUID parent = loadManifest(file);
		var fixer = evidencedFixer(new NamedParameterJdbcTemplate(jdbc));
		ManifestClaim c = claimUnder(parent);
		var draft = tx.execute(s -> fixer.fix(c.claim(), port, VERSIONS));
		assertThat(jdbc.queryForObject("SELECT fixed_input_json#>>'{adoption,tasksArea,taskSelectionId}' FROM company_opportunity_analyses WHERE id=?",
			String.class, draft.analysisId())).isEqualTo(port.tasksArea().taskSelectionId().toString());
		saveResults(draft.analysisId(), c.unitTransition(), List.of(), true);
		assertThat(jdbc.queryForObject(FINALIZE, String.class, draft.analysisId(), UUID.randomUUID(), UUID.randomUUID(),
			"analysis:" + draft.analysisId() + ":1")).isEqualTo("PUBLISHED");
	}

	// ---- 정정 공고 관측 신호(8.2·8.1 pendingNoticeCorrection, FE 11-08) ----

	/** 게시 분석 하나에 정정 DRAFT 관측을 BE3 관측 진입점으로 남긴다. */
	static void observe(Scenario s, UUID notice, UUID draft, String impact, String reason, String inputChangesJson) {
		String entry = "[{\"id\":\"" + UUID.randomUUID() + "\",\"analysisId\":\"" + s.analysis() + "\",\"publishedVersionId\":\"" + s.unitRevision()
			+ "\",\"draftVersionId\":" + (draft == null ? "null" : "\"" + draft + "\"") + ",\"impact\":\"" + impact + "\",\"reason\":\"" + reason
			+ "\",\"inputChanges\":" + inputChangesJson + "}]";
		assertThat(jdbc.queryForObject("SELECT sp_be3_observe_correction_draft(?,'BE2','COMPANY_SHARED',?,'MODIFIED',2,?::jsonb,?::jsonb)",
			String.class, UUID.randomUUID(), notice, "{\"n\":\"" + UUID.randomUUID() + "\"}", entry)).isEqualTo("OBSERVED");
	}

	@Test void latestCorrectionObservationBecomesThePendingNoticeCorrectionSignal() {
		Scenario s = scenario();
		assertThat(s.finalize("analysis:" + s.analysis() + ":1")).isEqualTo("PUBLISHED");
		var signals = new a509.sai42.analysis.repository.NoticeCorrectionSignalRepository(new NamedParameterJdbcTemplate(jdbc));
		assertThat(signals.latest(s.analysis())).isNull();
		UUID notice = jdbc.queryForObject("SELECT opportunity_id FROM opportunity_revision WHERE id=?", UUID.class, s.parentRevision());
		UUID draft = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO opportunity_revision(id,opportunity_id,revision_no,source_notice_order,notice_title,schema_version,structure_version,
			    input_hash,canonical_hash,canonical_payload,input_source_refs_json,quality_state_json,overall_status,current_transition_seq,
			    history_completeness,revision_status,input_components_json)
			VALUES(?,?,2,'002','Correction draft','v1','notice-structure/v1',?,?,'{}','[]',?::jsonb,'NOT_READY',1,'UNKNOWN','DRAFT',?::jsonb)""",
			draft, notice, "in-" + draft, "cn-" + draft, QUALITY, COMPONENTS);

		// 분석 입력 변경: 항목 ID 그대로, 첨부는 documents 하나로
		observe(s, notice, draft, "ANALYSIS_INPUT_CHANGED", "INPUT_CHANGED",
			"[\"amount/ALLOCATED_BUDGET\",\"document:ntceSpecDocUrl1\",\"schedule/BID_CLOSE\",\"document:ntceSpecDocUrl2\"]");
		var signal = signals.latest(s.analysis());
		assertThat(signal.order()).isEqualTo("002");
		assertThat(signal.detectedAt()).isNotNull();
		assertThat(signal.changedFields()).containsExactly("amount/ALLOCATED_BUDGET", "documents", "schedule/BID_CLOSE");

		// 첨부 비교 불가 보류도 신호이며 documents를 넣는다
		observe(s, notice, draft, "UNDETERMINED", "DOCUMENTS_NOT_COMPARABLE", "[\"title\"]");
		assertThat(signals.latest(s.analysis()).changedFields()).containsExactly("title", "documents");

		// 가장 최근 관측이 표시 전용이면 신호를 내지 않는다
		observe(s, notice, draft, "DISPLAY_ONLY", "DISPLAY_ONLY", "[]");
		assertThat(signals.latest(s.analysis())).isNull();
	}

	/**
	 * 체크리스트 §9(11-09): 정정 DRAFT 관측 → 정정 확정(부모·신청 단위 v2, 새 채택) → 채택 변경 139 접수(작업 생성·재전달 같은 작업)
	 * → 새 분석 게시까지 한 흐름. 새 분석이 게시되기 전까지 기존 게시는 그대로 보이고, 게시가 바뀌면 8.1·8.2가 읽는 현재 분석의 정정 신호는 없다.
	 */
	@Test void correctionFinalizedFlowKeepsThePublicationUntilTheNewAnalysisReplacesItAndClearsTheSignal() {
		Scenario s = scenario();
		assertThat(s.finalize("analysis:" + s.analysis() + ":1")).isEqualTo("PUBLISHED");
		var signals = new a509.sai42.analysis.repository.NoticeCorrectionSignalRepository(new NamedParameterJdbcTemplate(jdbc));
		UUID notice = jdbc.queryForObject("SELECT opportunity_id FROM opportunity_revision WHERE id=?", UUID.class, s.parentRevision());
		UUID profile = jdbc.queryForObject("SELECT id FROM company_profile_revisions WHERE company_id=?", UUID.class, s.company());

		// 1. 정정 DRAFT 관측: 게시 유지, 신호 있음
		UUID parentV2 = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO opportunity_revision(id,opportunity_id,revision_no,source_notice_order,notice_title,schema_version,structure_version,
			    input_hash,canonical_hash,canonical_payload,input_source_refs_json,quality_state_json,overall_status,current_transition_seq,
			    history_completeness,revision_status,input_components_json)
			VALUES(?,?,2,'002','Correction draft','v1','notice-structure/v1',?,?,'{}','[]',?::jsonb,'NOT_READY',1,'UNKNOWN','DRAFT',?::jsonb)""",
			parentV2, notice, "in-" + parentV2, "cn-" + parentV2, QUALITY, COMPONENTS);
		observe(s, notice, parentV2, "ANALYSIS_INPUT_CHANGED", "INPUT_CHANGED", "[\"schedule/BID_CLOSE\"]");
		assertThat(signals.latest(s.analysis()).changedFields()).containsExactly("schedule/BID_CLOSE");

		// 2. 정정 확정: 부모 v2 확정·READY, 신청 단위 v2, 새 채택(포인터)
		transition(parentV2, 1, "{\"initial\":true}", QUALITY);
		jdbc.update("""
			UPDATE opportunity_revision SET revision_status='FINALIZED',finalized_at=now(),overall_status='READY',history_completeness='COMPLETE'
			WHERE id=?""", parentV2);
		UUID unitV2 = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO opportunity_revision(id,opportunity_id,parent_opportunity_revision_id,revision_no,notice_title,schema_version,
			    structure_version,input_hash,canonical_hash,canonical_payload,input_source_refs_json,quality_state_json,overall_status,
			    current_transition_seq,history_completeness,revision_status,finalized_at,input_components_json)
			VALUES(?,?,?,2,'Corrected unit','v1','notice-structure/v1',?,?,'{}','[]',?::jsonb,'READY',1,'COMPLETE','FINALIZED',now(),?::jsonb)
			""", unitV2, s.unit(), parentV2, "in-" + unitV2, "cn-" + unitV2, QUALITY, COMPONENTS);
		UUID unitV2Transition = transition(unitV2, 1, "{\"initial\":true}", QUALITY);
		UUID[] adoptionV2 = adoption(parentV2);
		long pointerSeq = jdbc.queryForObject("SELECT pointer_seq FROM notice_adoption_pointer WHERE opportunity_revision_id=?", Long.class, parentV2);

		// 3. 채택 변경 139 → BE3 접수: 작업 생성, 결과 기록 전 재전달은 같은 작업(DUPLICATE)
		UUID dispatch = UUID.randomUUID();
		String payload = "{\"fixture\":\"" + dispatch + "\"}";
		jdbc.update("""
			INSERT INTO notice_outbox_events(id,producer,event_type,aggregate_type,aggregate_id,opportunity_id,company_id,data_basis,
			    requested_by_user_id,trigger_type,change_type,source_notice_version_no,source_pointer_seq,payload_json,occurred_at)
			VALUES(?,'BE2','notice.analysis-input.changed.v1','NOTICE_VERSION',?,?,NULL,'COMPANY_SHARED',NULL,
			    'NOTICE_ANALYSIS_INPUT_CHANGED','MODIFIED',2,?,?::jsonb,now())""", dispatch, unitV2, s.unit(), pointerSeq, payload);
		String targets = "[{\"itemId\":\"" + UUID.randomUUID() + "\",\"companyId\":\"" + s.company() + "\",\"opportunityId\":\"" + s.unit()
			+ "\",\"targetNoticeVersionNo\":2,\"targetProfileVersion\":1}]";
		var created = accept(dispatch, unitV2, payload, UUID.randomUUID(), targets);
		assertThat(created).containsEntry("accepted_disposition", "CREATED");
		UUID job = (UUID) created.get("accepted_job_id");
		var redelivered = accept(dispatch, unitV2, payload, UUID.randomUUID(), targets);
		assertThat(redelivered).containsEntry("accepted_disposition", "DUPLICATE").containsEntry("accepted_job_id", job);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM analysis_job_items WHERE analysis_job_id=? AND opportunity_id=?",
			Long.class, job, s.unit())).isEqualTo(1L);

		// 새 분석 게시 전: 기존 게시는 그대로 보이고(정정이라 재확인 표시) 신호도 남는다
		assertThat(jdbc.queryForMap("""
			SELECT cr.analysis_id, cr.publication_status FROM current_recommendations cr
			WHERE cr.company_id=? AND cr.opportunity_id=? AND cr.data_basis='COMPANY_SHARED'""", s.company(), s.unit()))
			.containsEntry("analysis_id", s.analysis()).containsEntry("publication_status", "VISIBLE");
		assertThat(signals.latest(s.analysis())).isNotNull();

		// 4. 새 분석(신청 단위 v2, 새 채택)을 점유·저장·최종화
		var claim = tx.execute(st -> claims.claim(100)).stream().filter(c -> c.jobId().equals(job)).findFirst().orElseThrow();
		UUID analysisV2 = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO company_opportunity_analyses(id,opportunity_revision_id,company_profile_revision_id,data_basis,analysis_status,
			    request_sequence,publication_outcome,policy_version,model_version,prompt_version,input_hash,fixed_input_json,
			    target_item_ids_json,application_context_json,analysis_job_id,analysis_job_item_id,start_quality_transition_id)
			SELECT ?,?,?,'COMPANY_SHARED','RUNNING',i.request_sequence,'PENDING','v1','fixture','v1',?,?::jsonb,?::jsonb,j.application_context_json,j.id,i.id,?
			FROM analysis_job_items i JOIN analysis_jobs j ON j.id=i.analysis_job_id WHERE i.id=?
			""", analysisV2, unitV2, profile, "d".repeat(64),
			"{\"adoption\":{\"bundleId\":\"" + adoptionV2[0] + "\",\"pointerSeq\":" + pointerSeq + ",\"contentHash\":\"fixture-" + adoptionV2[0]
				+ "\",\"tasksArea\":{\"status\":\"READY_DATA\",\"proofRef\":null}}}",
			"[\"" + adoptionV2[1] + "\",\"" + adoptionV2[2] + "\"]", unitV2Transition, claim.itemId());
		saveResults(analysisV2, unitV2Transition, List.of(adoptionV2[1], adoptionV2[2]), false);
		assertThat(jdbc.queryForObject(FINALIZE, String.class, analysisV2, UUID.randomUUID(), UUID.randomUUID(),
			"analysis:" + analysisV2 + ":1")).isEqualTo("PUBLISHED");

		// 게시가 새 분석으로 바뀌고, 현재 분석에는 정정 신호가 없다(관측은 이전 분석의 기록으로 남음)
		assertThat(jdbc.queryForMap("""
			SELECT cr.analysis_id, cr.publication_status FROM current_recommendations cr
			WHERE cr.company_id=? AND cr.opportunity_id=? AND cr.data_basis='COMPANY_SHARED'""", s.company(), s.unit()))
			.containsEntry("analysis_id", analysisV2).containsEntry("publication_status", "VISIBLE");
		assertThat(signals.latest(analysisV2)).isNull();
		assertThat(signals.latest(java.util.List.of(s.analysis(), analysisV2))).containsOnlyKeys(s.analysis());
	}

	static Map<String, Object> accept(UUID dispatch, UUID unitRevision, String payload, UUID jobId, String targets) {
		return jdbc.queryForMap("""
			SELECT accepted_job_id, accepted_disposition FROM sp_accept_reanalysis_request(?::uuid,'BE2',NULL,'COMPANY_SHARED',
			    'NOTICE_ANALYSIS_INPUT_CHANGED','MODIFIED','NOTICE_VERSION',?::uuid,2,NULL,2,fn_be3_normalize_application_context(?::jsonb),
			    'task-fit-v1',now(),?::jsonb,?::uuid,?::jsonb)""", dispatch, unitRevision, CONTEXT, payload, jobId, targets);
	}

	/**
	 * V202611082000_03: 103은 존재하는 011만 가리킨다. 대표 집합 검사는 최종화가 한다.
	 * V202611171000_03(원문 추출 모드): 103 키가 BE2 011 또는 공고 추출 과업이라 FK를 지웠다. 없는 과업은 103 가드가 통합 뷰로 거절한다.
	 */
	@Test void taskResultsMustReferenceAnExistingRequirement() {
		Scenario s = scenario();
		assertThatThrownBy(() -> jdbc.update("""
			INSERT INTO requirement_results(id,analysis_id,requirement_id,relevance_status,reason_text,missing_information_json,
			    input_refs_json,policy_version) VALUES(?,?,?,'NO_EVIDENCE','fixture','[]','[]','v1')""",
			UUID.randomUUID(), s.analysis(), UUID.randomUUID()))
			.hasMessageContaining("belongs to another notice revision");
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM pg_constraint
			WHERE conname='fk_be3_103_requirement' AND conrelid='public.requirement_results'::regclass""", Long.class))
			.isZero();
		// 102·104도 FK 대신 결과 가드가 통합 뷰(v_be3_eligibility_rule·v_be3_evaluation_criterion)로 없는 항목을 거절한다
		assertThatThrownBy(() -> jdbc.update("""
			INSERT INTO eligibility_results(id,analysis_id,eligibility_rule_id,is_not_applicable,judgment_status,reason_text,application_scope,policy_version)
			VALUES(?,?,?,false,'COMPANY_INFO_REQUIRED','fixture','ALL','v1')""", UUID.randomUUID(), s.analysis(), UUID.randomUUID()))
			.hasMessageContaining("belongs to another notice revision");
		assertThatThrownBy(() -> jdbc.update("""
			INSERT INTO evaluation_preparation_results(id,analysis_id,evaluation_criterion_id,preparation_status,reason_text,missing_information_json,policy_version)
			VALUES(?,?,?,'SOURCE_REVIEW_REQUIRED','fixture','[]','v1')""", UUID.randomUUID(), s.analysis(), UUID.randomUUID()))
			.hasMessageContaining("belongs to another notice revision");
	}

	@Test void staleAdoptionOrWrongFixedInputIsRejectedWithoutWrites() {
		Scenario advanced = scenario();
		jdbc.execute(advanceAdoption(advanced));
		assertRejected(advanced, "ADOPTION_NOT_CURRENT");

		assertRejected(scenario("READY_DATA", "{}", false), "ADOPTION_INPUT_MISSING");
		assertRejected(scenario("READY_DATA", "{\"adoption\":{\"bundleId\":\"not-a-uuid\",\"pointerSeq\":1,\"contentHash\":\"x\","
			+ "\"tasksArea\":{\"status\":\"READY_DATA\"}}}", false), "ADOPTION_INPUT_MISSING");

		// 빈 과업이라 했지만 증명(proofRef·103 0행)이 맞지 않으면 거절
		assertRejected(scenario("EMPTY_CONFIRMED"), "EMPTY_PROOF_MISMATCH");
		assertRejected(scenario("NOT_READY"), "TASK_AREA_NOT_READY");
	}

	@Test void storedTasksMustEqualTheAdoptedRepresentatives() {
		Scenario missingTask = scenario();
		jdbc.update("DELETE FROM requirement_results WHERE analysis_id=? AND requirement_id=?", missingTask.analysis(), missingTask.taskB());
		assertRejected(missingTask, "TASK_SET_MISMATCH");

		Scenario nonRepresentative = scenario();
		jdbc.update("UPDATE requirement_results SET requirement_id=? WHERE analysis_id=? AND requirement_id=?",
			nonRepresentative.merged(), nonRepresentative.analysis(), nonRepresentative.taskB());
		assertRejected(nonRepresentative, "TASK_SET_MISMATCH");

		Scenario otherArea = scenario();
		jdbc.update("UPDATE requirement_results SET requirement_id=? WHERE analysis_id=? AND requirement_id=?",
			otherArea.otherAreaTask(), otherArea.analysis(), otherArea.taskB());
		assertRejected(otherArea, "RESULT_SET_MISMATCH");

		assertRejected(scenario("READY_DATA", null, true), "exactly one result");
	}

	@Test void aNewerQualityTransitionRequiresARefreshedDecision() {
		Scenario s = scenario();
		jdbc.execute(downgradeAndBlock(s));
		assertRejected(s, "Refresh final quality decision");
	}

	// ---- 동시 실행(§5 최종화·차단, §4 품질·채택 경합) ----

	@Test void blockWaitsForAnOpenFinalizationAndThenBlocksTheNewPublication() throws Exception {
		Scenario s = scenario();
		try (Connection finalizer = connect(); Connection blocker = connect()) {
			finalizer.setAutoCommit(false);
			blocker.setAutoCommit(false);
			assertThat(call(finalizer, s)).isEqualTo("PUBLISHED");
			var block = CompletableFuture.runAsync(() -> execute(blocker, downgradeAndBlock(s)));
			assertWaiting(block);
			finalizer.commit();
			block.get(10, TimeUnit.SECONDS);
			blocker.commit();
		}
		assertThat(jdbc.queryForMap("SELECT publication_status,block_reason FROM current_recommendations WHERE analysis_id=?", s.analysis()))
			.containsEntry("publication_status", "BLOCKED").containsEntry("block_reason", "NOTICE_REVIEW_REJECTED");
	}

	@Test void finalizationWaitsForAnOpenDowngradeAndThenRefusesToPublish() throws Exception {
		Scenario s = scenario();
		try (Connection blocker = connect(); Connection finalizer = connect()) {
			blocker.setAutoCommit(false);
			finalizer.setAutoCommit(false);
			execute(blocker, downgradeAndBlock(s));
			var publish = CompletableFuture.supplyAsync(() -> call(finalizer, s));
			assertWaiting(publish);
			blocker.commit();
			assertThatThrownBy(() -> publish.get(10, TimeUnit.SECONDS)).hasMessageContaining("Refresh final quality decision");
			finalizer.rollback();
		}
		assertThat(s.analysisRow()).containsEntry("analysis_status", "RUNNING");
		assertThat(s.recommendations()).isZero();
	}

	@Test void adoptionSwitchAndFinalizationSerializeInEitherOrder() throws Exception {
		// 채택 전환이 먼저 열려 있으면 최종화는 기다렸다가 새 세대를 보고 거절한다
		Scenario first = scenario();
		try (Connection adopter = connect(); Connection finalizer = connect()) {
			adopter.setAutoCommit(false);
			finalizer.setAutoCommit(false);
			execute(adopter, advanceAdoption(first));
			var publish = CompletableFuture.supplyAsync(() -> call(finalizer, first));
			assertWaiting(publish);
			adopter.commit();
			assertThatThrownBy(() -> publish.get(10, TimeUnit.SECONDS)).hasMessageContaining("ADOPTION_NOT_CURRENT");
			finalizer.rollback();
		}
		assertThat(first.recommendations()).isZero();

		// 최종화가 먼저 열려 있으면 채택 전환이 기다린다(게시 뒤 전환은 READY·채택 변경 재분석 경로가 처리)
		Scenario second = scenario();
		try (Connection finalizer = connect(); Connection adopter = connect()) {
			finalizer.setAutoCommit(false);
			adopter.setAutoCommit(false);
			assertThat(call(finalizer, second)).isEqualTo("PUBLISHED");
			var adopt = CompletableFuture.runAsync(() -> execute(adopter, advanceAdoption(second)));
			assertWaiting(adopt);
			finalizer.commit();
			adopt.get(10, TimeUnit.SECONDS);
			adopter.commit();
		}
		assertThat(second.recommendations()).isEqualTo(1L);
	}

	// ---- 입력 고정(§2 운영 Bindings.prepare의 DB 부분) ----

	record Claimed(UUID company, UUID unit, UUID unitRevision, UUID parentRevision, UUID[] adoption, UUID job,
				   a509.sai42.analysis.worker.AnalysisItemClaimRepository.Claim claim) {}

	static Claimed claimed() {
		UUID company = UUID.randomUUID();
		jdbc.update("INSERT INTO companies(id,business_registration_no,company_status) VALUES(?,?,'ACTIVE')", company,
			String.format("%010d", Math.abs(company.getLeastSignificantBits() % 10_000_000_000L)));
		jdbc.update("""
			INSERT INTO company_profile_revisions(id,company_id,revision_no,schema_version,profile_status,profile_hash,
			    features_json,frozen_inputs_json,generation_policy_version,basis_at,finalized_at,change_reason,data_basis)
			VALUES(?,?,1,'v1','FINALIZED',?,'{"schema_version":1,"collection_state":{}}','{}','profile/v1',now(),now(),'TEST','COMPANY_SHARED')
			""", UUID.randomUUID(), company, "a".repeat(64));
		UUID parent = UUID.randomUUID(), parentRevision = UUID.randomUUID(), unit = UUID.randomUUID(), unitRevision = UUID.randomUUID();
		notice(parent, parentRevision, null, "FIX-" + parent);
		notice(unit, unitRevision, parentRevision, "FIX-" + parent);
		transition(parentRevision, 1, "{\"initial\":true}", QUALITY);
		transition(unitRevision, 1, "{\"initial\":true}", QUALITY);
		UUID[] adoption = adoption(parentRevision);
		UUID job = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO analysis_jobs(id,company_id,data_basis,trigger_type,application_context_json,application_context_hash,rules_version,requested_at)
			VALUES(?,?,'COMPANY_SHARED','ON_DEMAND_REQUESTED',fn_be3_normalize_application_context(?::jsonb),
			    fn_be3_application_context_hash(?::jsonb),'task-fit-v1',now())
			""", job, company, CONTEXT, CONTEXT);
		jdbc.update("INSERT INTO analysis_job_items(id,analysis_job_id,company_id,opportunity_id,data_basis,request_sequence) VALUES(?,?,?,?,'COMPANY_SHARED',1)",
			UUID.randomUUID(), job, company, unit);
		var claim = tx.execute(s -> claims.claim(100)).stream().filter(c -> c.jobId().equals(job)).findFirst().orElseThrow();
		return new Claimed(company, unit, unitRevision, parentRevision, adoption, job, claim);
	}

	static a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput portInput(Claimed c, String tasksStatus) {
		UUID review = jdbc.queryForObject("SELECT review_snapshot_id FROM notice_adoption_bundle WHERE id=?", UUID.class, c.adoption()[0]);
		var empty = new a509.sai42.analysis.input.NoticeFixedInputSource.Area(
			a509.sai42.analysis.input.NoticeFixedInputSource.AreaStatus.EMPTY_CONFIRMED, review);
		boolean ready = "READY_DATA".equals(tasksStatus);
		var tasksArea = ready ? new a509.sai42.analysis.input.NoticeFixedInputSource.Area(
			a509.sai42.analysis.input.NoticeFixedInputSource.AreaStatus.READY_DATA, null)
			: new a509.sai42.analysis.input.NoticeFixedInputSource.Area(
				a509.sai42.analysis.input.NoticeFixedInputSource.AreaStatus.valueOf(tasksStatus),
				"EMPTY_CONFIRMED".equals(tasksStatus) ? review : null);
		List<a509.sai42.analysis.input.NoticeFixedInputSource.CoreTask> tasks = ready ? List.of(
			new a509.sai42.analysis.input.NoticeFixedInputSource.CoreTask(c.adoption()[1], "A", null, null, null),
			new a509.sai42.analysis.input.NoticeFixedInputSource.CoreTask(c.adoption()[2], "B", null, null, null)) : List.of();
		List<a509.sai42.analysis.input.NoticeFixedInputSource.TaskWeight> weights = ready ? List.of(
			new a509.sai42.analysis.input.NoticeFixedInputSource.TaskWeight(c.adoption()[1], java.math.BigDecimal.ONE, "equal-weight/v1", "EQUAL"),
			new a509.sai42.analysis.input.NoticeFixedInputSource.TaskWeight(c.adoption()[2], java.math.BigDecimal.ONE, "equal-weight/v1", "EQUAL")) : List.of();
		return new a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput(c.parentRevision(), 1, c.adoption()[0], 1,
			"fixture-" + c.adoption()[0], empty, List.of(), empty, List.of(), List.of(), tasksArea, tasks, weights);
	}

	static final a509.sai42.analysis.worker.AnalysisInputFixingRepository.FixedVersions VERSIONS =
		new a509.sai42.analysis.worker.AnalysisInputFixingRepository.FixedVersions("v1", "fixture-model", "v1", "c".repeat(64));

	/**
	 * BE2 임시 자동 규칙에서 정상 0건 영역을 EMPTY_CONFIRMED로 정할 때(아직 결정 전, NOT_READY 안과 함께 검토 중) BE3가 받을 수 있는 모양:
	 * 세 영역 EMPTY_CONFIRMED + proofRef(S2), 과업 사유 NONE_FOUND(S3 없음). 입력 고정은 보류하지 않고 그 모양 그대로 남기며
	 * (최종화의 빈 과업 증명 재확인은 provenEmptyTasks 시험), 채택 규칙 버전도 함께 남긴다. 규칙 버전 값은 BE2 실제 이름을 쓴다(S2는 미정이라 비움).
	 */
	@Test void autoAdoptedEmptyAreasAreFixedWithNoneFoundAndRuleVersions() {
		var fixer = evidencedFixer(new NamedParameterJdbcTemplate(jdbc));
		Claimed c = claimed();
		var base = portInput(c, "EMPTY_CONFIRMED");
		UUID review = base.tasksArea().proofRef();
		var noneFound = new a509.sai42.analysis.input.NoticeFixedInputSource.Area(
			a509.sai42.analysis.input.NoticeFixedInputSource.AreaStatus.EMPTY_CONFIRMED, review,
			a509.sai42.analysis.input.NoticeFixedInputSource.TaskAreaReason.NONE_FOUND, null);
		var versions = new a509.sai42.analysis.input.NoticeFixedInputSource.RuleVersions("input-select-auto/v1", null, null, "equal-weight/v1");
		var input = new a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput(base.noticeVersionId(), base.revisionNo(), base.bundleId(), base.pointerSeq(),
			base.contentHash(), base.eligibilityArea(), List.of(), base.criteriaArea(), List.of(), List.of(), noneFound, List.of(), List.of(), versions);
		assertThat(input.ready()).as("EMPTY_CONFIRMED는 준비된 영역").isTrue();
		var draft = tx.execute(st -> fixer.fix(c.claim(), input, VERSIONS));
		assertThat(jdbc.queryForMap("""
			SELECT fixed_input_json#>>'{adoption,tasksArea,status}' status,fixed_input_json#>>'{adoption,tasksArea,reason}' reason,
			       fixed_input_json#>>'{adoption,tasksArea,proofRef}' proof,fixed_input_json#>'{adoption,tasksArea,taskSelectionId}' selection,
			       fixed_input_json#>>'{adoption,ruleVersions,inputSelection}' s1,fixed_input_json#>>'{adoption,ruleVersions,reviewAggregation}' s2,
			       fixed_input_json#>'{adoption,ruleVersions,coreTaskSelection}' s3,fixed_input_json#>>'{adoption,ruleVersions,weights}' s4,
			       target_item_ids_json::text targets
			FROM company_opportunity_analyses WHERE id=?""", draft.analysisId()))
			.containsEntry("status", "EMPTY_CONFIRMED").containsEntry("reason", "NONE_FOUND").containsEntry("proof", review.toString())
			.containsEntry("s1", "input-select-auto/v1").containsEntry("s2", null).containsEntry("s4", "equal-weight/v1").containsEntry("targets", "[]");
		assertThat(jdbc.queryForObject("SELECT fixed_input_json#>'{adoption,tasksArea,taskSelectionId}'='null'::jsonb AND fixed_input_json#>'{adoption,ruleVersions,coreTaskSelection}'='null'::jsonb FROM company_opportunity_analyses WHERE id=?",
			Boolean.class, draft.analysisId())).as("S3 없음").isTrue();
		// 규칙 버전이 없으면(이전 형식) 칸을 남기지 않는다
		Claimed old = claimed();
		var oldDraft = tx.execute(st -> fixer.fix(old.claim(), portInput(old, "READY_DATA"), VERSIONS));
		assertThat(jdbc.queryForObject("SELECT jsonb_exists(fixed_input_json->'adoption','ruleVersions') FROM company_opportunity_analyses WHERE id=?",
			Boolean.class, oldDraft.analysisId())).isFalse();
		// 규칙 버전 모양: 비어 있거나 허용하지 않는 문자는 거절, 전부 null이면 칸 자체를 null로
		assertThatThrownBy(() -> new a509.sai42.analysis.input.NoticeFixedInputSource.RuleVersions(" ", null, null, null))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new a509.sai42.analysis.input.NoticeFixedInputSource.RuleVersions(null, null, null, null))
			.isInstanceOf(IllegalArgumentException.class);
	}

	/** 테스트용 실행 구성(픽스처 분류·채점 구성 + 추출 단계). personnel 값만 바꿔 다른 체크섬을 만든다. */
	static a509.sai42.analysis.llm.api.ThreeStageAssessmentManifest fixtureManifest(String personnelPolicy) {
		var prompt = new a509.sai42.analysis.llm.config.AssessmentPromptRegistry().require(a509.sai42.analysis.llm.config.AssessmentPromptRegistry.THREE_STAGE_CLASSIFICATION);
		return new a509.sai42.analysis.llm.api.ThreeStageAssessmentManifest(new a509.sai42.analysis.llm.api.AssessmentExecutionManifest.ProviderStage("GMS",
			a509.sai42.analysis.llm.AssessmentFixtures.MODEL, prompt.name(), prompt.checksum(), prompt.responseSchemaVersion()),
			a509.sai42.analysis.llm.AssessmentFixtures.manifest(), personnelPolicy);
	}

	/**
	 * 운영 loadFixed(11-11): 입력 고정 때 유료 호출 식별자·실행 구성(101 fixed_input_json.execution)을 남기고, 그 값과 고정 채택만으로
	 * 3단계 요청을 다시 만든다. 재시도는 같은 식별자, 실행 구성이 바뀌면 유료 호출 전 보류, 다른 점유는 거절.
	 */
	@Test void loadFixedRebuildsTheRequestOnlyFromTheFixedExecutionIdentity() {
		var fixer = evidencedFixer(new NamedParameterJdbcTemplate(jdbc));
		Claimed c = claimed();
		var manifest = fixtureManifest(a509.sai42.analysis.input.PersonnelCountSelector.VERSION);
		var identity = a509.sai42.analysis.worker.AnalysisExecutionIdentity.forItem(c.claim().itemId(), c.claim().requestSequence(),
			"criteria-catalog-v1", "classification-policy-v1", "assessment-rubric-v1", manifest.checksum());
		var versions = new a509.sai42.analysis.worker.AnalysisInputFixingRepository.FixedVersions("v1", "fixture-model", "v1", "c".repeat(64), identity);
		var draft = tx.execute(st -> fixer.fix(c.claim(), portInput(c, "READY_DATA"), versions));
		assertThat(tx.execute(st -> fixer.fix(c.claim(), portInput(c, "READY_DATA"), versions)).analysisId()).as("재시도는 같은 초안").isEqualTo(draft.analysisId());
		assertThat(a509.sai42.analysis.worker.AnalysisExecutionIdentity.forItem(c.claim().itemId(), c.claim().requestSequence(),
			"criteria-catalog-v1", "classification-policy-v1", "assessment-rubric-v1", manifest.checksum())).as("요청 ID는 항목·순번으로 정해진다").isEqualTo(identity);

		var loader = new a509.sai42.analysis.worker.AnalysisFixedRequestLoader(new NamedParameterJdbcTemplate(jdbc), (catalog, policy, rubric) -> {
			assertThat(List.of(catalog, policy, rubric)).containsExactly("criteria-catalog-v1", "classification-policy-v1", "assessment-rubric-v1");
			return manifest;
		});
		var request = loader.load(c.claim(), draft);
		assertThat(request.analysisId()).isEqualTo(draft.analysisId());
		assertThat(request.companyId()).isEqualTo(c.company());
		assertThat(request.noticeVersionId()).isEqualTo(c.parentRevision());
		assertThat(request.bundleId()).isEqualTo(c.adoption()[0]);
		assertThat(request.pointerSeq()).isEqualTo(1L);
		assertThat(request.profileVersion()).isEqualTo(1L);
		assertThat(request.extractionRequestId()).isEqualTo(identity.extractionRequestId());
		assertThat(request.scoringRequestId()).isEqualTo(identity.scoringRequestId());
		assertThat(request.manifest().checksum()).isEqualTo(manifest.checksum());
		assertThat(loader.identity(draft)).isEqualTo(identity);

		// 배포로 실행 구성이 바뀌면 유료 호출 전에 보류
		var changed = new a509.sai42.analysis.worker.AnalysisFixedRequestLoader(new NamedParameterJdbcTemplate(jdbc), (catalog, policy, rubric) -> fixtureManifest("personnel-other"));
		assertThatThrownBy(() -> changed.load(c.claim(), draft)).hasMessageStartingWith("EXECUTION_CONFIGURATION_CHANGED");
		// 다른 점유는 이 초안을 읽을 수 없다
		Claimed other = claimed();
		assertThatThrownBy(() -> loader.load(other.claim(), draft)).isInstanceOf(IllegalStateException.class);
		// 실행 식별자 없이 고정한(이전 형식) 초안은 보류
		Claimed old = claimed();
		var oldDraft = tx.execute(st -> fixer.fix(old.claim(), portInput(old, "READY_DATA"), VERSIONS));
		assertThatThrownBy(() -> loader.load(old.claim(), oldDraft)).hasMessageStartingWith("EXECUTION_NOT_FIXED");
	}

	@Test void inputFixingCreatesTheDraftThatFinalizationPublishes() {
		var fixer = evidencedFixer(new NamedParameterJdbcTemplate(jdbc));
		Claimed c = claimed();
		var draft = tx.execute(s -> fixer.fix(c.claim(), portInput(c, "READY_DATA"), VERSIONS));
		var row = jdbc.queryForMap("""
			SELECT analysis_status,opportunity_revision_id,analysis_job_item_id,input_hash,target_item_ids_json::text AS targets,
			    fixed_input_json#>>'{adoption,bundleId}' AS bundle,fixed_input_json#>>'{adoption,tasksArea,status}' AS area,
			    start_quality_transition_id IS NOT NULL AS started FROM company_opportunity_analyses WHERE id=?""", draft.analysisId());
		assertThat(row).containsEntry("analysis_status", "RUNNING").containsEntry("opportunity_revision_id", c.unitRevision())
			.containsEntry("analysis_job_item_id", c.claim().itemId()).containsEntry("input_hash", "c".repeat(64))
			.containsEntry("bundle", c.adoption()[0].toString()).containsEntry("area", "READY_DATA").containsEntry("started", true);
		assertThat(row.get("targets").toString()).contains(c.adoption()[1].toString(), c.adoption()[2].toString());
		// 같은 점유·같은 고정 값의 재시도는 같은 초안
		assertThat(tx.execute(s -> fixer.fix(c.claim(), portInput(c, "READY_DATA"), VERSIONS)).analysisId()).isEqualTo(draft.analysisId());

		// 결과 저장 TX → 별도 최종화 TX
		UUID transitionId = jdbc.queryForObject("SELECT start_quality_transition_id FROM company_opportunity_analyses WHERE id=?", UUID.class, draft.analysisId());
		tx.executeWithoutResult(s -> {
			for (UUID task : List.of(c.adoption()[1], c.adoption()[2]))
				jdbc.update("""
					INSERT INTO requirement_results(id,analysis_id,requirement_id,relevance_status,reason_text,missing_information_json,
					    input_refs_json,policy_version) VALUES(?,?,?,'NO_EVIDENCE','fixture','[]','[]','v1')""", UUID.randomUUID(), draft.analysisId(), task);
			jdbc.update("""
				UPDATE company_opportunity_analyses SET final_quality_transition_id=?,quality_decision_json=?::jsonb,model_output_json='{}',
				    eligibility_summary='SOURCE_REVIEW_REQUIRED',task_fit_summary='UNDETERMINED',recommendation_group='ENRICHMENT_REQUIRED',
				    primary_reason='FIXTURE',result_summary_json=?::jsonb,decision_basis_at=now() WHERE id=?""",
				transitionId, DECISION, SUMMARY, draft.analysisId());
		});
		assertThat(jdbc.queryForObject(FINALIZE, String.class, draft.analysisId(), UUID.randomUUID(), UUID.randomUUID(),
			"analysis:" + draft.analysisId() + ":1")).isEqualTo("PUBLISHED");
		assertThat(jdbc.queryForObject("SELECT item_status FROM analysis_job_items WHERE id=?", String.class, c.claim().itemId())).isEqualTo("SUCCEEDED");
	}

	@Test void inputFixingHoldsBeforePaidStagesAndRefusesALostClaim() {
		var fixer = evidencedFixer(new NamedParameterJdbcTemplate(jdbc));
		// 증명된 빈 과업은 보류하지 않고, 사유·S3를 최종화가 다시 볼 수 있게 고정한다
		Claimed empty = claimed();
		var emptyDraft = tx.execute(s -> fixer.fix(empty.claim(), portInput(empty, "EMPTY_CONFIRMED"), VERSIONS));
		assertThat(jdbc.queryForMap("""
			SELECT fixed_input_json#>>'{adoption,tasksArea,status}' AS status, fixed_input_json#>>'{adoption,tasksArea,proofRef}' AS proof,
			    target_item_ids_json::text AS targets FROM company_opportunity_analyses WHERE id=?""", emptyDraft.analysisId()))
			.containsEntry("status", "EMPTY_CONFIRMED").containsEntry("targets", "[]")
			.containsEntry("proof", jdbc.queryForObject("SELECT review_snapshot_id::text FROM notice_adoption_bundle WHERE id=?", String.class, empty.adoption()[0]));
		Claimed notReady = claimed();
		assertThatThrownBy(() -> tx.execute(s -> fixer.fix(notReady.claim(), portInput(notReady, "NOT_READY"), VERSIONS)))
			.isInstanceOf(a509.sai42.analysis.llm.api.AssessmentFailure.class).hasMessageStartingWith("INPUT_NOT_READY: tasks");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM company_opportunity_analyses WHERE analysis_job_item_id=?",
			Long.class, notReady.claim().itemId())).isZero();

		Claimed downgraded = claimed();
		jdbc.update("UPDATE opportunity_revision SET overall_status='BLOCKED',quality_state_json=?::jsonb WHERE id=?", REJECTED, downgraded.unitRevision());
		assertThatThrownBy(() -> tx.execute(s -> fixer.fix(downgraded.claim(), portInput(downgraded, "READY_DATA"), VERSIONS)))
			.hasMessageStartingWith("QUALITY_NOT_ALLOWED");

		Claimed lost = claimed();
		var stale = new a509.sai42.analysis.worker.AnalysisItemClaimRepository.Claim(lost.claim().itemId(), lost.claim().jobId(),
			lost.claim().companyId(), lost.claim().noticeId(), lost.claim().basis(), lost.claim().profileVersion(),
			lost.claim().noticeVersionNo(), lost.claim().requestSequence(), lost.claim().attempt() + 1, lost.claim().contextJson(),
			lost.claim().rulesVersion());
		assertThatThrownBy(() -> tx.execute(s -> fixer.fix(stale, portInput(lost, "READY_DATA"), VERSIONS)))
			.isInstanceOf(IllegalStateException.class).hasMessageContaining("no longer owned");

		Claimed other = claimed();
		var otherVersions = new a509.sai42.analysis.worker.AnalysisInputFixingRepository.FixedVersions("v1", "other-model", "v1", "c".repeat(64));
		tx.execute(s -> fixer.fix(other.claim(), portInput(other, "READY_DATA"), VERSIONS));
		assertThatThrownBy(() -> tx.execute(s -> fixer.fix(other.claim(), portInput(other, "READY_DATA"), otherVersions)))
			.hasMessageContaining("other fixed versions");
	}

	/** 체크리스트 §3(11-09): 정형값(면허·지역) 판정 출처를 입력 고정에 남긴다. 신청 단위는 부모 003 출처, 확정 전은 보류. */
	@Test void inputFixingPinsTheStructuredLimitSourceOfTheAnalysedVersion() {
		var fixer = evidencedFixer(new NamedParameterJdbcTemplate(jdbc));
		var port = org.mockito.Mockito.mock(a509.sai42.analysis.input.NoticeStructuredLimitSource.class);
		Claimed c = claimed();
		org.mockito.Mockito.doReturn(limits(c.unitRevision(), c.parentRevision(), "a".repeat(64)))
			.when(port).findStructuredLimits(c.unitRevision());
		var draft = tx.execute(s -> fixer.fix(c.claim(), portInput(c, "READY_DATA"), port, VERSIONS));
		assertThat(jdbc.queryForMap("""
			SELECT fixed_input_json#>>'{structuredLimits,noticeVersionId}' AS notice, fixed_input_json#>>'{structuredLimits,sourceVersionId}' AS source,
			    fixed_input_json#>>'{structuredLimits,license,status}' AS license, fixed_input_json#>>'{structuredLimits,license,contentSha256}' AS sha,
			    fixed_input_json#>>'{structuredLimits,region,status}' AS region, fixed_input_json#>'{structuredLimits,region,contentSha256}' AS region_sha,
			    fixed_input_json#>>'{adoption,bundleId}' AS bundle FROM company_opportunity_analyses WHERE id=?""", draft.analysisId()))
			.containsEntry("notice", c.unitRevision().toString()).containsEntry("source", c.parentRevision().toString())
			.containsEntry("license", "COLLECTED").containsEntry("sha", "a".repeat(64)).containsEntry("region", "EMPTY")
			.containsEntry("bundle", c.adoption()[0].toString());
		assertThat(jdbc.queryForObject("SELECT fixed_input_json#>'{structuredLimits,region,contentSha256}' = 'null'::jsonb FROM company_opportunity_analyses WHERE id=?",
			Boolean.class, draft.analysisId())).isTrue();
		// 같은 출처의 재시도는 같은 초안, 출처가 바뀌면(백필 등) 기존 초안을 이어 쓰지 않는다
		assertThat(tx.execute(s -> fixer.fix(c.claim(), portInput(c, "READY_DATA"), port, VERSIONS)).analysisId()).isEqualTo(draft.analysisId());
		org.mockito.Mockito.doReturn(limits(c.unitRevision(), c.parentRevision(), "b".repeat(64)))
			.when(port).findStructuredLimits(c.unitRevision());
		assertThatThrownBy(() -> tx.execute(s -> fixer.fix(c.claim(), portInput(c, "READY_DATA"), port, VERSIONS)))
			.isInstanceOf(IllegalStateException.class).hasMessageContaining("other structured limit sources");

		// 확정 전(409)은 초안 없이 유료 단계 전 보류
		Claimed draftNotice = claimed();
		org.mockito.Mockito.doThrow(new a509.sai42.common.exception.BusinessException(a509.sai42.common.exception.CommonErrorCode.STATE_CONFLICT))
			.when(port).findStructuredLimits(draftNotice.unitRevision());
		assertThatThrownBy(() -> tx.execute(s -> fixer.fix(draftNotice.claim(), portInput(draftNotice, "READY_DATA"), port, VERSIONS)))
			.isInstanceOf(a509.sai42.analysis.llm.api.AssessmentFailure.class).hasMessageStartingWith("STRUCTURED_LIMITS_NOT_FINALIZED");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM company_opportunity_analyses WHERE analysis_job_item_id=?",
			Long.class, draftNotice.claim().itemId())).isZero();

		// 없는 버전(404)·다른 버전 응답·부모가 아닌 출처는 정합성 오류
		Claimed missing = claimed();
		org.mockito.Mockito.doThrow(new a509.sai42.common.exception.BusinessException(a509.sai42.common.exception.CommonErrorCode.RESOURCE_NOT_FOUND))
			.when(port).findStructuredLimits(missing.unitRevision());
		assertThatThrownBy(() -> tx.execute(s -> fixer.fix(missing.claim(), portInput(missing, "READY_DATA"), port, VERSIONS)))
			.isInstanceOf(IllegalStateException.class).hasMessageContaining("RESOURCE_NOT_FOUND");
		Claimed foreign = claimed();
		org.mockito.Mockito.doReturn(limits(UUID.randomUUID(), foreign.parentRevision(), "a".repeat(64)))
			.when(port).findStructuredLimits(foreign.unitRevision());
		assertThatThrownBy(() -> tx.execute(s -> fixer.fix(foreign.claim(), portInput(foreign, "READY_DATA"), port, VERSIONS)))
			.isInstanceOf(IllegalStateException.class).hasMessageContaining("another notice version");
		Claimed selfSourced = claimed();
		org.mockito.Mockito.doReturn(limits(selfSourced.unitRevision(), selfSourced.unitRevision(), "a".repeat(64)))
			.when(port).findStructuredLimits(selfSourced.unitRevision());
		assertThatThrownBy(() -> tx.execute(s -> fixer.fix(selfSourced.claim(), portInput(selfSourced, "READY_DATA"), port, VERSIONS)))
			.isInstanceOf(IllegalStateException.class).hasMessageContaining("unexpected source version");
	}

	static a509.sai42.analysis.input.NoticeStructuredLimitSource.StructuredLimits limits(UUID notice, UUID source, String licenseSha) {
		return new a509.sai42.analysis.input.NoticeStructuredLimitSource.StructuredLimits(notice, source,
			new a509.sai42.analysis.input.NoticeStructuredLimitSource.License(
				a509.sai42.analysis.input.NoticeStructuredLimitSource.Status.COLLECTED, licenseSha, List.of()),
			new a509.sai42.analysis.input.NoticeStructuredLimitSource.Region(
				a509.sai42.analysis.input.NoticeStructuredLimitSource.Status.EMPTY, null, List.of()));
	}

	// ---- 근거 철회·관리자 변경 재확인 보류(§4, V202611081100_03) ----

	/** 보완 항목(050) 근거 하나를 프로필에 넣고 대표A 결과의 근거로 연결한다. [작성자, 보완 항목 item_id, 회사 근거] */
	static UUID[] withSupplementEvidence(Scenario s) {
		UUID user = UUID.randomUUID(), supplement = UUID.randomUUID(), item = UUID.randomUUID(), evidence = UUID.randomUUID(),
			profileEvidence = UUID.randomUUID();
		UUID profile = jdbc.queryForObject("SELECT company_profile_revision_id FROM company_opportunity_analyses WHERE id=?", UUID.class, s.analysis());
		UUID result = jdbc.queryForObject("SELECT id FROM requirement_results WHERE analysis_id=? AND requirement_id=?", UUID.class, s.analysis(), s.taskA());
		jdbc.update("""
			INSERT INTO users(id,email_normalized,email_domain,display_name,password_hash,service_role,account_status,email_verified_at)
			VALUES(?,?,'example.test','Fixture','not-a-password','USER','ACTIVE',now())""", user, user + "@example.test");
		jdbc.update("""
			INSERT INTO user_supplements(id,company_id,author_user_id,field_code,value_json,scope_json,supplement_type,verification_status,
			    submitted_at,item_id,item_version,item_status)
			VALUES(?,?,?,'annualRevenue','100','{}','DIRECT_INPUT','UNVERIFIED',now(),?,1,'ACTIVE')""", supplement, s.company(), user, item);
		jdbc.update("""
			INSERT INTO company_evidence(id,company_id,user_supplement_id,evidence_type,title,structured_value_json,verification_status,
			    content_hash,availability_status) VALUES(?,?,?,'FINANCIAL','Fixture','{}','UNVERIFIED',?,'AVAILABLE')""",
			evidence, s.company(), supplement, "e".repeat(64));
		jdbc.update("""
			INSERT INTO company_profile_revision_evidence(id,company_profile_revision_id,company_evidence_id,evidence_role,included_reason,evidence_hash)
			VALUES(?,?,?,'GENERAL','TEST',?)""", profileEvidence, profile, evidence, "e".repeat(64));
		jdbc.update("""
			INSERT INTO analysis_evidence_links(id,analysis_id,company_profile_revision_evidence_id,requirement_result_id,evidence_role,reason_text)
			VALUES(?,?,?,?,'SUPPORTING','fixture')""", UUID.randomUUID(), s.analysis(), profileEvidence, result);
		return new UUID[] {user, item, evidence};
	}

	/** BE1 관리자 이의제기 인정 TX의 보류 생성 부분: 기업 행 잠금 → 보류(PENDING). */
	static String holdItem(Scenario s, UUID[] evidence) {
		UUID request = UUID.randomUUID();
		return """
			INSERT INTO company_affiliation_requests(id,company_id,requester_user_id,request_type,method,status,homepage_source,
			    verification_basis_json,verification_policy_version,submitted_documents_json,submitted_at)
			VALUES('%1$s','%2$s','%3$s','ADMIN_CLAIM','MANUAL','OPERATOR_REVIEW_PENDING','G2B','{}','v1','[]',now());
			SELECT id FROM companies WHERE id='%2$s' FOR UPDATE;
			INSERT INTO company_admin_change_reviews(id,company_id,affiliation_request_id,target_type,target_id,previous_author_user_id,status)
			VALUES('%4$s','%2$s','%1$s','PROFILE_ITEM','%5$s','%3$s','PENDING');
			""".formatted(request, s.company(), evidence[0], UUID.randomUUID(), evidence[1]);
	}

	@Test void heldOrWithdrawnEvidenceIsNotPublishedAndAKeptHoldIsUsableAgain() {
		Scenario usable = scenario();
		withSupplementEvidence(usable);
		assertThat(usable.finalize("analysis:" + usable.analysis() + ":1")).isEqualTo("PUBLISHED");

		Scenario withdrawn = scenario();
		UUID[] gone = withSupplementEvidence(withdrawn);
		jdbc.update("UPDATE company_evidence SET availability_status='WITHDRAWN' WHERE id=?", gone[2]);
		assertRejected(withdrawn, "evidence is unavailable");

		Scenario held = scenario();
		UUID[] evidence = withSupplementEvidence(held);
		jdbc.execute(holdItem(held, evidence));
		assertRejected(held, "evidence is unavailable");
		// 새 관리자가 유지하면 다시 쓸 수 있다
		jdbc.update("""
			UPDATE company_admin_change_reviews SET status='KEPT',decided_by_user_id=previous_author_user_id,decided_at=now()
			WHERE company_id=? AND status='PENDING'""", held.company());
		assertThat(held.finalize("analysis:" + held.analysis() + ":1")).isEqualTo("PUBLISHED");
	}

	@Test void finalizationWaitsForAnOpenAdminChangeHoldAndThenRefusesTheHeldEvidence() throws Exception {
		Scenario s = scenario();
		UUID[] evidence = withSupplementEvidence(s);
		try (Connection be1 = connect(); Connection finalizer = connect()) {
			be1.setAutoCommit(false);
			finalizer.setAutoCommit(false);
			execute(be1, holdItem(s, evidence));
			var publish = CompletableFuture.supplyAsync(() -> call(finalizer, s));
			assertWaiting(publish);
			be1.commit();
			assertThatThrownBy(() -> publish.get(10, TimeUnit.SECONDS)).hasMessageContaining("evidence is unavailable");
			finalizer.rollback();
		}
		assertThat(s.recommendations()).isZero();
	}

	/**
	 * BE1 관리자 이의제기 인정 TX의 앞부분(AdminClaimAcceptanceService): 옛 관리자 연결을 대상으로 BE3 무효화를 먼저 부른다.
	 * 옛 관리자가 입력한 보완 항목을 근거로 이미 게시된 추천은 내려가고, 다른 회원 근거로 게시된 추천은 그대로다.
	 */
	@Test void adminAuthorityRevocationTakesDownPublicationsBuiltOnThePreviousAdminsInput() {
		Scenario oldAdmins = scenario();
		UUID[] evidence = withSupplementEvidence(oldAdmins);
		assertThat(oldAdmins.finalize("analysis:" + oldAdmins.analysis() + ":1")).isEqualTo("PUBLISHED");
		UUID member = UUID.randomUUID();
		jdbc.update("INSERT INTO company_members(id,user_id,company_id,company_role,connection_status) VALUES(?,?,?,'ADMIN_CANDIDATE','AFFILIATION_IN_PROGRESS')",
			member, evidence[0], oldAdmins.company());
		// 다른 기업·다른 작성자 근거로 게시된 추천은 대상이 아니다
		Scenario othersInput = scenario();
		withSupplementEvidence(othersInput);
		assertThat(othersInput.finalize("analysis:" + othersInput.analysis() + ":1")).isEqualTo("PUBLISHED");

		UUID invalidation = UUID.randomUUID();
		Integer count = jdbc.queryForObject("SELECT sp_invalidate_analyses(?,'ADMIN_AUTHORITY_REVOKED','COMPANY_MEMBER',?,?,'BE1',now())",
			Integer.class, invalidation, member.toString(), oldAdmins.company());
		assertThat(count).isEqualTo(1);
		assertThat(jdbc.queryForMap("SELECT publication_status,block_reason FROM current_recommendations WHERE analysis_id=?", oldAdmins.analysis()))
			.containsEntry("publication_status", "BLOCKED").containsEntry("block_reason", "ADMIN_AUTHORITY_REVOKED");
		assertThat(jdbc.queryForObject("SELECT current_validity FROM company_opportunity_analyses WHERE id=?", String.class, oldAdmins.analysis()))
			.isEqualTo("INVALIDATED");
		assertThat(jdbc.queryForObject("SELECT publication_status FROM current_recommendations WHERE analysis_id=?", String.class,
			othersInput.analysis())).isEqualTo("VISIBLE");
		// 같은 요청 재전달은 같은 결과
		assertThat(jdbc.queryForObject("SELECT sp_invalidate_analyses(?,'ADMIN_AUTHORITY_REVOKED','COMPANY_MEMBER',?,?,'BE1',?)",
			Integer.class, invalidation, member.toString(), oldAdmins.company(),
			jdbc.queryForObject("SELECT occurred_at FROM analysis_invalidations WHERE id=?", java.sql.Timestamp.class, invalidation))).isEqualTo(1);
	}

	/**
	 * 잠금 순서(11-10 BE1 합의, V202611102220_03): BE1 최초 관리자 확정처럼 기업 행을 먼저 잠근 트랜잭션이 회사 범위 무효화를 불러도
	 * 공고를 잠그지 않는다. BE2 공고 정정이 공고를 FOR UPDATE로 잡고 기업을 기다리는 중이어도 교착하지 않는다.
	 * 공고 대상(NOTICE) 무효화는 지금처럼 공고를 잠그므로 같은 상황에서 기다린다.
	 */
	@Test void companyScopedInvalidationAfterTheCompanyLockDoesNotWaitForNoticeLocks() throws Exception {
		Scenario s = scenario();
		UUID[] evidence = withSupplementEvidence(s);
		assertThat(s.finalize("analysis:" + s.analysis() + ":1")).isEqualTo("PUBLISHED");
		UUID member = UUID.randomUUID();
		jdbc.update("INSERT INTO company_members(id,user_id,company_id,company_role,connection_status) VALUES(?,?,?,'ADMIN_CANDIDATE','AFFILIATION_IN_PROGRESS')",
			member, evidence[0], s.company());
		UUID opportunity = jdbc.queryForObject("SELECT r.opportunity_id FROM company_opportunity_analyses a JOIN opportunity_revision r ON r.id=a.opportunity_revision_id WHERE a.id=?",
			UUID.class, s.analysis());
		try (Connection notice = connect(); Connection admin = connect()) {
			notice.setAutoCommit(false); admin.setAutoCommit(false);
			// BE2 공고 정정: 공고를 먼저 잡는다
			try (var lock = notice.prepareStatement("SELECT id FROM opportunity WHERE id=? FOR UPDATE")) { lock.setObject(1, opportunity); lock.executeQuery(); }
			try (var st = admin.createStatement()) { st.execute("SET LOCAL lock_timeout='2s'"); }
			// BE1 최초 관리자 확정: 기업 행을 먼저 잡고 회사 범위 무효화를 부른다
			try (var lock = admin.prepareStatement("SELECT id FROM companies WHERE id=? FOR UPDATE")) { lock.setObject(1, s.company()); lock.executeQuery(); }
			try (var call = admin.prepareStatement("SELECT sp_invalidate_analyses(?,'ADMIN_AUTHORITY_REVOKED','COMPANY_MEMBER',?,?,'BE1',now())")) {
				call.setObject(1, UUID.randomUUID()); call.setString(2, member.toString()); call.setObject(3, s.company());
				var rs = call.executeQuery(); rs.next();
				assertThat(rs.getInt(1)).as("공고 잠금을 기다리지 않고 끝난다").isEqualTo(1);
			}
			admin.rollback();
			// 공고 대상 무효화는 공고를 잠그므로 같은 상황에서 기다린다(잠금 시간 초과)
			try (var st = admin.createStatement()) { st.execute("SET LOCAL lock_timeout='500ms'"); }
			try (var call = admin.prepareStatement("SELECT sp_invalidate_analyses(?,'NOTICE_CANCELLED','NOTICE',?,NULL,'BE2',now(),NULL)")) {
				call.setObject(1, UUID.randomUUID()); call.setString(2, opportunity.toString());
				assertThatThrownBy(call::executeQuery).hasMessageContaining("lock timeout");
			}
			admin.rollback();
			notice.rollback();
		}
	}

	/** 문서 근거 연결(company_document_evidence_links)로만 이어진 근거. [업로더, 문서, 프로필 근거] */
	static UUID[] withDocumentLinkEvidence(Scenario s) {
		UUID user = UUID.randomUUID(), document = UUID.randomUUID(), evidence = UUID.randomUUID(), profileEvidence = UUID.randomUUID();
		UUID profile = jdbc.queryForObject("SELECT company_profile_revision_id FROM company_opportunity_analyses WHERE id=?", UUID.class, s.analysis());
		UUID result = jdbc.queryForObject("SELECT id FROM requirement_results WHERE analysis_id=? AND requirement_id=?", UUID.class, s.analysis(), s.taskA());
		jdbc.update("""
			INSERT INTO users(id,email_normalized,email_domain,display_name,password_hash,service_role,account_status,email_verified_at)
			VALUES(?,?,'example.test','Fixture','not-a-password','USER','ACTIVE',now())""", user, user + "@example.test");
		jdbc.update("""
			INSERT INTO company_documents(id,company_id,uploaded_by_user_id,document_type,original_name,uploaded_at,document_status)
			VALUES(?,?,?,'OTHER','old-admin.pdf',now(),'UPLOADED')""", document, s.company(), user);
		// 근거 원천은 다른 회원의 직접 입력(문서 확인 경로 아님). 옛 관리자 문서와는 문서 근거 연결로만 이어진다
		UUID author = UUID.randomUUID(), supplement = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO users(id,email_normalized,email_domain,display_name,password_hash,service_role,account_status,email_verified_at)
			VALUES(?,?,'example.test','Author','not-a-password','USER','ACTIVE',now())""", author, author + "@example.test");
		jdbc.update("""
			INSERT INTO user_supplements(id,company_id,author_user_id,field_code,value_json,scope_json,supplement_type,verification_status,
			    submitted_at,item_id,item_version,item_status)
			VALUES(?,?,?,'annualRevenue','100','{}','DIRECT_INPUT','UNVERIFIED',now(),?,1,'ACTIVE')""", supplement, s.company(), author, UUID.randomUUID());
		jdbc.update("""
			INSERT INTO company_evidence(id,company_id,user_supplement_id,evidence_type,title,structured_value_json,verification_status,
			    content_hash,availability_status) VALUES(?,?,?,'FINANCIAL','Linked document','{}','UNVERIFIED',?,'AVAILABLE')""",
			evidence, s.company(), supplement, "d".repeat(64));
		jdbc.update("""
			INSERT INTO company_document_evidence_links(company_document_id,company_evidence_id,link_role,link_status,linked_at)
			VALUES(?,?,'SOURCE_DOCUMENT','ACTIVE',now())""", document, evidence);
		jdbc.update("""
			INSERT INTO company_profile_revision_evidence(id,company_profile_revision_id,company_evidence_id,evidence_role,included_reason,evidence_hash)
			VALUES(?,?,?,'GENERAL','TEST',?)""", profileEvidence, profile, evidence, "d".repeat(64));
		jdbc.update("""
			INSERT INTO analysis_evidence_links(id,analysis_id,company_profile_revision_evidence_id,requirement_result_id,evidence_role,reason_text)
			VALUES(?,?,?,?,'SUPPORTING','fixture')""", UUID.randomUUID(), s.analysis(), profileEvidence, result);
		return new UUID[] {user, document, profileEvidence};
	}

	/** V202611081200_03: 문서 근거 연결로만 이어진 근거도 문서 보류·회원 무효화 대상이다. */
	@Test void documentLinkedEvidenceFollowsDocumentHoldsAndMemberRevocation() {
		Scenario held = scenario();
		UUID[] linked = withDocumentLinkEvidence(held);
		UUID request = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO company_affiliation_requests(id,company_id,requester_user_id,request_type,method,status,homepage_source,
			    verification_basis_json,verification_policy_version,submitted_documents_json,submitted_at)
			VALUES(?,?,?,'ADMIN_CLAIM','MANUAL','OPERATOR_REVIEW_PENDING','G2B','{}','v1','[]',now())""", request, held.company(), linked[0]);
		jdbc.update("""
			INSERT INTO company_admin_change_reviews(id,company_id,affiliation_request_id,target_type,target_id,previous_author_user_id,status)
			VALUES(?,?,?,'DOCUMENT',?,?,'PENDING')""", UUID.randomUUID(), held.company(), request, linked[1], linked[0]);
		assertRejected(held, "evidence is unavailable");

		Scenario published = scenario();
		UUID[] uploaded = withDocumentLinkEvidence(published);
		assertThat(published.finalize("analysis:" + published.analysis() + ":1")).isEqualTo("PUBLISHED");
		UUID member = UUID.randomUUID();
		jdbc.update("INSERT INTO company_members(id,user_id,company_id,company_role,connection_status) VALUES(?,?,?,'ADMIN_CANDIDATE','AFFILIATION_IN_PROGRESS')",
			member, uploaded[0], published.company());
		assertThat(jdbc.queryForObject("SELECT sp_invalidate_analyses(?,'ADMIN_AUTHORITY_REVOKED','COMPANY_MEMBER',?,?,'BE1',now())",
			Integer.class, UUID.randomUUID(), member.toString(), published.company())).isEqualTo(1);
		assertThat(jdbc.queryForObject("SELECT publication_status FROM current_recommendations WHERE analysis_id=?", String.class,
			published.analysis())).isEqualTo("BLOCKED");
	}

	// ---- 권한 ----

	@Test void finalizationStaysClosedToTheAppRoleAndOpensOnlyThroughTheConfigurator() throws Exception {
		String sp = "public.sp_finalize_analysis(uuid,uuid,uuid,text)", check = "public.fn_be3_check_finalization_inputs(uuid)";
		assertThat(jdbc.queryForObject("SELECT has_function_privilege('sai42_app',?,'EXECUTE')", Boolean.class, sp)).isFalse();
		assertThat(jdbc.queryForObject("SELECT has_function_privilege('sai42_app',?,'EXECUTE')", Boolean.class, check)).isFalse();
		try (var c = connect(); var st = c.createStatement()) {
			st.execute("CREATE ROLE fin_runtime NOLOGIN");
			try {
				st.execute("SELECT sp_configure_be3_runtime_role('fin_runtime')");
				assertThat(jdbc.queryForObject("SELECT has_function_privilege('fin_runtime',?,'EXECUTE')", Boolean.class, sp)).isTrue();
				assertThat(jdbc.queryForObject("SELECT has_function_privilege('fin_runtime',?,'EXECUTE')", Boolean.class, check)).isFalse();
				assertThat(jdbc.queryForObject("SELECT has_table_privilege('fin_runtime','public.current_recommendations','INSERT')", Boolean.class)).isFalse();
				assertThat(jdbc.queryForObject("SELECT has_table_privilege('fin_runtime','public.recommendation_changes','INSERT')", Boolean.class)).isFalse();
			} finally {
				st.execute("DROP OWNED BY fin_runtime");
				st.execute("DROP ROLE fin_runtime");
			}
		}
	}

	// ---- 도우미 ----

	static String call(Connection c, Scenario s) {
		try (var st = c.prepareStatement(FINALIZE)) {
			st.setObject(1, s.analysis());
			st.setObject(2, UUID.randomUUID());
			st.setObject(3, UUID.randomUUID());
			st.setString(4, "analysis:" + s.analysis() + ":1");
			try (var r = st.executeQuery()) {
				r.next();
				return r.getString(1);
			}
		} catch (SQLException e) {
			throw new IllegalStateException(e.getMessage(), e);
		}
	}

	static void execute(Connection c, String sql) {
		try (var st = c.createStatement()) {
			st.execute(sql);
		} catch (SQLException e) {
			throw new IllegalStateException(e.getMessage(), e);
		}
	}

	/** 다른 TX의 잠금 때문에 끝나지 못하고 기다리는지 본다. */
	static void assertWaiting(CompletableFuture<?> pending) throws Exception {
		Thread.sleep(700);
		assertThat(pending).isNotDone();
		assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type='Lock'", Long.class)).isPositive();
	}

	// ---- §2 재시작 복구(V202611091300_03, 11-09): 111 점유 토큰·lease·만료 재큐잉 ----

	static final String REQUEUE = "SELECT sp_be3_requeue_expired_analysis_item(?::uuid,?,?,0,300)";

	static AnalysisItemClaimRepository.Claim currentClaim(Scenario s) {
		return jdbc.queryForObject("""
			SELECT i.*,j.application_context_json::text context,j.rules_version FROM analysis_job_items i
			JOIN analysis_jobs j ON j.id=i.analysis_job_id WHERE i.id=?""", (r, n) -> new AnalysisItemClaimRepository.Claim(
			r.getObject("id", UUID.class), r.getObject("analysis_job_id", UUID.class), r.getObject("company_id", UUID.class),
			r.getObject("opportunity_id", UUID.class), DataBasis.valueOf(r.getString("data_basis")), r.getObject("target_profile_version", Long.class),
			r.getObject("target_notice_version_no", Long.class), r.getLong("request_sequence"), r.getInt("attempt_count"),
			r.getString("context"), r.getString("rules_version"), r.getObject("claim_token", UUID.class)), s.item());
	}

	/** 테스트 전용: 시간 경과 대신 트리거를 끄고 lease만 과거로 돌린다(가드는 lease 단축을 막는다). */
	static void expireLease(UUID item) {
		tx.executeWithoutResult(st -> {
			jdbc.execute("SET LOCAL session_replication_role = replica");
			jdbc.update("UPDATE analysis_job_items SET lease_expires_at=clock_timestamp()-interval '1 second' WHERE id=?", item);
		});
	}

	static String requeue(UUID item, int attempt, int maxAttempts) {
		return jdbc.queryForObject(REQUEUE, String.class, item, attempt, maxAttempts);
	}

	@Test void expiredClaimIsRequeuedOnceAndTheOldGenerationCanNoLongerHeartbeatOrClose() {
		var s = scenario();
		var old = currentClaim(s);
		assertThat(old.claimToken()).isNotNull();
		assertThat(claims.extendLease(old, 300)).isTrue();
		assertThat(requeue(s.item(), old.attempt(), 3)).isEqualTo("LEASE_ACTIVE");

		expireLease(s.item());
		assertThat(claims.extendLease(old, 300)).as("만료된 lease는 되살릴 수 없다").isFalse();
		assertThat(requeue(s.item(), old.attempt() + 1, 3)).isEqualTo("STALE");
		assertThat(requeue(s.item(), old.attempt(), 3)).isEqualTo("REQUEUED");
		assertThat(jdbc.queryForMap("SELECT item_status,attempt_count,claim_token,lease_expires_at FROM analysis_job_items WHERE id=?", s.item()))
			.containsEntry("item_status", "QUEUED").containsEntry("attempt_count", old.attempt())
			.containsEntry("claim_token", null).containsEntry("lease_expires_at", null);
		assertThat(s.analysisRow().get("analysis_status")).as("101 초안은 다음 세대가 이어 쓴다").isEqualTo("RUNNING");
		assertThat(requeue(s.item(), old.attempt(), 3)).isEqualTo("STALE");

		var next = tx.execute(st -> claims.claim(100)).stream().filter(c -> c.itemId().equals(s.item())).findFirst().orElseThrow();
		assertThat(next.attempt()).isEqualTo(old.attempt() + 1);
		assertThat(next.claimToken()).isNotNull().isNotEqualTo(old.claimToken());
		assertThat(claims.extendLease(old, 300)).isFalse();
		var outcomes = new a509.sai42.analysis.worker.AnalysisItemOutcomeRepository(new NamedParameterJdbcTemplate(jdbc.getDataSource()));
		Boolean closedByOld = tx.execute(st -> outcomes.fail(old, new a509.sai42.analysis.worker.AnalysisItemOutcomeRepository.Failure("OLD_WORKER", null)));
		assertThat(closedByOld).as("구세대 워커는 항목을 닫을 수 없다").isFalse();
		assertThat(claims.extendLease(next, 300)).isTrue();
		assertThat(s.finalize("recovered-" + s.item())).isEqualTo("PUBLISHED");
		assertThat(jdbc.queryForObject("SELECT item_status FROM analysis_job_items WHERE id=?", String.class, s.item())).isEqualTo("SUCCEEDED");
		assertThat(jdbc.queryForObject("SELECT claim_token IS NULL AND lease_expires_at IS NULL FROM analysis_job_items WHERE id=?", Boolean.class, s.item())).isTrue();
	}

	@Test void inFlightOrUnknownPaidCallsHoldTheItemInsteadOfRequeueing() throws Exception {
		var s = scenario();
		var claim = currentClaim(s);
		configureLlmBudget();
		var commands = new a509.sai42.analysis.llm.persistence.LlmLedgerCommands(jdbc);
		var attempt = new a509.sai42.analysis.llm.persistence.LlmLedgerCommands.Attempt(UUID.randomUUID(), 1);
		// 시나리오는 결과 저장(model_output '{}')까지 마친 101이다. 원장 등록 전 상태(유료 호출 진행 중)로 되돌린다(테스트 전용)
		tx.executeWithoutResult(st -> {
			jdbc.execute("SET LOCAL session_replication_role = replica");
			jdbc.update("UPDATE company_opportunity_analyses SET model_output_json=NULL WHERE id=?", s.analysis());
		});
		var row = jdbc.queryForMap("SELECT input_hash,company_profile_revision_id FROM company_opportunity_analyses WHERE id=?", s.analysis());
		commands.registerCall(attempt, new tools.jackson.databind.json.JsonMapper().readTree("""
			{"analysisId":"%s","stage":"EXTRACTION","inputHash":"%s","inputChecksum":"%s",
			 "manifestChecksum":"%s","manifestJson":{},"manifestCanonicalText":"{}",
			 "sourceRefs":{"schema_version":1,"companyProfile":{"revisionId":"%s","revisionEvidenceIds":[]},"evidence":[],"resources":[]}}
			""".formatted(s.analysis(), row.get("input_hash"), "b".repeat(64),
			a509.sai42.common.idempotency.RequestHasher.sha256("{}"), row.get("company_profile_revision_id"))));
		commands.prepareSend(commands.claim(attempt, "worker-a", 1), "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
		expireLease(s.item());
		assertThat(requeue(s.item(), claim.attempt(), 3)).isEqualTo("HELD_ACTIVE_CALL");
		Thread.sleep(1200);
		// 11-10(V202611101000_03): 만료된 송신 중 원장은 재큐잉 함수가 그 자리에서 MARK_UNKNOWN으로 정리하고 보류한다
		assertThat(requeue(s.item(), claim.attempt(), 3)).as("만료된 송신 중 원장 → UNKNOWN 정리 후 보류").isEqualTo("HELD_UNKNOWN_CALL");
		assertThat(jdbc.queryForMap("SELECT transport_status,failure_kind,wait_reason FROM analysis_llm_ledger WHERE request_id=? AND kind='CALL'",
			attempt.requestId())).containsEntry("transport_status", "UNKNOWN").containsEntry("failure_kind", "OUTCOME_UNKNOWN")
			.containsEntry("wait_reason", "RECOVERY_REQUIRED");
		assertThat(requeue(s.item(), claim.attempt(), 3)).as("불명 유료 호출은 비용 승인 전 재큐잉 없음").isEqualTo("HELD_UNKNOWN_CALL");
		assertThat(jdbc.queryForObject("SELECT item_status FROM analysis_job_items WHERE id=?", String.class, s.item())).isEqualTo("PROCESSING");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM analysis_llm_ledger WHERE request_id=? AND kind='CALL'", Long.class, attempt.requestId()))
			.as("유료 호출 원장이 새로 생기지 않는다").isEqualTo(1L);
	}

	/**
	 * 11-11(V202611111100_03): 추출 CALL은 상위 결과를 알기 전에 3단계 전체 실행 구성으로 등록되므로 분석 실행 구성 체크섬을 고정하지
	 * 않는다. 하위 단계(분류·계획·채점·9.6)는 지금처럼 한 체크섬으로 고정되고 다른 체크섬은 거절된다.
	 */
	@Test void extractionCallsDoNotFixTheAnalysisManifestButDownstreamCallsDo() throws Exception {
		var s = scenario();
		configureLlmBudget();
		var commands = new a509.sai42.analysis.llm.persistence.LlmLedgerCommands(jdbc);
		tx.executeWithoutResult(st -> {
			jdbc.execute("SET LOCAL session_replication_role = replica");
			jdbc.update("UPDATE company_opportunity_analyses SET model_output_json=NULL, execution_manifest_checksum=NULL WHERE id=?", s.analysis());
		});
		var row = jdbc.queryForMap("SELECT input_hash,company_profile_revision_id FROM company_opportunity_analyses WHERE id=?", s.analysis());
		java.util.function.BiFunction<String, String, UUID> register = (stage, name) -> {
			var attempt = new a509.sai42.analysis.llm.persistence.LlmLedgerCommands.Attempt(UUID.randomUUID(), 1);
			String text = "{\"configuration\":\"" + name + "\"}";
			commands.registerCall(attempt, JSON.readTree("""
				{"analysisId":"%s","stage":"%s","inputHash":"%s","inputChecksum":"%s",
				 "manifestChecksum":"%s","manifestJson":%s,"manifestCanonicalText":%s,
				 "sourceRefs":{"schema_version":1,"companyProfile":{"revisionId":"%s","revisionEvidenceIds":[]},"evidence":[],"resources":[]}}
				""".formatted(s.analysis(), stage, row.get("input_hash"), "b".repeat(64), a509.sai42.common.idempotency.RequestHasher.sha256(text),
				text, JSON.writeValueAsString(text), row.get("company_profile_revision_id"))));
			return attempt.requestId();
		};
		register.apply("EXTRACTION", "three-stage");
		assertThat(jdbc.queryForObject("SELECT execution_manifest_checksum FROM company_opportunity_analyses WHERE id=?", String.class, s.analysis()))
			.as("추출은 고정하지 않는다").isNull();
		register.apply("CLASSIFICATION", "downstream");
		assertThat(jdbc.queryForObject("SELECT execution_manifest_checksum FROM company_opportunity_analyses WHERE id=?", String.class, s.analysis()))
			.isEqualTo(a509.sai42.common.idempotency.RequestHasher.sha256("{\"configuration\":\"downstream\"}"));
		register.apply("EXTRACTION", "three-stage-again");
		assertThatThrownBy(() -> register.apply("CLASSIFICATION", "another")).hasStackTraceContaining("Analysis manifest changed");
	}

	/**
	 * 운영 Bindings(11-11): 등록값 생성기가 만든 값은 원장 REGISTER의 닫힌 키·실행 구성 체크섬·출처 검사를 통과하고,
	 * 시도 번호는 송신 전 실패일 때만 오른다. 등록되지 않은 채점 계획은 유료 호출 전에 보류한다.
	 */
	@Test void ledgerRegistrarBuildsRegistrationsTheLedgerAccepts() throws Exception {
		var s = scenario();
		configureLlmBudget();
		var commands = new a509.sai42.analysis.llm.persistence.LlmLedgerCommands(jdbc);
		tx.executeWithoutResult(st -> {
			jdbc.execute("SET LOCAL session_replication_role = replica");
			jdbc.update("UPDATE company_opportunity_analyses SET model_output_json=NULL, execution_manifest_checksum=NULL WHERE id=?", s.analysis());
		});
		var row = jdbc.queryForMap("SELECT input_hash,company_profile_revision_id FROM company_opportunity_analyses WHERE id=?", s.analysis());
		var registrar = new a509.sai42.analysis.llm.persistence.LedgerCallRegistrar(jdbc, JSON);
		var fixed = new a509.sai42.analysis.llm.persistence.LedgerCallRegistrar.Fixed(s.analysis(), (String) row.get("input_hash"),
			(UUID) row.get("company_profile_revision_id"));
		UUID request = UUID.randomUUID();
		var attempt = registrar.attempt(request);
		assertThat(attempt.number()).isEqualTo(1);
		var registration = registrar.registration(fixed, a509.sai42.analysis.llm.api.AssessmentFailure.Stage.EXTRACTION, "c".repeat(64),
			Map.of("configuration", "three-stage", "version", 1), List.of(), null);
		UUID rowId = commands.registerCall(attempt, registration);
		assertThat(commands.registerCall(registrar.attempt(request), registration)).as("같은 시도 재등록은 같은 행").isEqualTo(rowId);
		var claim = commands.claim(attempt, "worker-a", 60);
		commands.failNotSent(claim, "TRANSPORT");
		assertThat(registrar.attempt(request).number()).as("송신 전 실패 뒤에만 다음 시도").isEqualTo(2);
		assertThatThrownBy(() -> registrar.registration(fixed, a509.sai42.analysis.llm.api.AssessmentFailure.Stage.SCORING, "d".repeat(64),
			Map.of("configuration", "downstream"), List.of(), UUID.randomUUID())).hasMessageContaining("PLAN_NOT_REGISTERED");
	}

	/**
	 * 9.6 전용 원장 단계(V202611111200_03): TASK_MATCH CALL은 계획을 참조하지 않고 분석 실행 구성 체크섬을 바꾸지 않는다.
	 * 한도를 설정하지 않으면 9.6 송신만 닫히고, 검증 결과에는 송신 지문이 있어야 한다.
	 */
	@Test void taskMatchCallsHaveTheirOwnLedgerStage() throws Exception {
		var s = scenario();
		// 다른 시험이 9.6 한도를 먼저 열었을 수 있어 닫힌 상태로 되돌리고 시작한다(시험 순서와 무관하게)
		configureLlmStages(4096, false);
		var commands = new a509.sai42.analysis.llm.persistence.LlmLedgerCommands(jdbc);
		tx.executeWithoutResult(st -> {
			jdbc.execute("SET LOCAL session_replication_role = replica");
			jdbc.update("UPDATE company_opportunity_analyses SET model_output_json=NULL, execution_manifest_checksum=NULL WHERE id=?", s.analysis());
		});
		var row = jdbc.queryForMap("SELECT input_hash,company_profile_revision_id FROM company_opportunity_analyses WHERE id=?", s.analysis());
		var registrar = new a509.sai42.analysis.llm.persistence.LedgerCallRegistrar(jdbc, JSON);
		var fixed = new a509.sai42.analysis.llm.persistence.LedgerCallRegistrar.Fixed(s.analysis(), (String) row.get("input_hash"),
			(UUID) row.get("company_profile_revision_id"));
		commands.registerCall(registrar.attempt(UUID.randomUUID()), registrar.registration(fixed, a509.sai42.analysis.llm.api.AssessmentFailure.Stage.CLASSIFICATION,
			"c".repeat(64), Map.of("configuration", "downstream"), List.of(), null));
		String fixedChecksum = jdbc.queryForObject("SELECT execution_manifest_checksum FROM company_opportunity_analyses WHERE id=?", String.class, s.analysis());
		java.util.function.Function<String, a509.sai42.analysis.llm.persistence.LlmLedgerCommands.Attempt> taskMatch = checksum -> {
			var attempt = registrar.attempt(UUID.randomUUID());
			var base = (tools.jackson.databind.node.ObjectNode) registrar.baseRegistration(fixed, a509.sai42.analysis.llm.api.AssessmentFailure.Stage.TASK_MATCH,
				Map.of("stage", "TASK_MATCH", "contract", "task-match-1.2", "model", "m"), List.of());
			commands.registerCall(attempt, base.put("inputChecksum", checksum));
			return attempt;
		};
		var closed = taskMatch.apply("d".repeat(64));
		assertThat(jdbc.queryForObject("SELECT execution_manifest_checksum FROM company_opportunity_analyses WHERE id=?", String.class, s.analysis()))
			.as("9.6은 분석 실행 구성 체크섬을 바꾸지 않는다").isEqualTo(fixedChecksum);
		assertThat(jdbc.queryForObject("SELECT plan_row_id IS NULL FROM analysis_llm_ledger WHERE request_id=? AND kind='CALL'", Boolean.class,
			closed.requestId())).isTrue();
		var closedClaim = commands.claim(closed, "worker-a", 60);
		assertThatThrownBy(() -> commands.prepareSend(closedClaim, "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8)))
			.as("9.6 한도를 설정하지 않으면 송신이 닫혀 있다");

		var roles = jdbc.queryForObject("SELECT pg_get_functiondef('fn_be3_llm_role_allowed(text)'::regprocedure)", String.class);
		var names = java.util.regex.Pattern.compile("session_user='([a-z0-9_]+)'").matcher(roles);
		List<String> found = new java.util.ArrayList<>();
		while (names.find()) found.add(names.group(1));
		jdbc.queryForList("""
			SELECT sp_configure_be3_llm_runtime_roles(?::name,?::name,?::name,
			    (SELECT jsonb_object_agg(stage,jsonb_build_object('requestMaxBytes',4096,'responseMaxBytes',4096))
			     FROM unnest(ARRAY['EXTRACTION','EVIDENCE_SELECTION','CLASSIFICATION','PLAN','SCORING','TASK_MATCH']) AS stages(stage)))
			""", found.get(found.size() - 3), found.get(found.size() - 2), found.get(found.size() - 1));
		var open = taskMatch.apply("e".repeat(64));
		var claim = commands.claim(open, "worker-a", 60);
		commands.prepareSend(claim, "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
		byte[] response = "{\"choices\":[]}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
		commands.receive(claim, response, true, response.length);
		assertThatThrownBy(() -> commands.validate(claim, a509.sai42.analysis.llm.persistence.LlmLedgerCommands.ValidationStatus.VALIDATED,
			JSON.readTree("{\"matches\":[]}"), null, null)).hasStackTraceContaining("wire request fingerprint");
		commands.validate(claim, a509.sai42.analysis.llm.persistence.LlmLedgerCommands.ValidationStatus.VALIDATED,
			JSON.readTree("{\"wireRequestSha256\":\"" + "a".repeat(64) + "\",\"matches\":[]}"), null, null);
		assertThat(jdbc.queryForObject("SELECT stage||'/'||validation_status FROM analysis_llm_ledger WHERE request_id=? AND kind='CALL'", String.class,
			open.requestId())).isEqualTo("TASK_MATCH/VALIDATED");
	}

	/**
	 * ·P2(11-11): 실제 worker 역할로 시도 번호를 읽을 수 있고(열린 칸만 읽음), 후처리 중 멈춘 9.6 시도를
	 * recovery 역할이 검증 재개로 점유해 검증까지 끝낼 수 있다. 소유자 계정은 모든 권한을 통과하므로 세션 역할을 바꿔 확인한다.
	 */
	@Test void ledgerRolesCanReadAttemptsAndRecoveryFinishesStoredTaskMatch() throws Exception {
		var s = scenario();
		configureLlmBudget();
		tx.executeWithoutResult(st -> {
			jdbc.execute("SET LOCAL session_replication_role = replica");
			jdbc.update("UPDATE company_opportunity_analyses SET model_output_json=NULL, execution_manifest_checksum=NULL WHERE id=?", s.analysis());
		});
		var roles = jdbc.queryForObject("SELECT pg_get_functiondef('fn_be3_llm_role_allowed(text)'::regprocedure)", String.class);
		var names = java.util.regex.Pattern.compile("session_user='([a-z0-9_]+)'").matcher(roles);
		List<String> found = new java.util.ArrayList<>();
		while (names.find()) found.add(names.group(1));
		String worker = found.get(found.size() - 3), recovery = found.get(found.size() - 2), cost = found.get(found.size() - 1);
		jdbc.queryForList("""
			SELECT sp_configure_be3_llm_runtime_roles(?::name,?::name,?::name,
			    (SELECT jsonb_object_agg(stage,jsonb_build_object('requestMaxBytes',4096,'responseMaxBytes',4096))
			     FROM unnest(ARRAY['EXTRACTION','EVIDENCE_SELECTION','CLASSIFICATION','PLAN','SCORING','TASK_MATCH']) AS stages(stage)))
			""", worker, recovery, cost);
		var row = jdbc.queryForMap("SELECT input_hash,company_profile_revision_id FROM company_opportunity_analyses WHERE id=?", s.analysis());
		var fixed = new a509.sai42.analysis.llm.persistence.LedgerCallRegistrar.Fixed(s.analysis(), (String) row.get("input_hash"),
			(UUID) row.get("company_profile_revision_id"));
		var single = new org.springframework.jdbc.datasource.SingleConnectionDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword(), true);
		try {
			var session = new org.springframework.jdbc.core.JdbcTemplate(single);
			session.execute("SET SESSION AUTHORIZATION " + worker);
			var registrar = new a509.sai42.analysis.llm.persistence.LedgerCallRegistrar(session, JSON);
			var commands = new a509.sai42.analysis.llm.persistence.LlmLedgerCommands(session);
			UUID request = UUID.randomUUID();
			var attempt = registrar.attempt(request);
			var base = (tools.jackson.databind.node.ObjectNode) registrar.baseRegistration(fixed, a509.sai42.analysis.llm.api.AssessmentFailure.Stage.TASK_MATCH,
				Map.of("stage", "TASK_MATCH", "contract", "task-match-1.2", "model", "m"), List.of());
			commands.registerCall(attempt, base.put("inputChecksum", "f".repeat(64)));
			var claim = commands.claim(attempt, "worker-a", 1);
			commands.prepareSend(claim, "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
			byte[] response = "{\"choices\":[]}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
			commands.receive(claim, response, true, response.length);
			assertThat(registrar.attempt(request).number()).as("worker가 열린 칸만으로 시도 번호를 읽는다(받은 시도는 같은 번호)").isEqualTo(1);
			// 9.6 후처리 복구 설계 §2-5(11-11): worker가 보관 응답이 검증 전으로 멈춘 시도를 알아본다(재실행에서 검증 재개로 넘김)
			var adapter = new a509.sai42.analysis.llm.persistence.LedgerCallAdapter(commands, 4096);
			assertThat(adapter.storedCall(attempt, base, a509.sai42.analysis.llm.api.AssessmentFailure.Stage.TASK_MATCH).state())
				.isEqualTo(a509.sai42.analysis.llm.persistence.LedgerCallAdapter.StoredState.AWAITING_VALIDATION);
			Thread.sleep(1200);

			session.execute("RESET SESSION AUTHORIZATION");
			session.execute("SET SESSION AUTHORIZATION " + recovery);
			var recoveryCommands = new a509.sai42.analysis.llm.persistence.LlmLedgerCommands(session);
			var resumed = recoveryCommands.resumeValidation(attempt, "recovery-a", 60);
			var stored = recoveryCommands.readCall(recoveryCommands.callRowId(attempt), attempt);
			assertThat(stored.path("request_sha256").asString()).isEqualTo(a509.sai42.common.idempotency.RequestHasher.sha256("{}".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
			recoveryCommands.validate(resumed, a509.sai42.analysis.llm.persistence.LlmLedgerCommands.ValidationStatus.VALIDATED,
				JSON.readTree("{\"wireRequestSha256\":\"" + "a".repeat(64) + "\",\"matches\":[]}"), null, null);
			session.execute("RESET SESSION AUTHORIZATION");
			assertThat(jdbc.queryForObject("SELECT validation_status FROM analysis_llm_ledger WHERE request_id=? AND kind='CALL'", String.class, request))
				.isEqualTo("VALIDATED");

			// 설계 §2-5 사실 확인: 검증이 끝난 시도는 같은 번호로 돌아오고(새 시도를 열지 않음) 다시 점유할 수 없다 → 재송신은 없지만
			// 재사용이 없으면 재실행이 여기서 멈춘다. worker는 보관 결과를 읽어 재사용한다
			session.execute("SET SESSION AUTHORIZATION " + worker);
			assertThat(registrar.attempt(request).number()).isEqualTo(1);
			assertThatThrownBy(() -> commands.claim(attempt, "worker-b", 60)).hasStackTraceContaining("Claim cannot replay or replace a response");
			var validated = adapter.storedCall(attempt, base, a509.sai42.analysis.llm.api.AssessmentFailure.Stage.TASK_MATCH);
			assertThat(validated.state()).isEqualTo(a509.sai42.analysis.llm.persistence.LedgerCallAdapter.StoredState.VALIDATED);
			assertThat(validated.row().path("validated_result_json").path("wireRequestSha256").asString()).isEqualTo("a".repeat(64));
			assertThat(validated.row().path("response_envelope").asString()).isEqualTo("{\"choices\":[]}");
			// 다른 고정 요청(입력 체크섬)이면 보관 결과를 받지 않는다
			var other = base.deepCopy().put("inputChecksum", "0".repeat(64));
			assertThatThrownBy(() -> adapter.storedCall(attempt, other, a509.sai42.analysis.llm.api.AssessmentFailure.Stage.TASK_MATCH))
				.hasMessageContaining("different fixed request");
			assertThat(adapter.storedCall(new a509.sai42.analysis.llm.persistence.LlmLedgerCommands.Attempt(UUID.randomUUID(), 1), base,
				a509.sai42.analysis.llm.api.AssessmentFailure.Stage.TASK_MATCH).state()).as("등록 전 시도")
				.isEqualTo(a509.sai42.analysis.llm.persistence.LedgerCallAdapter.StoredState.NOT_STORED);
			session.execute("RESET SESSION AUTHORIZATION");
		} finally {
			single.destroy();
		}
	}

	/**
	 * 늦은 재저장 차단(11-10): 송신 중이던 유료 호출의 근거가 무효화로 파기되면, 옛 작업자가 늦게 받은 응답을 기록·검증하거나
	 * 다시 점유할 수 없고, 소유자라도 파기된 본문을 다시 채울 수 없다.
	 */
	@Test void aPurgedLedgerCallRejectsLateResponsesReclaimsAndRefills() throws Exception {
		var s = scenario();
		UUID[] linked = withDocumentLinkEvidence(s);
		configureLlmBudget();
		var commands = new a509.sai42.analysis.llm.persistence.LlmLedgerCommands(jdbc);
		var attempt = new a509.sai42.analysis.llm.persistence.LlmLedgerCommands.Attempt(UUID.randomUUID(), 1);
		tx.executeWithoutResult(st -> {
			jdbc.execute("SET LOCAL session_replication_role = replica");
			jdbc.update("UPDATE company_opportunity_analyses SET model_output_json=NULL WHERE id=?", s.analysis());
		});
		var row = jdbc.queryForMap("SELECT input_hash,company_profile_revision_id FROM company_opportunity_analyses WHERE id=?", s.analysis());
		commands.registerCall(attempt, new tools.jackson.databind.json.JsonMapper().readTree("""
			{"analysisId":"%s","stage":"EXTRACTION","inputHash":"%s","inputChecksum":"%s",
			 "manifestChecksum":"%s","manifestJson":{},"manifestCanonicalText":"{}",
			 "sourceRefs":{"schema_version":1,"companyProfile":{"revisionId":"%s","revisionEvidenceIds":["%s"]},"evidence":[],"resources":[]}}
			""".formatted(s.analysis(), row.get("input_hash"), "b".repeat(64),
			a509.sai42.common.idempotency.RequestHasher.sha256("{}"), row.get("company_profile_revision_id"), linked[2])));
		var call = commands.claim(attempt, "worker-a", 60);
		commands.prepareSend(call, "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));

		// 송신 중에 근거 문서가 삭제되어 무효화·파기된다
		jdbc.queryForObject("SELECT sp_invalidate_analyses(?,'COMPANY_EVIDENCE_DELETED','COMPANY_DOCUMENT',?,?,'BE1',now(),'COMPANY_SHARED')",
			Integer.class, UUID.randomUUID(), linked[1].toString(), s.company());
		assertThat(jdbc.queryForMap("SELECT access_blocked_at IS NOT NULL blocked,purged_at IS NOT NULL purged,request_body IS NULL body_gone,claim_token IS NULL token_gone FROM analysis_llm_ledger WHERE request_id=? AND kind='CALL'",
			attempt.requestId())).containsEntry("blocked", true).containsEntry("purged", true).containsEntry("body_gone", true).containsEntry("token_gone", true);

		// 옛 작업자의 늦은 응답: 기록·검증·불명 표시가 모두 거절된다
		byte[] late = "{\"ok\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
		assertThatThrownBy(() -> commands.receive(call, late, true, late.length)).as("늦은 수신");
		assertThatThrownBy(() -> commands.validate(call, a509.sai42.analysis.llm.persistence.LlmLedgerCommands.ValidationStatus.VALIDATED,
			JSON.readTree("{}"), null, null)).as("늦은 검증");
		assertThatThrownBy(() -> commands.markUnknown(attempt)).as("파기 뒤 불명 표시");
		// 같은 시도를 다시 점유하거나 읽을 수 없다
		assertThatThrownBy(() -> commands.claim(attempt, "worker-b", 60)).as("재점유");
		assertThatThrownBy(() -> commands.resumeValidation(attempt, "worker-b", 60)).as("검증 재개");
		// 소유자 권한으로도 파기된 본문·차단을 되돌릴 수 없다(원장 가드)
		assertThatThrownBy(() -> jdbc.update("UPDATE analysis_llm_ledger SET model_content='late response' WHERE request_id=? AND kind='CALL'",
			attempt.requestId())).hasMessageContaining("Purged LLM payload cannot be refilled");
		assertThatThrownBy(() -> jdbc.update("UPDATE analysis_llm_ledger SET access_blocked_at=NULL WHERE request_id=? AND kind='CALL'",
			attempt.requestId())).hasMessageContaining("LLM access cannot be restored");
		assertThat(jdbc.queryForMap("SELECT request_body IS NULL body_gone,response_envelope IS NULL response_gone,validated_result_json IS NULL result_gone FROM analysis_llm_ledger WHERE request_id=? AND kind='CALL'",
			attempt.requestId())).containsEntry("body_gone", true).containsEntry("response_gone", true).containsEntry("result_gone", true);
	}

	/**
	 * 기업 이탈 정리(BE1 217 #2, V202611102330_03): COMPANY_ABANDONED 무효화가 기업 공유·공개 분석을 모두 내리고, 같은 트랜잭션에서
	 * 분석 결과의 회사·회원 내용 칸을 정해진 값으로 비운다. 비운 내용은 다시 채울 수 없고, 정리 밖에서는 비울 수도 없다.
	 * 비운 디스패치는 원래 본문 SHA-256만 남아 같은 디스패치 ID 재전달을 판별할 수 있다.
	 */
	@Test void companyCleanupPurgesSharedAndPublicAnalysisContentOnce() {
		Scenario shared = scenario();
		assertThat(shared.finalize("analysis:" + shared.analysis() + ":1")).isEqualTo("PUBLISHED");
		Scenario pub;
		try {
			scenarioBasis = "PUBLIC_ONLY";
			pub = scenario();
		} finally {
			scenarioBasis = "COMPANY_SHARED";
		}
		// 공개 기준 게시는 활성 관리자 후보가 있는 기업만
		UUID candidate = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO users(id,email_normalized,email_domain,display_name,password_hash,service_role,account_status,email_verified_at)
			VALUES(?,?,'example.test','Candidate','not-a-password','USER','ACTIVE',now())""", candidate, candidate + "@example.test");
		jdbc.update("INSERT INTO company_members(id,user_id,company_id,company_role,connection_status) VALUES(?,?,?,'ADMIN_CANDIDATE','AFFILIATION_IN_PROGRESS')",
			UUID.randomUUID(), candidate, pub.company());
		assertThat(pub.finalize("analysis:" + pub.analysis() + ":1")).isEqualTo("PUBLISHED");
		// 공개 분석을 같은 기업으로 옮긴다(시험 전용: 시나리오는 기업마다 새로 만든다)
		tx.executeWithoutResult(st -> {
			jdbc.execute("SET LOCAL session_replication_role = replica");
			jdbc.update("UPDATE company_profile_revisions SET company_id=?,revision_no=2 WHERE id=(SELECT company_profile_revision_id FROM company_opportunity_analyses WHERE id=?)",
				shared.company(), pub.analysis());
			jdbc.update("UPDATE current_recommendations SET company_id=? WHERE analysis_id=?", shared.company(), pub.analysis());
			jdbc.update("UPDATE analysis_jobs SET company_id=? WHERE id=?", shared.company(), pub.job());
			jdbc.update("UPDATE analysis_job_items SET company_id=? WHERE analysis_job_id=?", shared.company(), pub.job());
			jdbc.update("UPDATE recommendation_changes SET company_id=? WHERE new_analysis_id=?", shared.company(), pub.analysis());
		});
		UUID company = shared.company(), dispatch = UUID.randomUUID();
		String payload = "{\"profileVersion\": 1, \"changed\": [\"annualRevenue\"]}";
		jdbc.update("""
			INSERT INTO analysis_job_dispatches(dispatch_request_id,analysis_job_id,producer,disposition,company_id,data_basis,trigger_type,
			    request_payload_json,received_at)
			SELECT ?,j.id,'BE1','CREATED',j.company_id,j.data_basis,j.trigger_type,?::jsonb,now() FROM analysis_jobs j WHERE j.id=?""",
			dispatch, payload, shared.job());

		// 정리 밖에서는 비울 수 없다(소유자라도)
		assertThatThrownBy(() -> jdbc.update("UPDATE company_opportunity_analyses SET fixed_input_json='{}',model_output_json=NULL,result_summary_json=NULL,"
			+ "primary_reason=NULL,content_purged_at=now() WHERE id=?", shared.analysis())).hasStackTraceContaining("Only company cleanup purges analysis content");
		assertThatThrownBy(() -> jdbc.update("UPDATE recommendation_changes SET change_reason='CONTENT_PURGED',diff_json=NULL WHERE company_id=?", company))
			.hasStackTraceContaining("append-only");

		Integer count = jdbc.queryForObject("SELECT sp_invalidate_analyses(?,'COMPANY_ABANDONED','COMPANY',?,?,'BE1',now(),'COMPANY_SHARED')",
			Integer.class, UUID.randomUUID(), company.toString(), company);
		assertThat(count).as("기업 공유·공개 모두").isEqualTo(2);
		for (UUID analysis : List.of(shared.analysis(), pub.analysis())) {
			assertThat(jdbc.queryForMap("""
				SELECT current_validity,content_purged_at IS NOT NULL purged,fixed_input_json::text fixed,model_output_json IS NULL no_output,
				       result_summary_json IS NULL no_summary,primary_reason IS NULL no_reason,recommendation_reason IS NULL no_rec_reason,input_hash
				FROM company_opportunity_analyses WHERE id=?""", analysis))
				.containsEntry("current_validity", "INVALIDATED").containsEntry("purged", true).containsEntry("fixed", "{}")
				.containsEntry("no_output", true).containsEntry("no_summary", true).containsEntry("no_reason", true)
				.containsEntry("no_rec_reason", true).containsEntry("input_hash", "b".repeat(64));
			assertThat(jdbc.queryForObject("SELECT publication_status FROM current_recommendations WHERE analysis_id=?", String.class, analysis)).isEqualTo("BLOCKED");
			assertThat(jdbc.queryForList("SELECT DISTINCT reason_text FROM requirement_results WHERE analysis_id=?", String.class, analysis))
				.containsExactly("CONTENT_PURGED");
			assertThat(jdbc.queryForObject("SELECT count(*) FROM requirement_results WHERE analysis_id=? AND missing_information_json<>'[]'::jsonb",
				Long.class, analysis)).isZero();
		}
		assertThat(jdbc.queryForList("SELECT DISTINCT change_reason FROM recommendation_changes WHERE company_id=?", String.class, company))
			.containsExactly("CONTENT_PURGED");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM recommendation_changes WHERE company_id=? AND diff_json IS NOT NULL", Long.class, company)).isZero();
		// 디스패치: 원래 본문의 SHA-256만 남고, 같은 본문으로 다시 온 재전달은 그 해시로 맞춰 볼 수 있다
		assertThat(jdbc.queryForObject("""
			SELECT request_payload_json=jsonb_build_object('contentPurgedPayloadSha256',encode(sha256(convert_to(CAST(? AS jsonb)::text,'UTF8')),'hex'))
			FROM analysis_job_dispatches WHERE dispatch_request_id=?""", Boolean.class, payload, dispatch)).isTrue();

		// 비운 내용은 다시 채울 수 없고, 비운 분석에 하위 결과를 쓸 수 없다
		assertThatThrownBy(() -> jdbc.update("UPDATE company_opportunity_analyses SET primary_reason='LATE' WHERE id=?", shared.analysis()))
			.hasStackTraceContaining("Purged analysis content cannot be refilled");
		assertThatThrownBy(() -> jdbc.update("UPDATE requirement_results SET reason_text='late' WHERE analysis_id=?", pub.analysis()));
		// 같은 요청 재전달은 같은 결과(다시 비우지 않는다)
		assertThat(jdbc.queryForObject("SELECT count(*) FROM analysis_invalidations WHERE company_id=? AND reason='COMPANY_ABANDONED'", Long.class, company))
			.isEqualTo(1L);
	}

	/** 053 파기 판(BE1 217 #1): 입력 고정은 보류하고, 고정 판이 파기된 분석은 처음 성공으로 바꿀 수 없다. */
	@Test void aPurgedProfileRevisionIsNeitherFixedNorFinalized() {
		Scenario s = scenario();
		UUID profile = jdbc.queryForObject("SELECT company_profile_revision_id FROM company_opportunity_analyses WHERE id=?", UUID.class, s.analysis());
		tx.executeWithoutResult(st -> {
			jdbc.execute("SET LOCAL session_replication_role = replica");
			jdbc.update("UPDATE company_profile_revisions SET content_purged_at=now() WHERE id=?", profile);
		});
		assertThatThrownBy(() -> s.finalize("analysis:" + s.analysis() + ":1")).hasStackTraceContaining("Fixed company profile revision was purged");
		assertThat(s.analysisRow().get("analysis_status")).isEqualTo("RUNNING");
		// 입력 고정: 접수한 기업의 확정 판이 파기됐으면 보류한다(오래된 판으로 내려가지 않음)
		Claimed next = claimed();
		tx.executeWithoutResult(st -> {
			jdbc.execute("SET LOCAL session_replication_role = replica");
			jdbc.update("UPDATE company_profile_revisions SET content_purged_at=now() WHERE company_id=?", next.company());
		});
		assertThatThrownBy(() -> tx.execute(st -> evidencedFixer(new NamedParameterJdbcTemplate(jdbc)).fix(next.claim(), portInput(next, "READY_DATA"), VERSIONS)))
			.hasMessageStartingWith("PROFILE_PURGED");
	}

	@Test void requeueLimitClosesTheItemAndItsDraftAsRecoveryExhausted() {
		var s = scenario();
		var claim = currentClaim(s);
		expireLease(s.item());
		assertThat(requeue(s.item(), claim.attempt(), claim.attempt())).isEqualTo("EXHAUSTED");
		assertThat(jdbc.queryForMap("SELECT item_status,error_code FROM analysis_job_items WHERE id=?", s.item()))
			.containsEntry("item_status", "FAILED").containsEntry("error_code", "RECOVERY_EXHAUSTED");
		assertThat(jdbc.queryForObject("SELECT analysis_status FROM company_opportunity_analyses WHERE id=?", String.class, s.analysis())).isEqualTo("FAILED");
		assertThat(jdbc.queryForMap("SELECT job_status,error_code FROM analysis_jobs WHERE id=?", s.job()))
			.containsEntry("job_status", "FAILED").containsEntry("error_code", "ANALYSIS_ITEM_FAILED");
	}

	@Test void onlyTheRecoveryPrincipalRequeuesAndTheAppCannotRewindOrSwapClaims() throws Exception {
		var s = scenario();
		var claim = currentClaim(s);
		// 앱 역할: PROCESSING→QUEUED 직접 전이는 거절. 토큰 교체·만료 lease 연장은 소유자도 거절
		assertThatThrownBy(() -> tx.executeWithoutResult(st -> {
			// 운영 앱 역할의 직접 DML 권한은 grants로 닫혀 있다. 트리거 규칙만 보려고 이 TX 안에서만 열어 준다(롤백됨)
			jdbc.execute("GRANT SELECT,UPDATE ON analysis_job_items,analysis_jobs TO sai42_app");
			jdbc.execute("GRANT SELECT ON opportunity TO sai42_app");
			jdbc.execute("GRANT EXECUTE ON FUNCTION fn_be3_is_table_owner(regclass) TO sai42_app");
			jdbc.execute("SET LOCAL ROLE sai42_app");
			jdbc.update("UPDATE analysis_job_items SET item_status='QUEUED' WHERE id=?", s.item());
		})).hasMessageContaining("Invalid item status transition");
		assertThatThrownBy(() -> jdbc.update("UPDATE analysis_job_items SET claim_token=gen_random_uuid() WHERE id=?", s.item()))
			.hasMessageContaining("Item claim token is immutable");
		expireLease(s.item());
		assertThatThrownBy(() -> jdbc.update("UPDATE analysis_job_items SET lease_expires_at=now()+interval '5 minutes' WHERE id=?", s.item()))
			.hasMessageContaining("Expired item lease cannot be extended");

		String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
		String worker = "iw_" + suffix, recovery = "ir_" + suffix, cost = "ic_" + suffix, other = "io_" + suffix;
		for (String role : List.of(worker, recovery, cost, other)) jdbc.execute("CREATE ROLE " + role + " LOGIN PASSWORD 'pw'");
		configureLlmRoles(worker, recovery, cost);
		jdbc.queryForList("SELECT sp_configure_be3_item_recovery_role(?::name)", recovery);
		jdbc.queryForList("SELECT sp_configure_be3_item_recovery_role(?::name)", other);
		try (var c = DriverManager.getConnection(DB.getJdbcUrl(), other, "pw"); var st = c.prepareStatement(REQUEUE)) {
			st.setObject(1, s.item()); st.setInt(2, claim.attempt()); st.setInt(3, 3);
			assertThatThrownBy(st::executeQuery).isInstanceOf(SQLException.class).hasMessageContaining("recovery principal");
		}
		try (var c = DriverManager.getConnection(DB.getJdbcUrl(), recovery, "pw"); var st = c.prepareStatement(REQUEUE)) {
			st.setObject(1, s.item()); st.setInt(2, claim.attempt()); st.setInt(3, 3);
			try (var rs = st.executeQuery()) { rs.next(); assertThat(rs.getString(1)).isEqualTo("REQUEUED"); }
		}
		assertThatThrownBy(() -> {
			try (var c = DriverManager.getConnection(DB.getJdbcUrl(), worker, "pw");
				 var st = c.prepareStatement("SELECT sp_configure_be3_item_recovery_role('x')")) {
				st.executeQuery();
			}
		}).isInstanceOf(SQLException.class);
	}

	static void configureLlmBudget() {
		if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT fn_be3_llm_limits('EXTRACTION') IS NOT NULL", Boolean.class))) return;
		String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
		String worker = "bw_" + suffix, recovery = "br_" + suffix, cost = "bc_" + suffix;
		for (String role : List.of(worker, recovery, cost)) jdbc.execute("CREATE ROLE " + role + " LOGIN");
		configureLlmRoles(worker, recovery, cost);
	}

	static void configureLlmRoles(String worker, String recovery, String cost) {
		jdbc.queryForList("""
			SELECT sp_configure_be3_llm_runtime_roles(?::name,?::name,?::name,
			    (SELECT jsonb_object_agg(stage,jsonb_build_object('requestMaxBytes',4096,'responseMaxBytes',4096))
			     FROM unnest(ARRAY['EXTRACTION','EVIDENCE_SELECTION','CLASSIFICATION','PLAN','SCORING']) AS stages(stage)))
			""", worker, recovery, cost);
	}

	// ---- §1·§2 PG16 남은 사례(11-10): 보관 응답 재검증, 상한 초과 응답, 상한 미설정 ----

	static final a509.sai42.analysis.llm.persistence.LlmLedgerCommands LEDGER() {
		return new a509.sai42.analysis.llm.persistence.LlmLedgerCommands(jdbc);
	}

	/** 결과 저장까지 마친 시나리오 101을 유료 호출 진행 중 상태로 되돌리고 추출 CALL 하나를 등록한다(테스트 전용). */
	static a509.sai42.analysis.llm.persistence.LlmLedgerCommands.Attempt registerExtractionCall(Scenario s) {
		tx.executeWithoutResult(st -> {
			jdbc.execute("SET LOCAL session_replication_role = replica");
			jdbc.update("UPDATE company_opportunity_analyses SET model_output_json=NULL WHERE id=?", s.analysis());
		});
		configureLlmBudget();
		var attempt = new a509.sai42.analysis.llm.persistence.LlmLedgerCommands.Attempt(UUID.randomUUID(), 1);
		var row = jdbc.queryForMap("SELECT input_hash,company_profile_revision_id FROM company_opportunity_analyses WHERE id=?", s.analysis());
		LEDGER().registerCall(attempt, new tools.jackson.databind.json.JsonMapper().readTree("""
			{"analysisId":"%s","stage":"EXTRACTION","inputHash":"%s","inputChecksum":"%s",
			 "manifestChecksum":"%s","manifestJson":{},"manifestCanonicalText":"{}",
			 "sourceRefs":{"schema_version":1,"companyProfile":{"revisionId":"%s","revisionEvidenceIds":[]},"evidence":[],"resources":[]}}
			""".formatted(s.analysis(), row.get("input_hash"), "b".repeat(64),
			a509.sai42.common.idempotency.RequestHasher.sha256("{}"), row.get("company_profile_revision_id"))));
		return attempt;
	}

	static long calls(a509.sai42.analysis.llm.persistence.LlmLedgerCommands.Attempt attempt) {
		return jdbc.queryForObject("SELECT count(*) FROM analysis_llm_ledger WHERE request_id=? AND kind='CALL'", Long.class, attempt.requestId());
	}

	@Test void storedResponseIsRevalidatedAfterRequeueWithoutAnotherPaidCall() throws Exception {
		var s = scenario();
		var item = currentClaim(s);
		var attempt = registerExtractionCall(s);
		var claim = LEDGER().claim(attempt, "worker-a", 1);
		LEDGER().prepareSend(claim, "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
		LEDGER().receive(claim, "{\"ok\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8), true, 11);
		expireLease(s.item());
		assertThat(requeue(s.item(), item.attempt(), 3)).as("응답이 보관된 호출은 재큐잉을 막지 않는다").isEqualTo("REQUEUED");

		Thread.sleep(1200); // 원장 점유(1초)가 끝나야 재검증 점유를 얻는다
		var resumed = LEDGER().resumeValidation(attempt, "recovery-a", 60);
		assertThat(resumed.token()).isNotEqualTo(claim.token());
		assertThat(jdbc.queryForMap("SELECT transport_status,validation_status,response_capture_complete FROM analysis_llm_ledger WHERE request_id=? AND kind='CALL'",
			attempt.requestId())).containsEntry("transport_status", "RECEIVED").containsEntry("validation_status", "NOT_VALIDATED")
			.containsEntry("response_capture_complete", true);
		assertThat(calls(attempt)).as("재검증은 같은 CALL의 보관 응답을 쓴다(새 유료 호출 없음)").isEqualTo(1L);
	}

	@Test void responseOverTheBudgetIsKeptTruncatedRejectedAndNeverReplayed() {
		// 보관 상한 4096B를 전제로 한다: 9.6 시험이 올려 둔 한도(8192B)가 남아 있어도 이 시험은 4096B로 되돌리고 시작한다
		configureLlmStages(4096, false);
		var s = scenario();
		var attempt = registerExtractionCall(s);
		var claim = LEDGER().claim(attempt, "worker-a", 60);
		LEDGER().prepareSend(claim, "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
		byte[] over = new byte[4097];
		java.util.Arrays.fill(over, (byte) 'a');
		assertThatThrownBy(() -> LEDGER().receive(claim, over, false, over.length))
			.as("보관 상한(4096B)을 넘는 바이트는 원장이 받지 않는다").hasMessageContaining("budget");
		byte[] truncated = java.util.Arrays.copyOf(over, 4096);
		LEDGER().receive(claim, truncated, false, 5000);
		assertThat(jdbc.queryForMap("""
			SELECT transport_status,validation_status,failure_kind,response_capture_complete,response_observed_bytes,response_sha256
			FROM analysis_llm_ledger WHERE request_id=? AND kind='CALL'""", attempt.requestId()))
			.containsEntry("transport_status", "RECEIVED").containsEntry("validation_status", "REJECTED")
			.containsEntry("failure_kind", "RESPONSE_TOO_LARGE").containsEntry("response_capture_complete", false)
			.containsEntry("response_observed_bytes", 5000L).containsEntry("response_sha256", null);
		assertThatThrownBy(() -> LEDGER().claim(attempt, "worker-b", 60)).as("잘린 응답은 같은 CALL로 다시 보내지 않는다")
			.isInstanceOf(org.springframework.dao.DataAccessException.class);
		assertThat(calls(attempt)).isEqualTo(1L);
	}

	@Test void missingByteBudgetsFailClosedBeforeTheRequestIsStored() {
		var s = scenario();
		var attempt = registerExtractionCall(s);
		String[] state = new String[1];
		tx.executeWithoutResult(st -> {
			var claim = LEDGER().claim(attempt, "worker-a", 60);
			// 이 TX 안에서만 상한을 지운다(롤백됨). 운영 기본값도 설정기 실행 전에는 NULL이다
			jdbc.execute("""
				CREATE OR REPLACE FUNCTION fn_be3_llm_limits(stage text) RETURNS jsonb
				LANGUAGE sql STABLE SET search_path=pg_catalog,public,pg_temp AS $$ SELECT NULL::jsonb $$""");
			try {
				jdbc.queryForObject("SELECT sp_be3_llm_record_call(?::uuid,?,?,?::jsonb)", UUID.class, attempt.requestId(), attempt.number(),
					"PREPARE_SEND", "{\"claimToken\":\"%s\",\"fencingSeq\":%d,\"requestBodyBase64\":\"e30=\",\"requestSha256\":\"%s\"}"
						.formatted(claim.token(), claim.fence(), a509.sai42.common.idempotency.RequestHasher.sha256("{}")));
			} catch (org.springframework.dao.DataAccessException failure) {
				state[0] = ((SQLException) failure.getMostSpecificCause()).getSQLState();
			}
			st.setRollbackOnly();
		});
		assertThat(state[0]).as("상한이 없으면 송신 준비 전에 55000으로 막는다").isEqualTo("55000");
		assertThat(jdbc.queryForObject("SELECT request_body_bytes IS NULL FROM analysis_llm_ledger WHERE request_id=? AND kind='CALL'",
			Boolean.class, attempt.requestId())).isTrue();
		assertThat(jdbc.queryForObject("SELECT fn_be3_llm_limits('EXTRACTION') IS NOT NULL", Boolean.class)).as("롤백으로 상한이 돌아온다").isTrue();
	}

	// ---- §12 재개 재검사(BE2 11-10 요청)·§3 과업 근거 칸(11-10): 입력 고정에서 유료 호출 전에 막는다 ----

	/** 무효화 처리 전에 재분석이 접수돼도, 공고(신청 단위 또는 부모)가 취소됐으면 입력 고정에서 보류하고 101 초안을 만들지 않는다. */
	@Test void inputFixingHoldsWhenTheNoticeOrItsParentWasCancelledBeforeInvalidation() {
		var fixer = evidencedFixer(new NamedParameterJdbcTemplate(jdbc));
		Claimed parentCancelled = claimed();
		tx.executeWithoutResult(st -> {
			jdbc.execute("SET LOCAL session_replication_role = replica"); // 테스트 전용: BE2 취소 함수 없이 상태만 바꾼다
			jdbc.update("UPDATE opportunity SET record_status='CANCELLED' WHERE id=(SELECT opportunity_id FROM opportunity_revision WHERE id=?)",
				parentCancelled.parentRevision());
		});
		assertThatThrownBy(() -> tx.execute(s -> fixer.fix(parentCancelled.claim(), portInput(parentCancelled, "READY_DATA"), VERSIONS)))
			.isInstanceOf(a509.sai42.analysis.llm.api.AssessmentFailure.class).hasMessageStartingWith("NOTICE_CANCELLED");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM company_opportunity_analyses WHERE analysis_job_item_id=?",
			Long.class, parentCancelled.claim().itemId())).isZero();

		Claimed unitCancelled = claimed();
		tx.executeWithoutResult(st -> {
			jdbc.execute("SET LOCAL session_replication_role = replica");
			jdbc.update("UPDATE opportunity SET record_status='CANCELLED' WHERE id=?", unitCancelled.unit());
		});
		assertThatThrownBy(() -> tx.execute(s -> fixer.fix(unitCancelled.claim(), portInput(unitCancelled, "READY_DATA"), VERSIONS)))
			.hasMessageStartingWith("NOTICE_CANCELLED");
	}

	/**
	 * §10 개발 6번: 입력 고정이 봉투 원문을 101 {@code fixed_input_json.envelope}에 남기고 {@code input_hash}는 그 봉투의 해시다.
	 * 9.6 대조용 과업 근거를 다시 읽을 수 있고, 해시가 봉투와 다르면 고정하지 않는다.
	 */
	@Test void inputFixingStoresTheEnvelopeWhoseHashIsTheInputHash() {
		var fixer = new a509.sai42.analysis.worker.AnalysisInputFixingRepository(new NamedParameterJdbcTemplate(jdbc));
		Claimed c = claimed();
		var base = portInput(c, "READY_DATA");
		UUID spanA = UUID.randomUUID(), spanB = UUID.randomUUID();
		var input = new a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput(base.noticeVersionId(), base.revisionNo(), base.bundleId(),
			base.pointerSeq(), base.contentHash(), base.eligibilityArea(), base.eligibilityRules(), base.criteriaArea(), base.criteria(),
			base.stages(), base.tasksArea(), List.of(
				new a509.sai42.analysis.input.NoticeFixedInputSource.CoreTask(c.adoption()[1], "A", null, null, null, List.of(spanA)),
				new a509.sai42.analysis.input.NoticeFixedInputSource.CoreTask(c.adoption()[2], "B", null, null, null, List.of(spanB))),
			base.weights());
		tx.executeWithoutResult(st -> {
			jdbc.execute("SET LOCAL session_replication_role = replica");
			jdbc.update("""
				UPDATE notice_result_set SET seal_schema_version='notice-result-set-seal/v2'
				WHERE id IN (SELECT result_set_id FROM notice_review_input_adoption a JOIN notice_adoption_bundle b ON b.review_snapshot_id=a.review_snapshot_id WHERE b.id=?)
				""", c.adoption()[0]);
		});
		var hashing = new a509.sai42.analysis.worker.EnvelopeAnalysisInputHashing(new NamedParameterJdbcTemplate(jdbc.getDataSource()),
			new a509.sai42.analysis.input.FixedInputEnvelopeAssembler.Catalog("criteria-catalog-v1", "be3-reason-codes/v1"));
		var envelope = hashing.envelope(c.claim(), input);
		String hash = a509.sai42.analysis.input.FixedInputEnvelope.inputHash(envelope);
		assertThatThrownBy(() -> new a509.sai42.analysis.worker.AnalysisInputFixingRepository.FixedVersions("v1", "fixture-model", "v1", "c".repeat(64),
			null, envelope)).as("해시가 봉투의 해시가 아니면 고정하지 않는다").isInstanceOf(IllegalArgumentException.class);
		var versions = new a509.sai42.analysis.worker.AnalysisInputFixingRepository.FixedVersions("v1", "fixture-model", "v1", hash, null, envelope);
		var draft = tx.execute(s -> fixer.fix(c.claim(), input, versions));
		assertThat(draft.inputHash()).isEqualTo(hash);
		String stored = jdbc.queryForObject("SELECT (fixed_input_json->'envelope')::text FROM company_opportunity_analyses WHERE id=?", String.class,
			draft.analysisId());
		assertThat(a509.sai42.analysis.input.JcsCanonicalizer.sha256(a509.sai42.analysis.input.JcsCanonicalizer.parse(stored)))
			.as("101에 남긴 봉투를 다시 정규화하면 input_hash").isEqualTo(hash);
		assertThat(fixer.envelopeTasks(draft.analysisId())).hasValue(Map.of(c.adoption()[1].toString(), List.of(spanA.toString()),
			c.adoption()[2].toString(), List.of(spanB.toString())));
		// 같은 점유의 재실행은 같은 초안을 돌려준다(같은 해시)
		assertThat(tx.execute(s -> fixer.fix(c.claim(), input, versions)).analysisId()).isEqualTo(draft.analysisId());
	}

	/**
	 * 점유에 프로필 버전이 없을 때 봉투를 만든 뒤 새 프로필이 확정돼도, 101은 봉투가 고정한 프로필(봉투 해시와 같은 버전)을 쓴다.
	 * 지금까지는 봉투와 101 저장이 "최신 확정본"을 따로 골라 해시는 v1·101 FK는 v2가 될 수 있었다.
	 */
	@Test void inputFixingUsesTheProfileVersionPinnedByTheEnvelopeEvenIfANewerOneIsFinalized() {
		var fixer = new a509.sai42.analysis.worker.AnalysisInputFixingRepository(new NamedParameterJdbcTemplate(jdbc));
		Claimed c = claimed();
		assertThat(c.claim().profileVersion()).as("이 경합은 점유에 프로필 버전이 없을 때 생긴다").isNull();
		var base = portInput(c, "READY_DATA");
		var input = new a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput(base.noticeVersionId(), base.revisionNo(), base.bundleId(),
			base.pointerSeq(), base.contentHash(), base.eligibilityArea(), base.eligibilityRules(), base.criteriaArea(), base.criteria(),
			base.stages(), base.tasksArea(), List.of(
				new a509.sai42.analysis.input.NoticeFixedInputSource.CoreTask(c.adoption()[1], "A", null, null, null, List.of(UUID.randomUUID())),
				new a509.sai42.analysis.input.NoticeFixedInputSource.CoreTask(c.adoption()[2], "B", null, null, null, List.of(UUID.randomUUID()))),
			base.weights());
		tx.executeWithoutResult(st -> {
			jdbc.execute("SET LOCAL session_replication_role = replica");
			jdbc.update("""
				UPDATE notice_result_set SET seal_schema_version='notice-result-set-seal/v2'
				WHERE id IN (SELECT result_set_id FROM notice_review_input_adoption a JOIN notice_adoption_bundle b ON b.review_snapshot_id=a.review_snapshot_id WHERE b.id=?)
				""", c.adoption()[0]);
		});
		var hashing = new a509.sai42.analysis.worker.EnvelopeAnalysisInputHashing(new NamedParameterJdbcTemplate(jdbc.getDataSource()),
			new a509.sai42.analysis.input.FixedInputEnvelopeAssembler.Catalog("criteria-catalog-v1", "be3-reason-codes/v1"));
		var envelope = hashing.envelope(c.claim(), input);
		assertThat(envelope.get("profile").get("profileVersion").asLong()).isEqualTo(1L);

		// 봉투를 만든 뒤, 입력 고정 전에 새 프로필(v2)이 확정된다
		UUID newer = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO company_profile_revisions(id,company_id,revision_no,schema_version,profile_status,profile_hash,
			    features_json,frozen_inputs_json,generation_policy_version,basis_at,finalized_at,change_reason,data_basis)
			VALUES(?,?,2,'v1','FINALIZED',?,'{"schema_version":1,"collection_state":{}}','{}','profile/v1',now(),now(),'TEST','COMPANY_SHARED')
			""", newer, c.company(), "d".repeat(64));

		var versions = new a509.sai42.analysis.worker.AnalysisInputFixingRepository.FixedVersions("v1", "fixture-model", "v1",
			a509.sai42.analysis.input.FixedInputEnvelope.inputHash(envelope), null, envelope);
		var draft = tx.execute(s -> fixer.fix(c.claim(), input, versions));
		assertThat(jdbc.queryForObject("""
			SELECT p.revision_no FROM company_opportunity_analyses a JOIN company_profile_revisions p ON p.id=a.company_profile_revision_id WHERE a.id=?
			""", Long.class, draft.analysisId())).as("101 프로필은 봉투가 고정한 v1(새로 확정된 v2가 아님)").isEqualTo(1L);
		// 봉투 없이 고정하던 이전 경로는 지금처럼 최신(v2)을 쓴다 — 봉투가 있을 때만 고정 버전을 따른다
		assertThat(a509.sai42.analysis.worker.AnalysisInputFixingRepository.profileVersion(c.claim(),
			new a509.sai42.analysis.worker.AnalysisInputFixingRepository.FixedVersions("v1", "m", "v1", "c".repeat(64)))).isNull();
		// 점유가 다른 버전을 가리키면 고정하지 않는다
		var pinnedClaim = new a509.sai42.analysis.worker.AnalysisItemClaimRepository.Claim(c.claim().itemId(), c.claim().jobId(), c.claim().companyId(),
			c.claim().noticeId(), c.claim().basis(), 2L, c.claim().noticeVersionNo(), c.claim().requestSequence(), c.claim().attempt(),
			c.claim().contextJson(), c.claim().rulesVersion(), c.claim().claimToken());
		assertThatThrownBy(() -> a509.sai42.analysis.worker.AnalysisInputFixingRepository.profileVersion(pinnedClaim, versions))
			.isInstanceOf(IllegalStateException.class).hasMessageContaining("differs from the claim");
	}

	/**
	 * 과업 근거: 근거가 빈 과업이 하나라도 있으면 보류한다. 모두 비어도 그 사실만으로는 대체하지 않는다.
	 * BE2가 ADOPTION_HAS_NO_013(채택 R에 과업 013 없음)을 줬고 대체 경로를 열었을 때만 고정하며, 그 상태를 고정 입력에 남긴다.
	 */
	@Test void inputFixingHoldsWhenOnlySomeAdoptedTasksCarryEvidence() {
		var fixer = new a509.sai42.analysis.worker.AnalysisInputFixingRepository(new NamedParameterJdbcTemplate(jdbc));
		Claimed partial = claimed();
		var base = portInput(partial, "READY_DATA");
		var tasks = List.of(
			new a509.sai42.analysis.input.NoticeFixedInputSource.CoreTask(partial.adoption()[1], "A", null, null, null, List.of(UUID.randomUUID())),
			new a509.sai42.analysis.input.NoticeFixedInputSource.CoreTask(partial.adoption()[2], "B", null, null, null));
		var withPartial = new a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput(base.noticeVersionId(), base.revisionNo(), base.bundleId(),
			base.pointerSeq(), base.contentHash(), base.eligibilityArea(), base.eligibilityRules(), base.criteriaArea(), base.criteria(),
			base.stages(), base.tasksArea(), tasks, base.weights());
		assertThatThrownBy(() -> tx.execute(s -> fixer.fix(partial.claim(), withPartial, VERSIONS)))
			.hasMessageStartingWith("TASK_EVIDENCE_EMPTY");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM company_opportunity_analyses WHERE analysis_job_item_id=?",
			Long.class, partial.claim().itemId())).isZero();

		Claimed none = claimed();
		assertThatThrownBy(() -> tx.execute(s -> fixer.fix(none.claim(), portInput(none, "READY_DATA"), VERSIONS)))
			.as("모두 비었다는 사실만으로는 대체하지 않는다").hasMessageStartingWith("TASK_EVIDENCE_EMPTY");

		// BE2가 "채택 R에 과업 013 없음"을 줬어도 대체 경로가 닫혀 있으면 보류한다
		Claimed noAdopted = claimed();
		var noAdoptedInput = withTasksArea(portInput(noAdopted, "READY_DATA"),
			new a509.sai42.analysis.input.NoticeFixedInputSource.Area(a509.sai42.analysis.input.NoticeFixedInputSource.AreaStatus.READY_DATA,
				null, null, null, a509.sai42.analysis.input.NoticeFixedInputSource.TaskEvidenceState.ADOPTION_HAS_NO_013));
		assertThatThrownBy(() -> tx.execute(s -> fixer.fix(noAdopted.claim(), noAdoptedInput, VERSIONS)))
			.hasMessageStartingWith("TASK_EVIDENCE_FALLBACK_CLOSED");

		// 대체 경로를 열면 그 입력만 고정하고, 근거 상태를 고정 입력에 남긴다
		var open = new a509.sai42.analysis.worker.AnalysisInputFixingRepository(new NamedParameterJdbcTemplate(jdbc), true);
		a509.sai42.analysis.worker.AnalysisExecutionPipeline.Draft draft = tx.execute(s -> open.fix(noAdopted.claim(), noAdoptedInput, VERSIONS));
		assertThat(jdbc.queryForObject("SELECT fixed_input_json#>>'{adoption,tasksArea,taskEvidenceState}' FROM company_opportunity_analyses WHERE id=?",
			String.class, draft.analysisId())).isEqualTo("ADOPTION_HAS_NO_013");
		Claimed stillNone = claimed();
		assertThatThrownBy(() -> tx.execute(s -> open.fix(stillNone.claim(), portInput(stillNone, "READY_DATA"), VERSIONS)))
			.as("열어도 BE2 확인이 없으면 보류").hasMessageStartingWith("TASK_EVIDENCE_EMPTY");
	}

	/** 포트 규칙: 근거 상태는 과업 영역 READY_DATA에만, ADOPTED_013이면 모든 과업에 근거, ADOPTION_HAS_NO_013이면 모든 과업이 빈 근거. */
	@Test void taskEvidenceStateMustAgreeWithTheTaskEvidence() {
		var input = portInput(claimed(), "READY_DATA");
		var adopted = new a509.sai42.analysis.input.NoticeFixedInputSource.Area(a509.sai42.analysis.input.NoticeFixedInputSource.AreaStatus.READY_DATA,
			null, null, null, a509.sai42.analysis.input.NoticeFixedInputSource.TaskEvidenceState.ADOPTED_013);
		assertThatThrownBy(() -> withTasksArea(input, adopted)).hasMessageContaining("ADOPTED_013");
		assertThat(withTasksArea(withTaskEvidence(input), adopted).tasksArea().taskEvidenceState()).isNotNull();
		var noAdopted = new a509.sai42.analysis.input.NoticeFixedInputSource.Area(a509.sai42.analysis.input.NoticeFixedInputSource.AreaStatus.READY_DATA,
			null, null, null, a509.sai42.analysis.input.NoticeFixedInputSource.TaskEvidenceState.ADOPTION_HAS_NO_013);
		assertThatThrownBy(() -> withTasksArea(withTaskEvidence(input), noAdopted)).hasMessageContaining("ADOPTION_HAS_NO_013");
		assertThatThrownBy(() -> new a509.sai42.analysis.input.NoticeFixedInputSource.Area(
			a509.sai42.analysis.input.NoticeFixedInputSource.AreaStatus.NOT_READY, null, null, null,
			a509.sai42.analysis.input.NoticeFixedInputSource.TaskEvidenceState.ADOPTED_013)).hasMessageContaining("READY_DATA");
	}

	static a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput withTasksArea(a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput in,
		a509.sai42.analysis.input.NoticeFixedInputSource.Area area) {
		return new a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput(in.noticeVersionId(), in.revisionNo(), in.bundleId(), in.pointerSeq(),
			in.contentHash(), in.eligibilityArea(), in.eligibilityRules(), in.criteriaArea(), in.criteria(), in.stages(), area, in.tasks(), in.weights());
	}

	/** 근거가 모두 빈 과업에 채택 013 근거(가짜 009 ID)를 채운다. 근거 규칙이 아닌 시험이 지금 보류 규칙에 걸리지 않게 한다. */
	static a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput withTaskEvidence(a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput in) {
		if (in.tasks().isEmpty() || in.tasks().stream().anyMatch(t -> !t.evidenceSpanIds().isEmpty())) return in;
		var tasks = in.tasks().stream().map(t -> new a509.sai42.analysis.input.NoticeFixedInputSource.CoreTask(t.taskId(), t.purpose(), t.technology(),
			t.deliverables(), t.scope(), List.of(UUID.nameUUIDFromBytes(("span:" + t.taskId()).getBytes(java.nio.charset.StandardCharsets.UTF_8))))).toList();
		return new a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput(in.noticeVersionId(), in.revisionNo(), in.bundleId(), in.pointerSeq(),
			in.contentHash(), in.eligibilityArea(), in.eligibilityRules(), in.criteriaArea(), in.criteria(), in.stages(), in.tasksArea(), tasks, in.weights());
	}

	/** 채택 013 근거를 채운 입력으로 고정하는 입력 고정 저장소(근거 규칙 밖의 시험용). */
	static a509.sai42.analysis.worker.AnalysisInputFixingRepository evidencedFixer(NamedParameterJdbcTemplate named) {
		return new a509.sai42.analysis.worker.AnalysisInputFixingRepository(named) {
			@Override
			public a509.sai42.analysis.worker.AnalysisExecutionPipeline.Draft fix(a509.sai42.analysis.worker.AnalysisItemClaimRepository.Claim claim,
				a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput input, a509.sai42.analysis.input.NoticeStructuredLimitSource limits,
				a509.sai42.analysis.worker.AnalysisInputFixingRepository.FixedVersions versions) {
				return super.fix(claim, withTaskEvidence(input), limits, versions);
			}
		};
	}

	/** §2(11-10): 정형 제한 판정 행을 RUNNING 101에 112로 저장한다. 같은 값 재저장은 그대로, 다른 판정은 거절. */
	@Test void structuredFilterRowsAreSavedOnceOnARunningAnalysis() {
		var fixer = evidencedFixer(new NamedParameterJdbcTemplate(jdbc));
		var filters = new a509.sai42.analysis.result.AnalysisFilterResultRepository(new NamedParameterJdbcTemplate(jdbc));
		Claimed c = claimed();
		a509.sai42.analysis.worker.AnalysisExecutionPipeline.Draft draft = tx.execute(s -> fixer.fix(c.claim(), portInput(c, "READY_DATA"), VERSIONS));
		var basis = a509.sai42.analysis.eligibility.StructuredEligibilityJudge.Basis.PUBLIC;
		var inputs = new a509.sai42.analysis.eligibility.ProfileEligibilityInputs(List.of(), List.of(), false, List.of(
			new a509.sai42.analysis.eligibility.ProfileEligibilityInputs.UsedItem("industryCodes", UUID.randomUUID(), "G2B_VENDOR", basis)), 0);
		var result = new a509.sai42.analysis.eligibility.StructuredEligibilityService.Result(
			new a509.sai42.analysis.eligibility.StructuredEligibilityJudge.Judgment(a509.sai42.analysis.eligibility.JudgmentStatus.COMPANY_INFO_REQUIRED, "INDUSTRY_UNKNOWN", basis),
			null,
			new a509.sai42.analysis.eligibility.StructuredEligibilityJudge.Judgment(a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED, "NOT_SANCTIONED", basis),
			new a509.sai42.analysis.eligibility.StructuredEligibilityService.Provenance(c.unitRevision(), c.parentRevision(),
				a509.sai42.analysis.input.NoticeStructuredLimitSource.Status.COLLECTED, "a".repeat(64),
				a509.sai42.analysis.input.NoticeStructuredLimitSource.Status.EMPTY, null), inputs);
		var rows = a509.sai42.analysis.eligibility.StructuredFilterResults.rows(result);

		tx.executeWithoutResult(s -> filters.save(draft.analysisId(), rows));
		tx.executeWithoutResult(s -> filters.save(draft.analysisId(), rows));
		assertThat(jdbc.queryForList("SELECT rule_code,application_status,reason_text FROM analysis_filter_results WHERE analysis_id=? ORDER BY rule_code",
			draft.analysisId())).extracting(r -> r.get("rule_code") + ":" + r.get("application_status") + ":" + r.get("reason_text"))
			.containsExactly("STRUCTURED_INDUSTRY:UNDETERMINED:INDUSTRY_UNKNOWN", "STRUCTURED_REGION:NOT_APPLICABLE:NO_STRUCTURED_LIMIT",
				"STRUCTURED_SANCTION:PASSED:NOT_SANCTIONED");
		assertThat(filters.statuses(draft.analysisId())).containsExactly(a509.sai42.analysis.eligibility.FilterResultJudge.Status.UNDETERMINED,
			a509.sai42.analysis.eligibility.FilterResultJudge.Status.NOT_APPLICABLE, a509.sai42.analysis.eligibility.FilterResultJudge.Status.PASSED);
		assertThat(jdbc.queryForObject("SELECT basis_refs_json->0->>'sourceVersionId' FROM analysis_filter_results WHERE analysis_id=? AND rule_code='STRUCTURED_INDUSTRY'",
			String.class, draft.analysisId())).isEqualTo(c.parentRevision().toString());

		var changed = a509.sai42.analysis.eligibility.StructuredFilterResults.rows(new a509.sai42.analysis.eligibility.StructuredEligibilityService.Result(
			new a509.sai42.analysis.eligibility.StructuredEligibilityJudge.Judgment(a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED, "INDUSTRY_HELD", basis),
			null, result.sanction(), result.provenance(), inputs));
		assertThatThrownBy(() -> tx.executeWithoutResult(s -> filters.save(draft.analysisId(), changed)))
			.isInstanceOf(IllegalStateException.class).hasMessageContaining("another judgment");
	}

	// ---- §2·§11 자격 전용 결과(11-10, V202611101430_03): 결과 저장소 → 최종화 ----

	/**
	 * BE2 표본 분석 하나를 원장에 등록된 자격 전용 결과로 저장한다(최종화 직전까지).
	 * 검증된 분류 호출 → 계획 등록(자격 요약 = planSummary) → 저장 부품(`AnalysisResultPersistence`)으로 102(논리 묶음 포함)·110(미평가)·103·101 요약.
	 */
	/** 과업 결과 모양(V202611121600_03): 정상 비교 / 첫 과업 정상 비교 불가 / 참가 제한(9.6 미실행·103 0행) */
	/** COMPARISON_MISSING: 과업은 NORMAL과 같고, 두 번째 잎을 비교 정보 없음(해당 없음)으로 판정한다(11-15). */
	enum TaskMode { NORMAL, NON_COMPARABLE, RESTRICTED, COMPARISON_MISSING }

	static String appRuntimeRoleName;

	/**
	 * 운영 앱 런타임 역할 대역: 설정기({@code sp_configure_be3_runtime_role})를 적용하고, BE3 밖 표는 운영 공통 부여처럼
	 * 읽고 쓰게 둔다(after-migration-grants.sql). BE3 표·원장은 설정기가 연 만큼만 쓴다(원장 표 SELECT 없음).
	 */
	static synchronized String appRuntimeRole() {
		if (appRuntimeRoleName != null) return appRuntimeRoleName;
		String role = "be3_app_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
		jdbc.execute("CREATE ROLE " + role + " NOLOGIN");
		jdbc.queryForList("SELECT sp_configure_be3_runtime_role('" + role + "')");
		jdbc.execute("""
			DO $$ DECLARE t record; BEGIN
			  FOR t IN SELECT c.relname FROM pg_class c WHERE c.relnamespace='public'::regnamespace AND c.relkind IN ('r','p')
			    AND c.relname <> 'flyway_schema_history' AND c.relname <> ALL(ARRAY['quality_policies','company_opportunity_analyses',
			      'eligibility_results','requirement_results','evaluation_preparation_results','analysis_evidence_links','analysis_filter_results',
			      'analysis_jobs','analysis_job_items','analysis_job_dispatches','analysis_invalidations','current_recommendations',
			      'recommendation_changes','analysis_llm_ledger','analysis_correction_observations']) LOOP
			    EXECUTE format('GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE public.%I TO %I', t.relname, '""" + role + """
			');
			  END LOOP; END $$""");
		appRuntimeRoleName = role;
		return role;
	}

	static UUID eligibilityOnlyDraft(UUID parent, a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput port, String planSummary) {
		return eligibilityOnlyDraft(parent, port, planSummary, TaskMode.NORMAL);
	}

	static UUID eligibilityOnlyDraft(UUID parent, a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput port, String planSummary, TaskMode mode) {
		var inputs = eligibilityOnlyInputs(parent, port, planSummary, mode);
		var persistence = new a509.sai42.analysis.result.AnalysisResultPersistence(
			new a509.sai42.analysis.result.AnalysisResultRepository(new NamedParameterJdbcTemplate(jdbc)), new NamedParameterJdbcTemplate(jdbc));
		// 결과 저장은 운영 앱 런타임 역할(설정기 적용)로 돈다 — 원장 표를 직접 읽지 못해도 소유자 함수로 결과 문서를 만든다
		// (별도 로그인 역할 연결로 저장·최종화까지 도는 시험: Be3AppRuntimeRoleResultSaveTest)
		String app = appRuntimeRole();
		tx.executeWithoutResult(s -> {
			jdbc.execute("SET LOCAL ROLE " + app);
			inputs.persistWith(persistence);
		});
		if (mode != TaskMode.RESTRICTED) {
			assertThat(jdbc.queryForList("SELECT DISTINCT input_refs_json::text FROM requirement_results WHERE analysis_id=?", String.class, inputs.analysis()))
				.containsExactly("[{\"id\": \"" + LINKED_PROJECT + "\", \"type\": \"COMPANY_PROJECT\"}]");
		}
		return inputs.analysis();
	}

	/** 자격 전용 결과 저장 직전까지(원장 분류 호출·계획 등록, 근거 누락·다른 프로필 근거 거절 확인). 저장은 호출자가 한다. */
	static EligibilityOnlyInputs eligibilityOnlyInputs(UUID parent, a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput port, String planSummary,
		TaskMode mode) {
		return eligibilityOnlyInputs(parent,port,planSummary,mode,false,true);
	}

	static EligibilityOnlyInputs eligibilityOnlyInputs(UUID parent, a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput port, String planSummary,
		TaskMode mode,boolean adoptedInput,boolean methodValidated) {
        return eligibilityOnlyInputs(parent,port,planSummary,mode,adoptedInput,methodValidated,false);
    }
    static EligibilityOnlyInputs eligibilityOnlyInputs(UUID parent,a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput port,String planSummary,
        TaskMode mode,boolean adoptedInput,boolean methodValidated,boolean scopedInput) {
        return eligibilityOnlyInputs(parent,port,planSummary,mode,adoptedInput,methodValidated,scopedInput,"ELIGIBILITY");
    }
    static EligibilityOnlyInputs eligibilityOnlyInputs(UUID parent,a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput port,String planSummary,
        TaskMode mode,boolean adoptedInput,boolean methodValidated,boolean scopedInput,String reviewScope) {
        return eligibilityOnlyInputs(parent,port,planSummary,mode,adoptedInput,methodValidated,scopedInput,reviewScope,"extraction-v6","extraction-response-v4-scoped");
    }
    /** scopedPrompt/scopedSchema: the recorded EXTRACTION manifest pair (v6 extraction or the adopted-input v2 method review). */
    static EligibilityOnlyInputs eligibilityOnlyInputs(UUID parent,a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput port,String planSummary,
        TaskMode mode,boolean adoptedInput,boolean methodValidated,boolean scopedInput,String reviewScope,String scopedPrompt,String scopedSchema) {
		var named = new NamedParameterJdbcTemplate(jdbc);
		var fixer = evidencedFixer(named);
		ManifestClaim claim = claimUnder(parent);
		var methodManifest=JSON.readTree("{\"extraction\":{\"promptVersion\":\"notice-methods-v1\",\"responseSchemaVersion\":\"notice-methods-response-v1\"}}");
		// adopted v2 without scoped persistence: ELIGIBILITY_ONLY with the v2 call shape (reviewScope NONE/UNRESOLVED/PARTIAL_DOC/issue scope)
		boolean adoptedV2=!scopedInput&&adoptedInput&&(scopedPrompt.startsWith("notice-methods-v2")||scopedPrompt.startsWith("notice-methods-v3"));
		if(scopedInput||adoptedV2)methodManifest=JSON.readTree("{\"extraction\":{\"promptVersion\":\""+scopedPrompt+"\",\"responseSchemaVersion\":\""+scopedSchema+"\"}}");
        String methodCanonical=a509.sai42.analysis.llm.api.CanonicalHashing.canonicalJson(methodManifest);
		String methodChecksum=a509.sai42.common.idempotency.RequestHasher.sha256(methodCanonical);
		var identity=a509.sai42.analysis.worker.AnalysisExecutionIdentity.forItem(claim.claim().itemId(),claim.claim().requestSequence(),"criteria-catalog-v1","classification-policy-v1","rubric/v1",methodChecksum);
		var versions=adoptedInput?new a509.sai42.analysis.worker.AnalysisInputFixingRepository.FixedVersions(VERSIONS.policyVersion(),VERSIONS.modelVersion(),VERSIONS.promptVersion(),VERSIONS.inputHash(),identity):VERSIONS;
		UUID analysis = tx.execute(s -> fixer.fix(claim.claim(), port, versions)).analysisId();
		configureLlmBudget();
		var row = jdbc.queryForMap("SELECT input_hash,company_profile_revision_id FROM company_opportunity_analyses WHERE id=?", analysis);
		String classificationCanonical=adoptedInput?"{\"classification\":{\"promptVersion\":\"classification-v5\"}}":"{}";
		String manifestChecksum = a509.sai42.common.idempotency.RequestHasher.sha256(classificationCanonical);
		if(adoptedInput){
			var methodAttempt=new a509.sai42.analysis.llm.persistence.LlmLedgerCommands.Attempt(identity.extractionRequestId(),1);
			LEDGER().registerCall(methodAttempt,JSON.readTree("""
				{"analysisId":"%s","stage":"EXTRACTION","inputHash":"%s","inputChecksum":"%s","manifestChecksum":"%s",
				"manifestJson":%s,"manifestCanonicalText":%s,"sourceRefs":{"schema_version":1,"companyProfile":{"revisionId":"%s","revisionEvidenceIds":[]},"evidence":[],"resources":[]}}
				""".formatted(analysis,row.get("input_hash"),"c".repeat(64),methodChecksum,methodCanonical,JSON.writeValueAsString(methodCanonical),row.get("company_profile_revision_id"))));
			var methodCall=LEDGER().claim(methodAttempt,"worker-a",60);LEDGER().prepareSend(methodCall,"{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
			LEDGER().receive(methodCall,"{\"ok\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8),true,11);
			if(methodValidated)LEDGER().validate(methodCall,a509.sai42.analysis.llm.persistence.LlmLedgerCommands.ValidationStatus.VALIDATED,
                scopedInput||adoptedV2?JSON.valueToTree(java.util.Map.of("unresolved","UNRESOLVED".equals(reviewScope)?java.util.List.of("미판독 표"):java.util.List.of(),
                    "methods",scopedPrompt.startsWith("notice-methods")?java.util.List.of(java.util.Map.of("method","QUALITATIVE")):java.util.List.of(),
                    "documents",java.util.List.of(java.util.Map.of("status","PARTIAL_DOC".equals(reviewScope)?"PARTIAL":"COMPLETE")),
                    "review",java.util.Map.of("issues",java.util.Set.of("NONE","UNRESOLVED","PARTIAL_DOC").contains(reviewScope)?java.util.List.of():java.util.List.of(java.util.Map.of("scope",reviewScope,"reason","SOURCE_CONFLICT","candidateIds",java.util.List.of("OFFICIAL_SCORING".equals(reviewScope)?"crit-1":"elig-1"),"citations",java.util.List.of(java.util.Map.of("page",1,"location","fixture","quote","source condition")))),"processingNotes",java.util.List.of())))
                    :JSON.readTree("{\"methods\":[{\"method\":\"QUALITATIVE\"}]}"),null,null);
		}
		var attempt = new a509.sai42.analysis.llm.persistence.LlmLedgerCommands.Attempt(UUID.randomUUID(), 1);
		LEDGER().registerCall(attempt, JSON.readTree("""
			{"analysisId":"%s","stage":"CLASSIFICATION","inputHash":"%s","inputChecksum":"%s",
			 "manifestChecksum":"%s","manifestJson":%s,"manifestCanonicalText":%s,
			 "sourceRefs":{"schema_version":1,"companyProfile":{"revisionId":"%s","revisionEvidenceIds":[]},"evidence":[],"resources":[]}}
			""".formatted(analysis, row.get("input_hash"), "b".repeat(64), manifestChecksum,classificationCanonical,JSON.writeValueAsString(classificationCanonical),row.get("company_profile_revision_id"))));
		var call = LEDGER().claim(attempt, "worker-a", 60);
		LEDGER().prepareSend(call, "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
		LEDGER().receive(call, "{\"ok\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8), true, 11);
		LEDGER().validate(call, a509.sai42.analysis.llm.persistence.LlmLedgerCommands.ValidationStatus.VALIDATED, JSON.readTree(
			"{\"classificationRequestId\":\"%s\",\"inputHash\":\"%s\"}".formatted(attempt.requestId(), row.get("input_hash"))), null, null);

		UUID planId = UUID.randomUUID();
		String canonical = jdbc.queryForObject("""
			SELECT jsonb_build_object('planId',?::text,'planVersion','plan/v1','planHash',NULL,'analysisId',a.id,'inputHash',a.input_hash,
			    'classificationRequestId',?::text,'fixedVersions',jsonb_build_object('profileRevisionId',p.id,'profileVersion',p.revision_no,
			        'profileHash',p.profile_hash,'noticeVersionId',n.id,'noticeVersionNo',n.revision_no,'adoptionGeneration',1,
			        'noticeInputHash',n.input_hash,'structureVersion',n.structure_version,'canonicalHash',n.canonical_hash),
			    'manifestChecksum',?::text,'rubricVersion','rubric/v1',
			    'eligibility',jsonb_build_object('summary',?::text,'judgments','{}'::jsonb,'reviewRequired',false),
			    'officialItems','[]'::jsonb,'bonusItems','[]'::jsonb,'deferredItems','[]'::jsonb,'status','READY')::text
			FROM company_opportunity_analyses a JOIN company_profile_revisions p ON p.id=a.company_profile_revision_id
			JOIN opportunity_revision n ON n.id=a.opportunity_revision_id WHERE a.id=?""", String.class,
			planId.toString(), attempt.requestId().toString(), manifestChecksum, planSummary, analysis);
        if(scopedInput) {
            var plan=(tools.jackson.databind.node.ObjectNode)JSON.readTree(canonical);
            plan.put("status","BLOCKED");
            plan.set("deferredItems",JSON.valueToTree(port.criteria().stream().map(c->java.util.Map.of("itemRef",c.criterionId().toString(),"kind","OFFICIAL","reason","SOURCE_REVIEW_REQUIRED:EXTRACTION_SCOPE")).toList()));
            canonical=JSON.writeValueAsString(plan);
        }
		String planHash = a509.sai42.common.idempotency.RequestHasher.sha256(canonical);
		jdbc.queryForObject("SELECT sp_be3_llm_register_plan(?::uuid,jsonb_set(?::jsonb,'{planHash}',to_jsonb(?::text)),?,?::jsonb,?)",
			UUID.class, analysis, canonical, planHash, canonical,classificationCanonical,classificationCanonical);

		// 자격 트리: 첫 조건만 회사 정보 필요, 나머지 충족. NOT 묶음은 해당 없음으로 둔다(NOT은 항상 원문 확인 필요로 조합됨)
		Map<UUID, List<a509.sai42.analysis.input.NoticeFixedInputSource.EligibilityRule>> children = new java.util.LinkedHashMap<>();
		for (var r : port.eligibilityRules()) children.computeIfAbsent(r.parentRuleId(), k -> new java.util.ArrayList<>()).add(r);
		UUID firstLeaf = port.eligibilityRules().stream().filter(r -> !"LOGICAL".equals(r.kind())).findFirst().orElseThrow().ruleId();
		UUID missingLeaf = mode == TaskMode.COMPARISON_MISSING ? port.eligibilityRules().stream().filter(r -> !"LOGICAL".equals(r.kind()))
			.skip(1).findFirst().orElseThrow().ruleId() : null;
		var composer = new a509.sai42.analysis.eligibility.EligibilityComposer();
		var leafStatus = mode == TaskMode.RESTRICTED ? a509.sai42.analysis.eligibility.JudgmentStatus.PARTICIPATION_RESTRICTED
			: scopedInput&&"OFFICIAL_SCORING".equals(reviewScope)?a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED
            : adoptedInput?a509.sai42.analysis.eligibility.JudgmentStatus.SOURCE_REVIEW_REQUIRED:a509.sai42.analysis.eligibility.JudgmentStatus.COMPANY_INFO_REQUIRED;
        var composed = composer.compose(children.get(null).stream().map(r -> ruleNode(r, children, firstLeaf, leafStatus, missingLeaf)).toList());
        var outcome = scopedInput?a509.sai42.analysis.llm.application.ScopedSourceReview.preserveSourceReview(composed):composed;

		var rules = new a509.sai42.analysis.rules.AnalysisRules("task-fit-v1", "c".repeat(64), new java.math.BigDecimal("0.5"),
			new java.math.BigDecimal("0.7"), new java.math.BigDecimal("0.4"), Map.of("DIRECT", java.math.BigDecimal.ONE,
			"PARTIAL", new java.math.BigDecimal("0.6"), "INDIRECT", new java.math.BigDecimal("0.3"), "NO_EVIDENCE", java.math.BigDecimal.ZERO));
		// 9.6이 과업에 연결한 회사 실적 ID는 과업 결과 input_refs_json에 남는다(8.1 유사 실적 건수, FE 11-11)
		UUID linkedProject = UUID.fromString("00000000-0000-0000-0000-0000000000aa");
		UUID firstTask = port.tasks().getFirst().taskId();
		UUID profileEvidence = UUID.randomUUID();
		List<a509.sai42.analysis.taskfit.TaskRelevance> relevances = mode == TaskMode.RESTRICTED ? List.of() : port.tasks().stream().map(t ->
			mode == TaskMode.NON_COMPARABLE && t.taskId().equals(firstTask)
				? new a509.sai42.analysis.taskfit.TaskRelevance(t.taskId(), false, null, "NOTICE_TEXT_AMBIGUOUS", new java.math.BigDecimal("0.5"),
					java.util.Set.of(), java.util.Set.of(linkedProject))
				: new a509.sai42.analysis.taskfit.TaskRelevance(t.taskId(), true, adoptedInput?a509.sai42.analysis.taskfit.TaskRelevance.Relevance.DIRECT:a509.sai42.analysis.taskfit.TaskRelevance.Relevance.NO_EVIDENCE, null,
					new java.math.BigDecimal("0.5"), adoptedInput?java.util.Set.of(profileEvidence):java.util.Set.of(), java.util.Set.of(linkedProject))).toList();
		var decisions = new a509.sai42.analysis.taskfit.AnalysisDecisionService();
		var decision = mode == TaskMode.RESTRICTED ? decisions.decideWithoutTaskFit(outcome, List.of(), rules)
			: decisions.decide(outcome, List.of(), relevances, rules);
		var fit = new a509.sai42.analysis.taskfit.TaskFitAssessmentStage.Assessment(relevances, decision,
			new a509.sai42.analysis.taskfit.SortingBasisFactory().create(decision.group(), decision.taskFit(), decision.confirmationRatio(), null),
			"model/v1", "prompt/v1", rules.version(), rules.checksum(),
			new a509.sai42.analysis.taskfit.TaskFitAssessmentStage.WeightBasis("EQUAL", "equal-weight/v1"));
		// 충족 판정마다 기업 근거(056) 하나를 연결한다(최종화 조건)
		UUID company = claim.claim().companyId();
		UUID user = UUID.randomUUID(), supplement = UUID.randomUUID(), evidence = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO users(id,email_normalized,email_domain,display_name,password_hash,service_role,account_status,email_verified_at)
			VALUES(?,?,'example.test','Fixture','not-a-password','USER','ACTIVE',now())""", user, user + "@example.test");
		jdbc.update("""
			INSERT INTO user_supplements(id,company_id,author_user_id,field_code,value_json,scope_json,supplement_type,verification_status,
			    submitted_at,item_id,item_version,item_status)
			VALUES(?,?,?,'annualRevenue','100','{}','DIRECT_INPUT','UNVERIFIED',now(),?,1,'ACTIVE')""", supplement, company, user, UUID.randomUUID());
		jdbc.update("""
			INSERT INTO company_evidence(id,company_id,user_supplement_id,evidence_type,title,structured_value_json,verification_status,
			    content_hash,availability_status) VALUES(?,?,?,'FINANCIAL','Fixture','{}','UNVERIFIED',?,'AVAILABLE')""",
			evidence, company, supplement, "e".repeat(64));
		jdbc.update("""
			INSERT INTO company_profile_revision_evidence(id,company_profile_revision_id,company_evidence_id,evidence_role,included_reason,evidence_hash)
			VALUES(?,?,?,'GENERAL','TEST',?)""", profileEvidence, row.get("company_profile_revision_id"), evidence, "e".repeat(64));
		// 계획의 판정은 잎 조건과 해당 없음으로 둔 NOT 묶음만 준다. AND·OR 묶음은 저장 부품이 고정 대상의 010 트리로 재조합한다.
		Map<UUID, a509.sai42.analysis.eligibility.JudgmentStatus> planJudgments = new java.util.LinkedHashMap<>();
		for (var r : port.eligibilityRules()) {
			if (!"LOGICAL".equals(r.kind()) || "NOT".equals(r.logicalOperator())) planJudgments.put(r.ruleId(), outcome.judgments().get(r.ruleId()));
		}
		// 충족한 잎 조건의 근거는 자격 전용 결과가 실어 온다(2단계 분류가 인용한 기업 근거). 별도 근거 출처는 쓰지 않는다
		Map<UUID, java.util.Set<UUID>> classified = new java.util.LinkedHashMap<>();
		planJudgments.forEach((rule, status) -> {
			if (status == a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED) classified.put(rule, java.util.Set.of(profileEvidence));
		});
		var persistence = new a509.sai42.analysis.result.AnalysisResultPersistence(new a509.sai42.analysis.result.AnalysisResultRepository(named), named);
		var only = new a509.sai42.analysis.worker.LlmAnalysisExecutionPipeline.EligibilityOnly(analysis, (String) row.get("input_hash"), planId, planHash,
			outcome.summary(), planJudgments, classified,List.of(),scopedInput);
		// 근거가 빠진 충족 조건이 있으면 저장하지 않고 보류하고, 다른 프로필 버전의 근거는 거절한다
		var withoutEvidence = new a509.sai42.analysis.worker.LlmAnalysisExecutionPipeline.EligibilityOnly(analysis, (String) row.get("input_hash"), planId,
			planHash, outcome.summary(), planJudgments,Map.of(),List.of(),scopedInput);
		assertThatThrownBy(() -> tx.executeWithoutResult(s -> persistence.persistEligibilityOnly(withoutEvidence)))
			.isInstanceOf(a509.sai42.analysis.llm.api.AssessmentFailure.class).hasMessageContaining("ELIGIBILITY_EVIDENCE_MISSING");
		Map<UUID, java.util.Set<UUID>> foreign = new java.util.LinkedHashMap<>();
		classified.keySet().forEach(rule -> foreign.put(rule, java.util.Set.of(UUID.randomUUID())));
		var foreignEvidence = new a509.sai42.analysis.worker.LlmAnalysisExecutionPipeline.EligibilityOnly(analysis, (String) row.get("input_hash"), planId,
			planHash, outcome.summary(), planJudgments, foreign,List.of(),scopedInput);
		assertThatThrownBy(() -> tx.executeWithoutResult(s -> persistence.persistEligibilityOnly(foreignEvidence)))
			.hasMessageContaining("outside the fixed company profile revision");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM eligibility_results WHERE analysis_id=?", Long.class, analysis)).isZero();
		assertThat(outcome.summary()).isEqualTo(leafStatus);
		return new EligibilityOnlyInputs(analysis, only, fit);
	}

	/** 자격 전용 결과 저장 직전까지 마친 RUNNING 101과 저장할 값(원장 계획 등록·과업 적합도 포함). */
	record EligibilityOnlyInputs(UUID analysis, a509.sai42.analysis.worker.LlmAnalysisExecutionPipeline.EligibilityOnly only,
		a509.sai42.analysis.taskfit.TaskFitAssessmentStage.Assessment fit) {
		void persistWith(a509.sai42.analysis.result.AnalysisResultPersistence persistence) {
			persistence.persistEligibilityOnly(only);
			persistence.persistTaskFit(analysis, fit);
		}
	}

	/** 9.6이 과업에 연결한 회사 실적 ID(픽스처 고정값). */
	static final UUID LINKED_PROJECT = UUID.fromString("00000000-0000-0000-0000-0000000000aa");

	static a509.sai42.analysis.eligibility.EligibilityComposer.Node ruleNode(a509.sai42.analysis.input.NoticeFixedInputSource.EligibilityRule rule,
		Map<UUID, List<a509.sai42.analysis.input.NoticeFixedInputSource.EligibilityRule>> children, UUID infoRequired) {
		return ruleNode(rule, children, infoRequired, a509.sai42.analysis.eligibility.JudgmentStatus.COMPANY_INFO_REQUIRED);
	}

	static a509.sai42.analysis.eligibility.EligibilityComposer.Node ruleNode(a509.sai42.analysis.input.NoticeFixedInputSource.EligibilityRule rule,
		Map<UUID, List<a509.sai42.analysis.input.NoticeFixedInputSource.EligibilityRule>> children, UUID infoRequired,
		a509.sai42.analysis.eligibility.JudgmentStatus infoStatus) {
		return ruleNode(rule, children, infoRequired, infoStatus, null);
	}

	/** @param missingLeaf 비교 정보 없음으로 해당 없음 처리할 잎(서버 판정과 같이 하위가 모두 해당 없음인 묶음도 해당 없음). 없으면 null */
	static a509.sai42.analysis.eligibility.EligibilityComposer.Node ruleNode(a509.sai42.analysis.input.NoticeFixedInputSource.EligibilityRule rule,
		Map<UUID, List<a509.sai42.analysis.input.NoticeFixedInputSource.EligibilityRule>> children, UUID infoRequired,
		a509.sai42.analysis.eligibility.JudgmentStatus infoStatus, UUID missingLeaf) {
		boolean logical = "LOGICAL".equals(rule.kind());
		var kids = children.getOrDefault(rule.ruleId(), List.of()).stream().map(r -> ruleNode(r, children, infoRequired, infoStatus, missingLeaf)).toList();
		if (!logical) {
			boolean missing = rule.ruleId().equals(missingLeaf);
			return new a509.sai42.analysis.eligibility.EligibilityComposer.Node(rule.ruleId(), rule.mandatory(), missing, null,
				missing ? null : rule.ruleId().equals(infoRequired) ? infoStatus : a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED, kids);
		}
		var operator = a509.sai42.analysis.eligibility.EligibilityComposer.Operator.valueOf(rule.logicalOperator());
		return new a509.sai42.analysis.eligibility.EligibilityComposer.Node(rule.ruleId(), rule.mandatory(),
			operator == a509.sai42.analysis.eligibility.EligibilityComposer.Operator.NOT
				|| a509.sai42.analysis.eligibility.EligibilityComposer.Node.noApplicableChild(kids), operator, null, kids);
	}

	/** 11-15: 비교 정보가 없어 해당 없음으로 판정한 잎이 있어도 저장·최종화가 받아들이고, 그 잎은 102에 해당 없음으로 남는다. */
	@Test void comparisonMissingLeafIsStoredAsNotApplicableAndFinalizes() throws Exception {
		var file = replayManifest(manifestFile("3_ready_with_evidence.json"));
		var port = JSON.treeToValue(file.get("be3Port"), a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput.class);
		UUID parent = evidenceManifestParent(file);
		UUID missingLeaf = port.eligibilityRules().stream().filter(r -> !"LOGICAL".equals(r.kind())).skip(1).findFirst().orElseThrow().ruleId();

		UUID analysis = eligibilityOnlyDraft(parent, port, "COMPANY_INFO_REQUIRED", TaskMode.COMPARISON_MISSING);

		assertThat(jdbc.queryForObject(FINALIZE, String.class, analysis, UUID.randomUUID(), UUID.randomUUID(), "analysis:" + analysis + ":1"))
			.isEqualTo("PUBLISHED");
		assertThat(jdbc.queryForMap("""
			SELECT is_not_applicable, judgment_status::text AS status FROM eligibility_results WHERE analysis_id=? AND eligibility_rule_id=?""",
			analysis, missingLeaf)).containsEntry("is_not_applicable", true).containsEntry("status", null);
		assertThat(jdbc.queryForObject("SELECT eligibility_summary::text FROM company_opportunity_analyses WHERE id=?", String.class, analysis))
			.isEqualTo("COMPANY_INFO_REQUIRED");
	}

	@Test void eligibilityOnlyResultIsStoredByTheRepositoryAndPublishedWithoutScoring() throws Exception {
		var file = replayManifest(manifestFile("3_ready_with_evidence.json"));
		var port = JSON.treeToValue(file.get("be3Port"), a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput.class);
		UUID parent = evidenceManifestParent(file);

		UUID analysis = eligibilityOnlyDraft(parent, port, "COMPANY_INFO_REQUIRED");
		assertThat(jdbc.queryForObject(FINALIZE, String.class, analysis, UUID.randomUUID(), UUID.randomUUID(), "analysis:" + analysis + ":1"))
			.as("채점 호출 없이 자격 결과와 과업 적합도로 게시된다").isEqualTo("PUBLISHED");
		var stored = jdbc.queryForMap("""
			SELECT a.analysis_status::text AS status, a.eligibility_summary::text AS eligibility, a.model_output_json->>'result_kind' AS kind,
			    a.adopted_plan_id::text AS adopted, a.model_output_json->>'planRowId' AS plan_row,
			    (SELECT count(*) FROM eligibility_results e WHERE e.analysis_id=a.id) AS rules,
			    (SELECT count(*) FROM evaluation_preparation_results e WHERE e.analysis_id=a.id AND e.preparation_status::text='NOT_EVALUATED') AS criteria,
			    (SELECT count(*) FROM requirement_results r WHERE r.analysis_id=a.id) AS tasks,
			    (SELECT count(*) FROM analysis_llm_ledger l WHERE l.analysis_id=a.id AND l.kind='CALL' AND l.stage='SCORING') AS scoring
			FROM company_opportunity_analyses a WHERE a.id=?""", analysis);
		assertThat(stored).containsEntry("status", "SUCCEEDED").containsEntry("eligibility", "COMPANY_INFO_REQUIRED")
			.containsEntry("kind", "ELIGIBILITY_ONLY").containsEntry("rules", 9L).containsEntry("criteria", 5L).containsEntry("tasks", 2L)
			.containsEntry("scoring", 0L);
		assertThat(stored.get("adopted")).isNotNull().isEqualTo(stored.get("plan_row"));

		// 자격 충족 계획은 자격 전용으로 닫을 수 없다(채점을 건너뛰는 우회 차단)
		UUID bypass = eligibilityOnlyDraft(parent, port, "SATISFIED");
		assertThatThrownBy(() -> jdbc.queryForObject(FINALIZE, String.class, bypass, UUID.randomUUID(), UUID.randomUUID(), "analysis:" + bypass + ":1"))
			.hasMessageContaining("Eligibility-only result/plan mismatch");
		assertThat(jdbc.queryForObject("SELECT analysis_status::text FROM company_opportunity_analyses WHERE id=?", String.class, bypass))
			.isEqualTo("RUNNING");
	}

	/**
	 * V202611121600_03(AI 수용안 11-11 → BE3 확정): 정상 비교 불가 과업은 103에 comparable=false·관련도 없음·사유로 남고 게시된다(0점 아님).
	 * 참가 제한은 9.6 없이 103 0행·적합도 UNDETERMINED로 게시되고, 그 모양이 아니면(일부 103만 있는 등) 최종화가 거절한다.
	 */
	@Test void nonComparableTasksAreStoredAndParticipationRestrictionPublishesWithoutTaskResults() throws Exception {
		var file = replayManifest(manifestFile("3_ready_with_evidence.json"));
		var port = JSON.treeToValue(file.get("be3Port"), a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput.class);
		UUID parent = evidenceManifestParent(file);

		UUID nonComparable = eligibilityOnlyDraft(parent, port, "COMPANY_INFO_REQUIRED", TaskMode.NON_COMPARABLE);
		var rows = jdbc.queryForList("""
			SELECT comparable, relevance_status::text AS relevance, non_comparable_reason AS reason FROM requirement_results
			WHERE analysis_id=? ORDER BY comparable""", nonComparable);
		assertThat(rows).hasSize(port.tasks().size());
		assertThat(rows.getFirst()).containsEntry("comparable", false).containsEntry("relevance", null).containsEntry("reason", "NOTICE_TEXT_AMBIGUOUS");
		assertThat(rows.subList(1, rows.size())).allSatisfy(r -> assertThat(r).containsEntry("comparable", true).containsEntry("relevance", "NO_EVIDENCE"));
		assertThat(jdbc.queryForObject(FINALIZE, String.class, nonComparable, UUID.randomUUID(), UUID.randomUUID(), "analysis:" + nonComparable + ":1"))
			.as("비교 불가 과업이 있어도 보류하지 않고 게시").isEqualTo("PUBLISHED");

		UUID restricted = eligibilityOnlyDraft(parent, port, "PARTICIPATION_RESTRICTED", TaskMode.RESTRICTED);
		assertThat(jdbc.queryForMap("""
			SELECT eligibility_summary::text AS eligibility, task_fit_summary::text AS fit, task_fit_total_count AS total, task_fit_comparable_count AS comparable,
			    (SELECT count(*) FROM requirement_results r WHERE r.analysis_id=a.id) AS tasks FROM company_opportunity_analyses a WHERE id=?""", restricted))
			.containsEntry("eligibility", "PARTICIPATION_RESTRICTED").containsEntry("fit", "UNDETERMINED").containsEntry("total", 0)
			.containsEntry("comparable", 0).containsEntry("tasks", 0L);
		assertThat(jdbc.queryForObject(FINALIZE, String.class, restricted, UUID.randomUUID(), UUID.randomUUID(), "analysis:" + restricted + ":1"))
			.as("참가 제한은 9.6 없이 게시").isEqualTo("PUBLISHED");

		// 비교 불가는 관련도를 가질 수 없고, 비교 가능은 사유를 가질 수 없다(CHECK, 가드를 끈 직접 수정으로 확인)
		assertThatThrownBy(() -> tx.executeWithoutResult(st -> {
			jdbc.execute("SET LOCAL session_replication_role = replica");
			jdbc.update("UPDATE requirement_results SET relevance_status='DIRECT' WHERE analysis_id=? AND NOT comparable", nonComparable);
		})).hasMessageContaining("ck_requirement_results_comparability");
		// 비교 불가인데 사유가 NULL이면 거절한다(IN 목록만으로는 NULL이 CHECK를 통과했다)
		assertThatThrownBy(() -> tx.executeWithoutResult(st -> {
			jdbc.execute("SET LOCAL session_replication_role = replica");
			jdbc.update("UPDATE requirement_results SET non_comparable_reason=NULL WHERE analysis_id=? AND NOT comparable", nonComparable);
		})).as("비교 불가 사유 NULL").hasMessageContaining("ck_requirement_results_comparability");
		// 목록에 없는 사유도 거절한다
		assertThatThrownBy(() -> tx.executeWithoutResult(st -> {
			jdbc.execute("SET LOCAL session_replication_role = replica");
			jdbc.update("UPDATE requirement_results SET non_comparable_reason='EXTRACTION_FAILED' WHERE analysis_id=? AND NOT comparable", nonComparable);
		})).as("허용 목록 밖 사유").hasMessageContaining("ck_requirement_results_comparability");
	}

	/** 참가 제한 모양이 아닌 초안(과업 결과가 일부만 있음)은 최종화가 과업 집합 불일치로 거절한다. */
	@Test void restrictedAnalysisWithPartialTaskResultsIsRejectedByFinalization() throws Exception {
		var file = replayManifest(manifestFile("3_ready_with_evidence.json"));
		var port = JSON.treeToValue(file.get("be3Port"), a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput.class);
		UUID parent = evidenceManifestParent(file);
		UUID restricted = eligibilityOnlyDraft(parent, port, "PARTICIPATION_RESTRICTED", TaskMode.RESTRICTED);
		tx.executeWithoutResult(st -> jdbc.update("""
			INSERT INTO requirement_results(id,analysis_id,requirement_id,relevance_status,comparable,reason_text,missing_information_json,input_refs_json,policy_version)
			VALUES(?,?,?,'NO_EVIDENCE',true,'fixture','[]','[]','task-fit-v1')""", UUID.randomUUID(), restricted, port.tasks().getFirst().taskId()));
		assertThatThrownBy(() -> jdbc.queryForObject(FINALIZE, String.class, restricted, UUID.randomUUID(), UUID.randomUUID(), "analysis:" + restricted + ":1"))
			.hasMessageContaining("TASK_SET_MISMATCH");
	}

	// ---- §11 추천 이유(11-10, V202611101600_03): 원장 검증 함수와 101 칸 ----

	@Test void recommendationSummaryIsValidatedByTheLedgerAndOnlyFinalizationFillsTheColumn() {
		String evidence = "{\"domain\":\"COMPANY\",\"evidenceId\":\"" + UUID.randomUUID() + "\",\"fragmentId\":\"f1\",\"textSha256\":\"" + "b".repeat(64) + "\"}";
		String criterion = UUID.randomUUID().toString(), hash = "a".repeat(64);
		String plan = """
			{"planHash":"%s","officialItems":[{"criterionId":"%s","maxScore":20,"method":"QUALITATIVE","rubricId":"r1",
			  "allowedEvidence":[%s],"evaluable":true}],"bonusItems":[]}""".formatted(hash, criterion, evidence);
		java.util.function.BiFunction<String, String, Boolean> valid = (score, summary) -> jdbc.queryForObject(
			"SELECT fn_be3_llm_scoring_valid(?::jsonb,?::jsonb)", Boolean.class, plan, """
				{"scoringRequestId":"%s","planHash":"%s","officialScores":[{"itemRef":"%s","status":"EVALUATED","score":%s,
				  "reason":"ok","evidence":[%s]}],"bonusScores":[],"inputLimitations":[]%s}""".formatted(UUID.randomUUID(), hash, criterion, score, evidence, summary));
		String good = ",\"recommendationSummary\":{\"text\":\"거의 같은 챗봇을 작년에 만들었습니다\",\"evidence\":[" + evidence + "]}";
		assertThat(valid.apply("12.5", "")).as("이전 응답 형식(v1)은 그대로 유효").isTrue();
		assertThat(valid.apply("12.5", ",\"recommendationSummary\":null")).isTrue();
		assertThat(valid.apply("12.5", good)).isTrue();
		assertThat(valid.apply("0", good)).as("양수 점수를 받은 항목의 근거가 아니면 거절").isFalse();
		assertThat(valid.apply("12.5", ",\"recommendationSummary\":{\"text\":\"근거 없음\",\"evidence\":[]}")).isFalse();
		assertThat(valid.apply("12.5", ",\"recommendationSummary\":{\"text\":\"" + "가".repeat(81) + "\",\"evidence\":[" + evidence + "]}")).isFalse();
		assertThat(valid.apply("12.5", ",\"recommendationSummary\":{\"text\":\"다른 근거\",\"evidence\":[" + evidence.replace("f1", "f2") + "]}")).isFalse();
		assertThat(valid.apply("12.5", ",\"unknownKey\":1")).as("그 밖의 키는 여전히 거절").isFalse();

		// 101 model_output_json 형식도 같은 키를 선택으로 허용한다
		String output = "{\"schema_version\":1,\"result_kind\":\"LLM_ASSESSMENT\",\"planRowId\":\"%s\",\"planId\":\"%s\",\"planHash\":\"%s\","
			.formatted(UUID.randomUUID(), UUID.randomUUID(), hash)
			+ "\"manifestChecksum\":\"" + hash + "\",\"scoringCallId\":\"" + UUID.randomUUID() + "\",\"officialScores\":[],\"bonusScores\":[],\"inputLimitations\":[]%s}";
		assertThat(jdbc.queryForObject("SELECT fn_check_model_output_json(?::jsonb)", Boolean.class, output.formatted(""))).isTrue();
		assertThat(jdbc.queryForObject("SELECT fn_check_model_output_json(?::jsonb)", Boolean.class, output.formatted(good))).isTrue();
		assertThat(jdbc.queryForObject("SELECT fn_check_model_output_json(?::jsonb)", Boolean.class, output.formatted(",\"extra\":1"))).isFalse();

		// 추천 이유 칸은 채택된 채점 결과에서만 채워진다. 진행 중인 분석에 직접 넣을 수 없다.
		var s = scenario();
		assertThatThrownBy(() -> jdbc.update("UPDATE company_opportunity_analyses SET recommendation_reason='직접 넣은 문장' WHERE id=?", s.analysis()))
			.hasMessageContaining("Recommendation reason comes only from an adopted scoring result");
		assertThat(jdbc.queryForObject("SELECT recommendation_reason FROM company_opportunity_analyses WHERE id=?", String.class, s.analysis())).isNull();
	}

	// ---- §15 가입 직후 첫 추천(11-10): 8.1 analysisState의 회사 단위 대기·실행 수 ----

	@Test void pendingAnalysisCountsForTheRecommendationList() {
		var repository = new a509.sai42.recommendation.repository.RecommendationListQueryRepository(new NamedParameterJdbcTemplate(jdbc));
		var basis = a509.sai42.common.domain.DataBasis.COMPANY_SHARED;
		UUID company = UUID.randomUUID(), notice = UUID.randomUUID();
		jdbc.update("INSERT INTO companies(id,business_registration_no,company_status) VALUES(?,?,'ACTIVE')", company,
			String.format("%010d", Math.abs(company.getLeastSignificantBits() % 10_000_000_000L)));
		assertThat(repository.pending(company, basis)).isEqualTo(new a509.sai42.recommendation.repository.RecommendationListQueryRepository.Pending(0, 0));

		// 대상 공고가 아직 없는 대기 접수(프로필·분류 미준비): 대기 1건
		UUID waiting = UUID.randomUUID();
		String insertJob = """
			INSERT INTO analysis_jobs(id,company_id,data_basis,trigger_type,application_context_json,application_context_hash,rules_version,requested_at)
			VALUES(?,?,'COMPANY_SHARED','ON_DEMAND_REQUESTED',fn_be3_normalize_application_context(?::jsonb),
			    fn_be3_application_context_hash(?::jsonb),'task-fit-v1',now())""";
		jdbc.update(insertJob, waiting, company, CONTEXT, CONTEXT);
		assertThat(repository.pending(company, basis).queued()).isEqualTo(1);

		// 대상 공고가 정해지면 접수가 아니라 항목 수로 센다(같은 접수를 두 번 세지 않는다)
		UUID unitRevision = UUID.randomUUID(), second = UUID.randomUUID();
		UUID parentRevision = scenario().parentRevision();
		notice(notice, unitRevision, parentRevision, "PENDING-" + notice);
		notice(second, UUID.randomUUID(), parentRevision, "PENDING-" + second);
		jdbc.update("INSERT INTO analysis_job_items(id,analysis_job_id,company_id,opportunity_id,data_basis,request_sequence) VALUES(?,?,?,?,'COMPANY_SHARED',1)",
			UUID.randomUUID(), waiting, company, notice);
		assertThat(repository.pending(company, basis)).isEqualTo(new a509.sai42.recommendation.repository.RecommendationListQueryRepository.Pending(1, 0));
		jdbc.update("INSERT INTO analysis_job_items(id,analysis_job_id,company_id,opportunity_id,data_basis,request_sequence) VALUES(?,?,?,?,'COMPANY_SHARED',2)",
			UUID.randomUUID(), waiting, company, second);
		assertThat(repository.pending(company, basis)).isEqualTo(new a509.sai42.recommendation.repository.RecommendationListQueryRepository.Pending(2, 0));

		// 20초 폴링 집계는 대기·실행 행만 담는 부분 색인을 탈 수 있어야 한다(V202611102030_03)
		// 시험 DB는 대기 행이 아주 적어서, 플래너가 플랫폼 전체 대기 색인(ix_aji_queue)이 더 싸다고 고를 수 있다(시험 순서·데이터에 따라 바뀜,
		// 시점 ec에서 재현). 운영처럼 대기 행이 많으면 그 색인은 비싸다. 그래서 같은 TX 안에서 그 색인만 잠시 빼고
		// "회사 범위로 좁혀 읽는가"를 본 뒤 되돌린다(DDL도 TX로 되돌아감). 회사 범위 색인(ix_aji_company_pending·ix_aji_latest)은 비용이 같아
		// 어느 쪽을 고를지 정해져 있지 않으므로, 항목 집계가 회사 조건 색인 조건으로 읽히는지를 본다
		String plan = tx.execute(st -> {
			st.setRollbackOnly();
			jdbc.execute("DROP INDEX ix_aji_queue");
			jdbc.execute("SET LOCAL enable_seqscan = off");
			return String.join("\n", jdbc.queryForList("""
				EXPLAIN SELECT (SELECT count(*) FROM analysis_job_items i WHERE i.item_status='QUEUED' AND i.company_id=? AND i.data_basis='COMPANY_SHARED')
				     + (SELECT count(*) FROM analysis_jobs j WHERE j.company_id=? AND j.data_basis='COMPANY_SHARED' AND j.job_status IN ('QUEUED','PROCESSING')
				        AND NOT EXISTS (SELECT 1 FROM analysis_job_items i WHERE i.analysis_job_id=j.id)),
				       (SELECT count(*) FROM analysis_job_items i WHERE i.item_status='PROCESSING' AND i.company_id=? AND i.data_basis='COMPANY_SHARED')
				""", String.class, company, company, company));
		});
		assertThat(plan).contains("ix_analysis_jobs_company_pending").doesNotContain("Seq Scan");
		assertThat(java.util.regex.Pattern.compile("Index Cond: \\(\\(company_id = ").matcher(plan).results().count())
			.as("대기 항목·실행 항목·대기 작업 집계 모두 회사 조건 색인으로 좁혀 읽는다").isGreaterThanOrEqualTo(3);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_indexes WHERE indexname IN ('ix_aji_company_pending','ix_aji_queue')", Integer.class))
			.as("두 색인 모두 그대로 있다(TX로 되돌아감)").isEqualTo(2);

		// 다른 회사·다른 근거 범위는 세지 않는다
		assertThat(repository.pending(UUID.randomUUID(), basis).queued()).isZero();
		assertThat(repository.pending(company, a509.sai42.common.domain.DataBasis.PUBLIC_ONLY))
			.isEqualTo(new a509.sai42.recommendation.repository.RecommendationListQueryRepository.Pending(0, 0));
	}

	// ---- §2·§11 채점 결과 저장(11-10, FE 요청 3번): 평가 항목 110·105와 101 model_output_json ----

	@Test void scoredResultLinksEvaluationEvidenceAndPublishes() throws Exception {
		var draft = scoredInputs(true);
		UUID analysis = draft.analysis();
		var named = new NamedParameterJdbcTemplate(jdbc);
		var persistence = new a509.sai42.analysis.result.AnalysisResultPersistence(new a509.sai42.analysis.result.AnalysisResultRepository(named), named);
		// 저장과 최종화를 운영 앱 런타임 역할(설정기 적용, 원장 표 읽기 권한 없음)로 끝까지 돌린다
		// (별도 로그인 역할 연결로 같은 흐름을 도는 시험: Be3AppRuntimeRoleResultSaveTest)
		String app = appRuntimeRole();
		assertThat(jdbc.queryForObject("SELECT has_table_privilege(?,'analysis_llm_ledger','SELECT')", Boolean.class, app)).isFalse();
		tx.executeWithoutResult(s -> {
			jdbc.execute("SET LOCAL ROLE " + app);
			draft.persistWith(persistence);
		});
		assertThat(jdbc.queryForObject("SELECT model_output_json->>'result_kind' FROM company_opportunity_analyses WHERE id=?", String.class, analysis))
			.isEqualTo("LLM_ASSESSMENT");

		String published = tx.execute(s -> {
			jdbc.execute("SET LOCAL ROLE " + app);
			return jdbc.queryForObject(FINALIZE, String.class, analysis, UUID.randomUUID(), UUID.randomUUID(), "analysis:" + analysis + ":1");
		});
		assertThat(published).isEqualTo("PUBLISHED");
		var ready = jdbc.queryForMap("""
			SELECT r.preparation_status::text AS status, (SELECT count(*) FROM analysis_evidence_links l WHERE l.evaluation_preparation_result_id=r.id
			    AND l.company_profile_revision_evidence_id=?) AS links
			FROM evaluation_preparation_results r WHERE r.analysis_id=? AND r.evaluation_criterion_id=?""", draft.profileEvidence(), analysis, draft.criterion());
		assertThat(ready).containsEntry("status", "READY").containsEntry("links", 1L);
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM evaluation_preparation_results WHERE analysis_id=? AND preparation_status='NOT_EVALUATED' AND not_evaluated_reason='NOT_SCORED_ITEM'""",
			Long.class, analysis)).isEqualTo((long) draft.criteriaCount() - 1);
		assertThat(jdbc.queryForMap("SELECT model_output_json->>'result_kind' AS kind, adopted_plan_id::text AS adopted FROM company_opportunity_analyses WHERE id=?",
			analysis)).containsEntry("kind", "LLM_ASSESSMENT").containsEntry("adopted", draft.planRow().toString());
	}

	/** 채점 단계 결과 저장 직전까지 마친 RUNNING 101과 저장할 값(자격 판정·채점 후보·과업 적합도). */
	record ScoredInputs(UUID analysis, UUID planRow, UUID criterion, UUID profileEvidence, int criteriaCount,
		Map<UUID, a509.sai42.analysis.eligibility.JudgmentStatus> judgments, Map<UUID, java.util.Set<UUID>> carried,
		a509.sai42.analysis.llm.application.AssessmentResultMapper.Candidate candidate, a509.sai42.analysis.taskfit.TaskFitAssessmentStage.Assessment fit) {
		void persistWith(a509.sai42.analysis.result.AnalysisResultPersistence persistence) {
			persistence.persistEligibility(analysis, judgments, carried);
			persistence.persistScoring(candidate);
			persistence.persistTaskFit(analysis, fit);
		}
	}

	/**
	 * 자격 충족 분석의 채점 단계 저장 직전까지(원장 분류 호출·계획 등록). 저장·최종화는 호출자가 한다.
	 * @param scored true면 공식 항목 하나(사업 이해도)와 검증된 SCORING 호출(12.5점), false면 공식·가산 항목 없는 계획과
	 *               SCORING 호출 0건(미평가 결과 NOT_SCORED, V202611122100_03)
	 */
	static ScoredInputs scoredInputs(boolean scored) throws Exception {
		var file = replayManifest(manifestFile("3_ready_with_evidence.json"));
		var port = JSON.treeToValue(file.get("be3Port"), a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput.class);
		UUID parent = evidenceManifestParent(file);
		var named = new NamedParameterJdbcTemplate(jdbc);
		var fixer = evidencedFixer(named);
		ManifestClaim claim = claimUnder(parent);
		UUID analysis = tx.execute(s -> fixer.fix(claim.claim(), port, VERSIONS)).analysisId();
		configureLlmBudget();
		var row = jdbc.queryForMap("SELECT input_hash,company_profile_revision_id FROM company_opportunity_analyses WHERE id=?", analysis);
		String manifestChecksum = a509.sai42.common.idempotency.RequestHasher.sha256("{}");
		String sources = "{\"schema_version\":1,\"companyProfile\":{\"revisionId\":\"" + row.get("company_profile_revision_id")
			+ "\",\"revisionEvidenceIds\":[]},\"evidence\":[],\"resources\":[]}";

		// 기업 근거(056) 하나
		UUID company = claim.claim().companyId(), user = UUID.randomUUID(), supplement = UUID.randomUUID(), evidence = UUID.randomUUID(),
			profileEvidence = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO users(id,email_normalized,email_domain,display_name,password_hash,service_role,account_status,email_verified_at)
			VALUES(?,?,'example.test','Fixture','not-a-password','USER','ACTIVE',now())""", user, user + "@example.test");
		jdbc.update("""
			INSERT INTO user_supplements(id,company_id,author_user_id,field_code,value_json,scope_json,supplement_type,verification_status,
			    submitted_at,item_id,item_version,item_status)
			VALUES(?,?,?,'annualRevenue','100','{}','DIRECT_INPUT','UNVERIFIED',now(),?,1,'ACTIVE')""", supplement, company, user, UUID.randomUUID());
		jdbc.update("""
			INSERT INTO company_evidence(id,company_id,user_supplement_id,evidence_type,title,structured_value_json,verification_status,
			    content_hash,availability_status) VALUES(?,?,?,'FINANCIAL','Fixture','{}','UNVERIFIED',?,'AVAILABLE')""",
			evidence, company, supplement, "e".repeat(64));
		jdbc.update("""
			INSERT INTO company_profile_revision_evidence(id,company_profile_revision_id,company_evidence_id,evidence_role,included_reason,evidence_hash)
			VALUES(?,?,?,'GENERAL','TEST',?)""", profileEvidence, row.get("company_profile_revision_id"), evidence, "e".repeat(64));
		String ref = "{\"domain\":\"COMPANY\",\"evidenceId\":\"" + profileEvidence + "\",\"fragmentId\":\"f1\",\"textSha256\":\"" + "b".repeat(64) + "\"}";

		// 검증된 분류 호출 → 계획 등록(공식 항목 1개: 사업 이해도)
		var classification = new a509.sai42.analysis.llm.persistence.LlmLedgerCommands.Attempt(UUID.randomUUID(), 1);
		LEDGER().registerCall(classification, JSON.readTree("""
			{"analysisId":"%s","stage":"CLASSIFICATION","inputHash":"%s","inputChecksum":"%s","manifestChecksum":"%s",
			 "manifestJson":{},"manifestCanonicalText":"{}","sourceRefs":%s}""".formatted(analysis, row.get("input_hash"), "b".repeat(64), manifestChecksum, sources)));
		var call = LEDGER().claim(classification, "worker-a", 60);
		LEDGER().prepareSend(call, "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
		LEDGER().receive(call, "{\"ok\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8), true, 11);
		LEDGER().validate(call, a509.sai42.analysis.llm.persistence.LlmLedgerCommands.ValidationStatus.VALIDATED, JSON.readTree(
			"{\"classificationRequestId\":\"%s\",\"inputHash\":\"%s\"}".formatted(classification.requestId(), row.get("input_hash"))), null, null);
		UUID criterion = port.criteria().stream().filter(c -> "사업 이해도".equals(c.title())).findFirst().orElseThrow().criterionId();
		UUID planId = UUID.randomUUID();
		// A안(11-10): 충족 판정의 회사 근거(056 ID)를 계획에 봉인한다. 충족이 아닌 판정·판정 없는 규칙·빈 배열·UUID 아닌 값은 등록하지 않는다
		UUID satisfiedRule = UUID.randomUUID();
		String eligibility = "{\"summary\":\"SATISFIED\",\"judgments\":{\"" + satisfiedRule + "\":\"SATISFIED\"},\"reviewRequired\":false,"
			+ "\"evidence\":{\"" + satisfiedRule + "\":[\"" + evidence + "\"]}}";
		for (String bad : List.of(
			"{\"summary\":\"SATISFIED\",\"judgments\":{\"" + satisfiedRule + "\":\"COMPANY_INFO_REQUIRED\"},\"reviewRequired\":false,\"evidence\":{\"" + satisfiedRule + "\":[\"" + evidence + "\"]}}",
			"{\"summary\":\"SATISFIED\",\"judgments\":{},\"reviewRequired\":false,\"evidence\":{\"" + satisfiedRule + "\":[\"" + evidence + "\"]}}",
			"{\"summary\":\"SATISFIED\",\"judgments\":{\"" + satisfiedRule + "\":\"SATISFIED\"},\"reviewRequired\":false,\"evidence\":{\"" + satisfiedRule + "\":[]}}",
			"{\"summary\":\"SATISFIED\",\"judgments\":{\"" + satisfiedRule + "\":\"SATISFIED\"},\"reviewRequired\":false,\"evidence\":{\"" + satisfiedRule + "\":[\"not-a-uuid\"]}}",
			"{\"summary\":\"SATISFIED\",\"judgments\":{\"" + satisfiedRule + "\":\"SATISFIED\"},\"reviewRequired\":false,\"evidence\":[]}")) {
			String badPlan = jdbc.queryForObject("""
				SELECT jsonb_build_object('planId',?::text,'planVersion','plan/v1','planHash',NULL,'analysisId',a.id,'inputHash',a.input_hash,
				    'classificationRequestId',?::text,'fixedVersions',jsonb_build_object('profileRevisionId',p.id,'profileVersion',p.revision_no,
				        'profileHash',p.profile_hash,'noticeVersionId',n.id,'noticeVersionNo',n.revision_no,'adoptionGeneration',1,
				        'noticeInputHash',n.input_hash,'structureVersion',n.structure_version,'canonicalHash',n.canonical_hash),
				    'manifestChecksum',?::text,'rubricVersion','rubric/v1','eligibility',?::jsonb,
				    'officialItems',jsonb_build_array(jsonb_build_object('criterionId',?::text,'maxScore',20,'method','QUALITATIVE','rubricId','r1',
				        'allowedEvidence',jsonb_build_array(?::jsonb),'evaluable',true)),
				    'bonusItems','[]'::jsonb,'deferredItems','[]'::jsonb,'status','READY')::text
				FROM company_opportunity_analyses a JOIN company_profile_revisions p ON p.id=a.company_profile_revision_id
				JOIN opportunity_revision n ON n.id=a.opportunity_revision_id WHERE a.id=?""", String.class,
				UUID.randomUUID().toString(), classification.requestId().toString(), manifestChecksum, bad, criterion.toString(), ref, analysis);
			String badHash = a509.sai42.common.idempotency.RequestHasher.sha256(badPlan);
			assertThatThrownBy(() -> jdbc.queryForObject("SELECT sp_be3_llm_register_plan(?::uuid,jsonb_set(?::jsonb,'{planHash}',to_jsonb(?::text)),?,'{}'::jsonb,'{}')",
				UUID.class, analysis, badPlan, badHash, badPlan)).as(bad).isInstanceOf(org.springframework.dao.DataAccessException.class);
		}
		String canonical = jdbc.queryForObject("""
			SELECT jsonb_build_object('planId',?::text,'planVersion','plan/v1','planHash',NULL,'analysisId',a.id,'inputHash',a.input_hash,
			    'classificationRequestId',?::text,'fixedVersions',jsonb_build_object('profileRevisionId',p.id,'profileVersion',p.revision_no,
			        'profileHash',p.profile_hash,'noticeVersionId',n.id,'noticeVersionNo',n.revision_no,'adoptionGeneration',1,
			        'noticeInputHash',n.input_hash,'structureVersion',n.structure_version,'canonicalHash',n.canonical_hash),
			    'manifestChecksum',?::text,'rubricVersion','rubric/v1',
			    'eligibility',?::jsonb,
			    'officialItems',CASE WHEN ? THEN jsonb_build_array(jsonb_build_object('criterionId',?::text,'maxScore',20,'method','QUALITATIVE','rubricId','r1',
			        'allowedEvidence',jsonb_build_array(?::jsonb),'evaluable',true)) ELSE '[]'::jsonb END,
			    'bonusItems','[]'::jsonb,'deferredItems','[]'::jsonb,'status','READY')::text
			FROM company_opportunity_analyses a JOIN company_profile_revisions p ON p.id=a.company_profile_revision_id
			JOIN opportunity_revision n ON n.id=a.opportunity_revision_id WHERE a.id=?""", String.class,
			planId.toString(), classification.requestId().toString(), manifestChecksum, eligibility, scored, criterion.toString(), ref, analysis);
		String planHash = a509.sai42.common.idempotency.RequestHasher.sha256(canonical);
		UUID planRow = jdbc.queryForObject("SELECT sp_be3_llm_register_plan(?::uuid,jsonb_set(?::jsonb,'{planHash}',to_jsonb(?::text)),?,'{}'::jsonb,'{}')",
			UUID.class, analysis, canonical, planHash, canonical);

		if (scored) {
			// 검증된 채점 호출: 사업 이해도 12.5점, 기업 근거 인용
			// 채점 호출의 출처에는 계획이 허용한 근거가 모두 있어야 한다(원장 검사)
			String scoringSources = "{\"schema_version\":1,\"companyProfile\":{\"revisionId\":\"" + row.get("company_profile_revision_id")
				+ "\",\"revisionEvidenceIds\":[\"" + profileEvidence + "\"]},\"evidence\":[" + ref + "],\"resources\":[]}";
			var scoring = new a509.sai42.analysis.llm.persistence.LlmLedgerCommands.Attempt(UUID.randomUUID(), 1);
			LEDGER().registerCall(scoring, JSON.readTree("""
				{"analysisId":"%s","stage":"SCORING","inputHash":"%s","inputChecksum":"%s","manifestChecksum":"%s",
				 "manifestJson":{},"manifestCanonicalText":"{}","sourceRefs":%s,"planRowId":"%s"}""".formatted(analysis, row.get("input_hash"), "c".repeat(64),
				manifestChecksum, scoringSources, planRow)));
			var scoringCall = LEDGER().claim(scoring, "worker-a", 60);
			LEDGER().prepareSend(scoringCall, "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
			LEDGER().receive(scoringCall, "{\"ok\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8), true, 11);
			LEDGER().validate(scoringCall, a509.sai42.analysis.llm.persistence.LlmLedgerCommands.ValidationStatus.VALIDATED, JSON.readTree("""
				{"scoringRequestId":"%s","planHash":"%s","officialScores":[{"itemRef":"%s","status":"EVALUATED","score":12.5,"reason":"ok","evidence":[%s]}],
				 "bonusScores":[],"inputLimitations":[]}""".formatted(scoring.requestId(), planHash, criterion, ref)), null, null);
		}

		// 자격: 모든 잎 충족(NOT 묶음은 해당 없음), 근거는 분류가 인용한 기업 근거
		Map<UUID, a509.sai42.analysis.eligibility.JudgmentStatus> judgments = new java.util.LinkedHashMap<>();
		Map<UUID, java.util.Set<UUID>> carried = new java.util.LinkedHashMap<>();
		for (var r : port.eligibilityRules()) {
			if ("LOGICAL".equals(r.kind())) { if ("NOT".equals(r.logicalOperator())) judgments.put(r.ruleId(), null); continue; }
			judgments.put(r.ruleId(), a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED);
			carried.put(r.ruleId(), java.util.Set.of(profileEvidence));
		}
		var score = new a509.sai42.analysis.llm.api.ScoringResponse.ItemScore(criterion.toString(),
			a509.sai42.analysis.llm.api.ScoringResponse.EvaluationStatus.EVALUATED, new java.math.BigDecimal("12.5"), "ok",
			List.of(new a509.sai42.analysis.llm.api.EvidenceRef(a509.sai42.analysis.llm.api.EvidenceDomain.COMPANY, profileEvidence, "f1", "b".repeat(64))));
		var candidate = scored
			? new a509.sai42.analysis.llm.application.AssessmentResultMapper.Candidate(analysis, (String) row.get("input_hash"), manifestChecksum,
				planId, planHash, Map.of(criterion.toString(), score), Map.of(), List.of(),
				new a509.sai42.analysis.llm.application.AssessmentResponseValidator.ScoreSummary(new java.math.BigDecimal("12.5"), new java.math.BigDecimal("20"),
					1, 0, java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO, 0, 0, false), false)
			// 채점 대상 없음: 평가된 공식 항목·가산 항목이 없어 저장부가 미평가 결과를 허용한다
			: new a509.sai42.analysis.llm.application.AssessmentResultMapper.Candidate(analysis, (String) row.get("input_hash"), manifestChecksum,
				planId, planHash, Map.of(), Map.of(), List.of(),
				new a509.sai42.analysis.llm.application.AssessmentResponseValidator.ScoreSummary(java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO,
					0, 0, java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO, 0, 0, false), false);

		var children = new java.util.LinkedHashMap<UUID, List<a509.sai42.analysis.input.NoticeFixedInputSource.EligibilityRule>>();
		for (var r : port.eligibilityRules()) children.computeIfAbsent(r.parentRuleId(), k -> new java.util.ArrayList<>()).add(r);
		var outcome = new a509.sai42.analysis.eligibility.EligibilityComposer().compose(children.get(null).stream().map(r -> ruleNode(r, children, null)).toList());
		var rules = new a509.sai42.analysis.rules.AnalysisRules("task-fit-v1", "c".repeat(64), new java.math.BigDecimal("0.5"),
			new java.math.BigDecimal("0.7"), new java.math.BigDecimal("0.4"), Map.of("DIRECT", java.math.BigDecimal.ONE,
			"PARTIAL", new java.math.BigDecimal("0.6"), "INDIRECT", new java.math.BigDecimal("0.3"), "NO_EVIDENCE", java.math.BigDecimal.ZERO));
		// 9.6이 과업에 연결한 회사 실적 ID는 과업 결과 input_refs_json에 남는다(8.1 유사 실적 건수, FE 11-11)
		UUID linkedProject = UUID.fromString("00000000-0000-0000-0000-0000000000aa");
		List<a509.sai42.analysis.taskfit.TaskRelevance> relevances = port.tasks().stream().map(t -> new a509.sai42.analysis.taskfit.TaskRelevance(
			t.taskId(), true, a509.sai42.analysis.taskfit.TaskRelevance.Relevance.NO_EVIDENCE, null, new java.math.BigDecimal("0.5"), java.util.Set.of(),
			java.util.Set.of(linkedProject))).toList();
		var decision = new a509.sai42.analysis.taskfit.AnalysisDecisionService().decide(outcome, List.of(), relevances, rules);
		var fit = new a509.sai42.analysis.taskfit.TaskFitAssessmentStage.Assessment(relevances, decision,
			new a509.sai42.analysis.taskfit.SortingBasisFactory().create(decision.group(), decision.taskFit(), decision.confirmationRatio(), null),
			"model/v1", "prompt/v1", rules.version(), rules.checksum(),
			new a509.sai42.analysis.taskfit.TaskFitAssessmentStage.WeightBasis("EQUAL", "equal-weight/v1"));
		assertThat(outcome.summary()).isEqualTo(a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED);
		return new ScoredInputs(analysis, planRow, criterion, profileEvidence, port.criteria().size(), judgments, carried, candidate, fit);
	}

	// ---- §11 8.2 항목 이름(11-10, BE2): BE3가 남긴 채택 값으로 BE2 포트가 같은 묶음을 찾는다 ----

	@Test void fixedAdoptionFindsTheSameBundleThroughTheBe2Port() throws Exception {
		var file = replayManifest(manifestFile("3_ready_with_evidence.json"));
		var port = JSON.treeToValue(file.get("be3Port"), a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput.class);
		UUID parent = evidenceManifestParent(file);
		var named = new NamedParameterJdbcTemplate(jdbc);
		var fixer = evidencedFixer(named);
		ManifestClaim claim = claimUnder(parent);
		UUID analysis = tx.execute(s -> fixer.fix(claim.claim(), port, VERSIONS)).analysisId();

		var adoption = new a509.sai42.analysis.repository.AnalysisQueryRepository(named).fixedAdoption(analysis).orElseThrow();
		var be2 = new a509.sai42.notice.fixedinput.NoticeFixedInputPortAdapter(new a509.sai42.notice.fixedinput.NoticeFixedInputService(named), named,
			new a509.sai42.notice.fixedinput.CoreTaskEvidenceSpans(named));
		var found = be2.fixedInput(adoption.noticeVersionId(), adoption.bundleId(), adoption.pointerSeq()).orElseThrow();
		assertThat(found.bundleId()).isEqualTo(adoption.bundleId());
		assertThat(found.pointerSeq()).isEqualTo(adoption.pointerSeq());
		assertThat(found.contentHash()).as("분석에 남긴 내용 해시와 같아야 8.2가 이름을 쓴다").isEqualTo(adoption.contentHash());
		assertThat(found.tasks()).extracting(t -> t.taskId()).containsExactlyElementsOf(port.tasks().stream().map(t -> t.taskId()).toList());
		// 평가 항목은 여기서 보지 않는다: 이 표본 재생은 012를 BE2가 읽는 영역 연결대로 넣지 않아 BE2 서비스가 평가 영역을 0건으로 읽는다.
		// 묶음 기준 평가 항목 조회는 BE2 NoticeFixedInputServiceTest()가 확인한다.
		// 이력에 없는 포인터 세대·다른 묶음은 empty
		assertThat(be2.fixedInput(adoption.noticeVersionId(), adoption.bundleId(), adoption.pointerSeq() + 100)).isEmpty();
		assertThat(be2.fixedInput(adoption.noticeVersionId(), UUID.randomUUID(), adoption.pointerSeq())).isEmpty();
	}

	/** V202611111900_03: 원장 출처의 실적 ID는 공공 실적(company_projects) 또는 회원 수행 이력(user_supplements.item_id)이다. */
	@Test void ledgerSourcesAcceptMemberProjectHistoryButNotDeletedOtherFieldOrExcludedRecords() {
		var s = scenario();
		UUID profile = jdbc.queryForObject("SELECT company_profile_revision_id FROM company_opportunity_analyses WHERE id=?", UUID.class, s.analysis());
		UUID user = UUID.randomUUID(), publicProject = UUID.randomUUID(), member = UUID.randomUUID(), deleted = UUID.randomUUID(),
			revenue = UUID.randomUUID(), excluded = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO users(id,email_normalized,email_domain,display_name,password_hash,service_role,account_status,email_verified_at)
			VALUES(?,?,'example.test','Fixture','not-a-password','USER','ACTIVE',now())""", user, user + "@example.test");
		jdbc.update("""
			INSERT INTO company_projects(id,company_id,project_name,amount_scope,verification_status,completion_status,project_hash,project_kind)
			VALUES(?,?,'공공 실적','UNKNOWN','UNVERIFIED','UNKNOWN',?,'PROCUREMENT')""", publicProject, s.company(), "p".repeat(64));
		String supplement = """
			INSERT INTO user_supplements(id,company_id,author_user_id,field_code,value_json,scope_json,supplement_type,verification_status,
			    submitted_at,item_id,item_version,item_status)
			VALUES(?,?,?,?,?::jsonb,'{}','DIRECT_INPUT','UNVERIFIED',now(),?,?,?)""";
		jdbc.update(supplement, UUID.randomUUID(), s.company(), user, "project", "{\"title\":\"회원 실적\"}", member, 1, "ACTIVE");
		jdbc.update(supplement, UUID.randomUUID(), s.company(), user, "project", "{\"title\":\"회원 실적 수정\"}", member, 2, "ACTIVE");
		jdbc.update(supplement, UUID.randomUUID(), s.company(), user, "project", "{\"title\":\"지운 실적\"}", deleted, 1, "ACTIVE");
		jdbc.update(supplement, UUID.randomUUID(), s.company(), user, "project", "{\"title\":\"지운 실적\"}", deleted, 2, "DELETED");
		jdbc.update(supplement, UUID.randomUUID(), s.company(), user, "annualRevenue", "100", revenue, 1, "ACTIVE");
		jdbc.update(supplement, UUID.randomUUID(), s.company(), user, "project", "{\"title\":\"제외 실적\"}", excluded, 1, "ACTIVE");
		jdbc.update("""
			INSERT INTO company_profile_exclusions(id,company_id,target_type,target_key,excluded_by_user_id,excluded_at)
			VALUES(?,?,'PERFORMANCE_RECORD',?,?,now())""", UUID.randomUUID(), s.company(), excluded.toString(), user);
		java.util.function.Function<List<UUID>, Boolean> usable = ids -> jdbc.queryForObject(
			"SELECT fn_be3_llm_sources_usable(?::uuid,?::jsonb)", Boolean.class, s.analysis(),
			"{\"schema_version\":1,\"companyProfile\":{\"revisionId\":\"" + profile + "\",\"revisionEvidenceIds\":[],\"performanceRecordIds\":["
				+ String.join(",", ids.stream().map(id -> "\"" + id + "\"").toList()) + "]},\"evidence\":[],\"resources\":[]}");
		assertThat(usable.apply(List.of(publicProject, member))).as("공공 실적과 수정된 회원 실적(최신 ACTIVE)").isTrue();
		assertThat(usable.apply(List.of(deleted))).as("최신 버전이 삭제된 회원 실적").isFalse();
		assertThat(usable.apply(List.of(revenue))).as("수행 이력이 아닌 보완 항목").isFalse();
		assertThat(usable.apply(List.of(excluded))).as("제외한 실적").isFalse();
		assertThat(usable.apply(List.of(UUID.randomUUID()))).as("어느 출처에도 없는 ID").isFalse();
	}

	// ---- 9.6 후처리 복구 검증(11-11 설계 v2): 실제 원장·항목 대기열로 재실행 흐름을 끝까지 돈다 ----

	/** 원장 역할·단계 한도(9.6 포함)를 설정한다. 역할 이름은 이미 설정된 값을 그대로 쓴다. */
	static void configureLlmBudgetWithTaskMatch() {
		configureLlmStages(8192, true);
	}

	/**
	 * 이미 설정된 역할 이름으로 단계 한도만 다시 설정한다. 이 클래스의 시험은 DB 하나를 같이 쓰므로, 9.6 한도가 닫힌 상태를
	 * 확인하는 시험은 시작할 때 {@code taskMatch=false}로 되돌린다(다른 시험이 먼저 열었을 수 있다).
	 */
	static void configureLlmStages(int maxBytes, boolean taskMatch) {
		configureLlmBudget();
		var roles = jdbc.queryForObject("SELECT pg_get_functiondef('fn_be3_llm_role_allowed(text)'::regprocedure)", String.class);
		var names = java.util.regex.Pattern.compile("session_user='([a-z0-9_]+)'").matcher(roles);
		List<String> found = new java.util.ArrayList<>();
		while (names.find()) found.add(names.group(1));
		List<String> stages = new java.util.ArrayList<>(List.of("EXTRACTION", "EVIDENCE_SELECTION", "CLASSIFICATION", "PLAN", "SCORING"));
		if (taskMatch) stages.add("TASK_MATCH");
		jdbc.queryForList("""
			SELECT sp_configure_be3_llm_runtime_roles(?::name,?::name,?::name,
			    (SELECT jsonb_object_agg(stage,jsonb_build_object('requestMaxBytes',?::int,'responseMaxBytes',?::int))
			     FROM unnest(string_to_array(?,',')) AS stages(stage)))
			""", found.get(found.size() - 3), found.get(found.size() - 2), found.get(found.size() - 1), maxBytes, maxBytes, String.join(",", stages));
	}

	static a509.sai42.analysis.llm.persistence.LedgerCallRegistrar.Fixed ledgerFixed(Scenario s) {
		tx.executeWithoutResult(st -> {
			jdbc.execute("SET LOCAL session_replication_role = replica");
			jdbc.update("UPDATE company_opportunity_analyses SET model_output_json=NULL, execution_manifest_checksum=NULL WHERE id=?", s.analysis());
		});
		var row = jdbc.queryForMap("SELECT input_hash,company_profile_revision_id FROM company_opportunity_analyses WHERE id=?", s.analysis());
		return new a509.sai42.analysis.llm.persistence.LedgerCallRegistrar.Fixed(s.analysis(), (String) row.get("input_hash"),
			(UUID) row.get("company_profile_revision_id"));
	}

	/**
	 * 설계 §2-5: 원장 경로 채팅 호출(분류·채점이 같은 경로)이 검증까지 끝났으면, 재실행은 실제 원장에서 보관 응답을 읽어 다시 검증만 하고
	 * GMS를 다시 보내지 않는다. 원장 대역이 아니라 실제 원장 함수(등록·점유·송신 준비·수신·검증·읽기)로 확인한다.
	 */
	@Test void validatedChatCallIsReusedFromTheRealLedgerWithoutSendingAgain() {
		var s = scenario();
		configureLlmBudgetWithTaskMatch();
		var fixed = ledgerFixed(s);
		var commands = LEDGER();
		var registrar = new a509.sai42.analysis.llm.persistence.LedgerCallRegistrar(jdbc, JSON);
		var stage = a509.sai42.analysis.llm.api.AssessmentFailure.Stage.CLASSIFICATION;
		UUID requestId = UUID.randomUUID();
		var chat = new a509.sai42.analysis.llm.api.ChatCompletionGateway.ChatRequest(stage, requestId, "gpt-test", "rules", "fixture", "response-v1", 256);
		var registration = registrar.registration(fixed, stage, "c".repeat(64), Map.of("configuration", "downstream"), List.of(), null);
		var builder = org.springframework.web.client.RestClient.builder();
		var server = org.springframework.test.web.client.MockRestServiceServer.bindTo(builder).build();
		var properties = new a509.sai42.analysis.llm.config.LlmAssessmentProperties(true, "https://gms.test", "/v1/chat/completions", "secret-key",
			"gpt-test", java.time.Duration.ofSeconds(5), 256, 500, 20, 20, "GMS");
		var client = new a509.sai42.analysis.llm.client.GmsChatCompletionClient(builder.baseUrl(properties.baseUrl()).build(), properties,
			org.mockito.Mockito.mock(a509.sai42.analysis.llm.persistence.AssessmentWireStore.class));
		var adapter = new a509.sai42.analysis.llm.persistence.LedgerCallAdapter(commands, 8192);
		String raw = "{\"id\":\"chatcmpl-1\",\"model\":\"gpt-test-2026\",\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\","
			+ "\"content\":\"{}\"}}],\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":3}}";
		server.expect(org.springframework.test.web.client.ExpectedCount.once(),
				org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo("https://gms.test/v1/chat/completions"))
			.andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess(raw,
				org.springframework.http.MediaType.APPLICATION_JSON));
		var result = JSON.createObjectNode().put("classificationRequestId", requestId.toString()).put("inputHash", fixed.inputHash())
			.put("status", "VALIDATED");
		var validations = new java.util.concurrent.atomic.AtomicInteger();
		java.util.function.Supplier<String> run = () -> client.completeRecorded(chat, adapter, registrar.attempt(requestId), registration, "worker-a", 60,
			completion -> {
				validations.incrementAndGet();
				return new a509.sai42.analysis.llm.persistence.LedgerCallAdapter.Validated<>(completion.text(),
					a509.sai42.analysis.llm.persistence.LlmLedgerCommands.ValidationStatus.VALIDATED, result, completion.text(), null);
			});

		assertThat(run.get()).as("첫 실행: 송신·보관·검증").isEqualTo("{}");
		assertThat(run.get()).as("재실행: 보관 응답 재검증").isEqualTo("{}");
		assertThat(run.get()).isEqualTo("{}");
		server.verify();
		assertThat(validations.get()).as("재실행마다 같은 검증을 다시 거친다").isEqualTo(3);
		assertThat(jdbc.queryForMap("SELECT count(*) calls, max(attempt_no) attempts, max(validation_status) status FROM analysis_llm_ledger "
			+ "WHERE request_id=? AND kind='CALL'", requestId)).containsEntry("calls", 1L).containsEntry("attempts", 1).containsEntry("status", "VALIDATED");
	}

	/**
	 * 설계 §2-5: 채점 단계 자체를 실제 원장으로 확인한다. 검증된 분류 호출 → 계획 등록 → 채점 호출(계획 행 참조)을 실제 GMS 채팅 클라이언트로
	 * 한 번 보내 검증까지 끝낸 뒤, 재실행은 보관 응답을 다시 검증만 한다. 원장의 채점 결과 검사(계획과 대조)는 첫 검증 때 통과한 값이 그대로 남는다.
	 */
	@Test void validatedScoringCallIsReusedFromTheRealLedgerWithoutSendingAgain() {
		var s = scenario();
		configureLlmBudgetWithTaskMatch();
		var fixed = ledgerFixed(s);
		var commands = LEDGER();
		String manifestChecksum = a509.sai42.common.idempotency.RequestHasher.sha256("{}");
		String sources = "{\"schema_version\":1,\"companyProfile\":{\"revisionId\":\"" + fixed.profileRevisionId()
			+ "\",\"revisionEvidenceIds\":[]},\"evidence\":[],\"resources\":[]}";

		// 검증된 분류 호출 → 계획 등록(자격 충족, 공식 항목 없음)
		var classification = new a509.sai42.analysis.llm.persistence.LlmLedgerCommands.Attempt(UUID.randomUUID(), 1);
		commands.registerCall(classification, JSON.readTree("""
			{"analysisId":"%s","stage":"CLASSIFICATION","inputHash":"%s","inputChecksum":"%s","manifestChecksum":"%s",
			 "manifestJson":{},"manifestCanonicalText":"{}","sourceRefs":%s}""".formatted(s.analysis(), fixed.inputHash(), "b".repeat(64), manifestChecksum, sources)));
		var classified = commands.claim(classification, "worker-a", 60);
		commands.prepareSend(classified, "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
		commands.receive(classified, "{\"ok\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8), true, 11);
		commands.validate(classified, a509.sai42.analysis.llm.persistence.LlmLedgerCommands.ValidationStatus.VALIDATED, JSON.readTree(
			"{\"classificationRequestId\":\"%s\",\"inputHash\":\"%s\"}".formatted(classification.requestId(), fixed.inputHash())), null, null);
		String canonical = jdbc.queryForObject("""
			SELECT jsonb_build_object('planId',?::text,'planVersion','plan/v1','planHash',NULL,'analysisId',a.id,'inputHash',a.input_hash,
			    'classificationRequestId',?::text,'fixedVersions',jsonb_build_object('profileRevisionId',p.id,'profileVersion',p.revision_no,
			        'profileHash',p.profile_hash,'noticeVersionId',n.id,'noticeVersionNo',n.revision_no,'adoptionGeneration',1,
			        'noticeInputHash',n.input_hash,'structureVersion',n.structure_version,'canonicalHash',n.canonical_hash),
			    'manifestChecksum',?::text,'rubricVersion','rubric/v1',
			    'eligibility',jsonb_build_object('summary','SATISFIED','judgments','{}'::jsonb,'reviewRequired',false),
			    'officialItems','[]'::jsonb,'bonusItems','[]'::jsonb,'deferredItems','[]'::jsonb,'status','READY')::text
			FROM company_opportunity_analyses a JOIN company_profile_revisions p ON p.id=a.company_profile_revision_id
			JOIN opportunity_revision n ON n.id=a.opportunity_revision_id WHERE a.id=?""", String.class,
			UUID.randomUUID().toString(), classification.requestId().toString(), manifestChecksum, s.analysis());
		String planHash = a509.sai42.common.idempotency.RequestHasher.sha256(canonical);
		UUID planRow = jdbc.queryForObject("SELECT sp_be3_llm_register_plan(?::uuid,jsonb_set(?::jsonb,'{planHash}',to_jsonb(?::text)),?,'{}'::jsonb,'{}')",
			UUID.class, s.analysis(), canonical, planHash, canonical);

		// 채점 호출: 실제 GMS 채팅 클라이언트 + 실제 원장(계획 행 참조)
		var stage = a509.sai42.analysis.llm.api.AssessmentFailure.Stage.SCORING;
		UUID requestId = UUID.randomUUID();
		var chat = new a509.sai42.analysis.llm.api.ChatCompletionGateway.ChatRequest(stage, requestId, "gpt-test", "rules", "fixture", "scoring-response-v2", 256);
		var registration = (tools.jackson.databind.node.ObjectNode) JSON.readTree("""
			{"analysisId":"%s","stage":"SCORING","inputHash":"%s","inputChecksum":"%s","manifestChecksum":"%s",
			 "manifestJson":{},"manifestCanonicalText":"{}","sourceRefs":%s,"planRowId":"%s"}""".formatted(s.analysis(), fixed.inputHash(), "c".repeat(64),
			manifestChecksum, sources, planRow));
		var builder = org.springframework.web.client.RestClient.builder();
		var server = org.springframework.test.web.client.MockRestServiceServer.bindTo(builder).build();
		var properties = new a509.sai42.analysis.llm.config.LlmAssessmentProperties(true, "https://gms.test", "/v1/chat/completions", "secret-key",
			"gpt-test", java.time.Duration.ofSeconds(5), 256, 500, 20, 20, "GMS");
		var client = new a509.sai42.analysis.llm.client.GmsChatCompletionClient(builder.baseUrl(properties.baseUrl()).build(), properties,
			org.mockito.Mockito.mock(a509.sai42.analysis.llm.persistence.AssessmentWireStore.class));
		var adapter = new a509.sai42.analysis.llm.persistence.LedgerCallAdapter(commands, 8192);
		String raw = "{\"id\":\"chatcmpl-1\",\"model\":\"gpt-test-2026\",\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\","
			+ "\"content\":\"{}\"}}],\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":3}}";
		server.expect(org.springframework.test.web.client.ExpectedCount.once(),
				org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo("https://gms.test/v1/chat/completions"))
			.andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess(raw,
				org.springframework.http.MediaType.APPLICATION_JSON));
		var result = JSON.readTree("{\"scoringRequestId\":\"%s\",\"planHash\":\"%s\",\"officialScores\":[],\"bonusScores\":[],\"inputLimitations\":[]}"
			.formatted(requestId, planHash));
		var registrar = new a509.sai42.analysis.llm.persistence.LedgerCallRegistrar(jdbc, JSON);
		java.util.function.Function<tools.jackson.databind.JsonNode, String> run = given -> client.completeRecorded(chat, adapter,
			registrar.attempt(requestId), given, "worker-a", 60, completion -> new a509.sai42.analysis.llm.persistence.LedgerCallAdapter.Validated<>(
				completion.text(), a509.sai42.analysis.llm.persistence.LlmLedgerCommands.ValidationStatus.VALIDATED, result, completion.text(), null));

		assertThat(run.apply(registration)).as("첫 실행: 송신·보관·원장 채점 검사 통과").isEqualTo("{}");
		assertThat(run.apply(registration)).as("재실행: 보관 응답 재검증").isEqualTo("{}");
		assertThat(run.apply(registration)).isEqualTo("{}");
		server.verify();
		assertThat(jdbc.queryForMap("SELECT count(*) calls, max(stage) stage, max(validation_status) status, max(plan_row_id::text) plan_row "
			+ "FROM analysis_llm_ledger WHERE request_id=? AND kind='CALL'", requestId)).containsEntry("calls", 1L).containsEntry("stage", "SCORING")
			.containsEntry("status", "VALIDATED").containsEntry("plan_row", planRow.toString());
		// 계획 해시·근거가 달라져 입력 체크섬이 바뀐 재실행은 보관 응답을 받지 않는다
		var changed = registration.deepCopy().put("inputChecksum", "0".repeat(64));
		assertThatThrownBy(() -> run.apply(changed)).hasMessageContaining("different fixed request");
		server.verify();
	}

	/** 9.6 표본 요청(AI 인계 1.2 표본의 고정 입력). */
	static a509.sai42.analysis.taskfit.integration.TaskMatchClient.Request sampleTaskMatchRequest(tools.jackson.databind.JsonNode fixed) {
		List<a509.sai42.analysis.taskfit.integration.TaskMatchClient.Task> tasks = new java.util.ArrayList<>();
		for (var t : fixed.get("tasks")) {
			var ids = new java.util.LinkedHashSet<UUID>();
			t.get("noticeEvidenceIds").forEach(id -> ids.add(UUID.fromString(id.asString())));
			tasks.add(new a509.sai42.analysis.taskfit.integration.TaskMatchClient.Task(UUID.fromString(t.get("id").asString()), t.get("text").asString(), ids,
				a509.sai42.analysis.taskfit.integration.TaskMatchClient.EvidenceSource.valueOf(t.get("evidenceSource").asString())));
		}
		List<a509.sai42.analysis.taskfit.integration.TaskMatchClient.Project> projects = new java.util.ArrayList<>();
		for (var p : fixed.get("projects")) {
			var ids = new java.util.LinkedHashSet<UUID>();
			p.get("companyEvidenceIds").forEach(id -> ids.add(UUID.fromString(id.asString())));
			projects.add(new a509.sai42.analysis.taskfit.integration.TaskMatchClient.Project(UUID.fromString(p.get("id").asString()), p.get("title").asString(),
				p.get("description").asString(), p.get("sourceType").asString(), ids));
		}
		return new a509.sai42.analysis.taskfit.integration.TaskMatchClient.Request(UUID.fromString(fixed.get("companyId").asString()),
			DataBasis.valueOf(fixed.get("dataBasis").asString()), UUID.fromString(fixed.get("profileRevisionId").asString()),
			fixed.get("companyProfileVersion").asLong(), UUID.fromString(fixed.get("noticeVersionId").asString()), tasks, projects,
			fixed.get("companyComparisonCompleted").asBoolean(),
			fixed.path("evidenceFallbackReason").isString() ? fixed.get("evidenceFallbackReason").asString() : null);
	}

	static tools.jackson.databind.JsonNode taskMatchSample(String name) throws Exception {
		try (var in = Be3FinalizeAnalysisMigrationTest.class.getResourceAsStream("/contracts/ai-task-match-1.2/fixtures/adopted/" + name)) {
			return JSON.readTree(in);
		}
	}

	/**
	 * 설계 §2-2·§2-3·§2-5(인프라 요청 시험): 워커 조정기({@code AnalysisExecutionService})·항목 대기열·실제 원장·9.6 클라이언트를 이어
	 * 후처리 중단부터 완료까지 돈다. GMS는 처음 한 번만 나간다.
	 * <ol>
	 *   <li>후처리 연결 오류 → 원장 RECEIVED·검증 전, 항목은 닫히지 않고 다시 대기열(초안 RUNNING 유지)</li>
	 *   <li>원장 점유가 아직 살아 있을 때 재실행 → 검증 재개가 막혀(55P03) 다시 대기</li>
	 *   <li>복구 중 다시 연결 오류 → 원장 RECEIVED 그대로, 다시 대기</li>
	 *   <li>후처리 성공(검증 완료) 직후 결과 저장 TX에서 워커가 죽음 → 항목 점유 만료 재큐잉</li>
	 *   <li>재실행 → 보관 검증 결과 재사용(GMS·AI 후처리 호출 없음) → 결과 저장 → 최종화</li>
	 * </ol>
	 */
	@Test void taskMatchPostprocessRecoveryCompletesThroughTheWorkerWithoutAnotherPaidCall() throws Exception {
		var s = scenario();
		configureLlmBudgetWithTaskMatch();
		var fixed = ledgerFixed(s);
		var commands = LEDGER();
		var registrar = new a509.sai42.analysis.llm.persistence.LedgerCallRegistrar(jdbc, JSON);
		var sample = taskMatchSample("finish.request.json");
		var request = sampleTaskMatchRequest(sample.get("fixedInput"));
		var prepared = taskMatchSample("prepare.response.json");
		var finish = taskMatchSample("finish.response.json");
		byte[] gmsBody = JSON.writeValueAsString(sample.get("modelResponse")).getBytes(java.nio.charset.StandardCharsets.UTF_8);
		UUID requestId = UUID.randomUUID();
		int ledgerLease = 3;

		var gmsSends = new java.util.concurrent.atomic.AtomicInteger();
		var validateCalls = new java.util.concurrent.atomic.AtomicInteger();
		var postprocessUp = new java.util.concurrent.atomic.AtomicBoolean(false);
		var crashOnPersist = new java.util.concurrent.atomic.AtomicBoolean(false);
		var persisted = new java.util.concurrent.atomic.AtomicInteger();
		var ai = new a509.sai42.analysis.taskfit.integration.LedgerTaskMatchClient.AiEndpoint() {
			@Override public Reply prepare(tools.jackson.databind.node.ObjectNode body) { return new Reply(200, prepared); }
			@Override public Reply validate(tools.jackson.databind.node.ObjectNode body) {
				validateCalls.incrementAndGet();
				if (!postprocessUp.get()) throw new org.springframework.web.client.ResourceAccessException("Call exceeded its total deadline");
				return new Reply(200, finish);
			}
		};
		a509.sai42.analysis.taskfit.integration.LedgerTaskMatchClient.GmsTransport gms = body -> {
			gmsSends.incrementAndGet();
			return new a509.sai42.analysis.taskfit.integration.LedgerTaskMatchClient.GmsTransport.Reply(200, gmsBody);
		};
		var factory = new a509.sai42.analysis.taskfit.integration.TaskMatchClientFactory(ai, gms, "synthetic-model");
		var manager = new JdbcTransactionManager(jdbc.getDataSource());
		var recorder = new a509.sai42.analysis.worker.AnalysisItemFailureRecorder(
			new a509.sai42.analysis.worker.AnalysisItemOutcomeRepository(new NamedParameterJdbcTemplate(jdbc.getDataSource())), manager,
			a509.sai42.analysis.worker.AnalysisItemFailureRecorder.PostprocessRetry.defaults(ledgerLease));
		var pipeline = new a509.sai42.analysis.worker.AnalysisExecutionPipeline() {
			@Override public void assertReady() { }
			@Override public Draft prepare(AnalysisItemClaimRepository.Claim claim) { return new Draft(s.analysis(), fixed.inputHash(), "fixture", "v1"); }
			@Override public Inference infer(AnalysisItemClaimRepository.Claim claim, Draft draft) {
				// 운영 연결과 같은 모양: 재점유도 같은 요청 ID, 시도는 원장에서 읽고, RECOVERY 명령을 함께 건다
				var binding = new a509.sai42.analysis.taskfit.integration.LedgerTaskMatchClient.Binding(
					new a509.sai42.analysis.llm.persistence.LedgerCallAdapter(commands, 8192), registrar.attempt(requestId),
					registrar.baseRegistration(fixed, a509.sai42.analysis.llm.api.AssessmentFailure.Stage.TASK_MATCH,
						Map.of("stage", "TASK_MATCH", "contract", "task-match-1.2", "model", "synthetic-model"), List.of()),
					"worker-a", ledgerLease, commands);
				var response = factory.client(binding).match(request);
				return new Inference(draft.modelVersion(), draft.promptVersion(), "{\"matches\":" + response.matches().size() + "}");
			}
			@Override public void persist(AnalysisItemClaimRepository.Claim claim, Draft draft, Inference inference) {
				if (crashOnPersist.getAndSet(false)) throw new Error("worker process died while saving results");
				persisted.incrementAndGet();
			}
			@Override public void failed(AnalysisItemClaimRepository.Claim claim, Stage stage, RuntimeException failure) { recorder.record(claim, stage, failure); }
		};
		var memberships = org.mockito.Mockito.mock(MembershipQueryService.class);
		org.mockito.Mockito.when(memberships.findAnalysisTargetCompanyIds(org.mockito.ArgumentMatchers.any())).thenReturn(List.of(s.company()));
		var finalizer = org.mockito.Mockito.mock(AnalysisFinalizationRepository.class);
		var worker = new a509.sai42.analysis.worker.AnalysisExecutionService(pipeline, manager, finalizer, memberships, claims);
		java.util.function.Supplier<Map<String, Object>> item = () -> jdbc.queryForMap(
			"SELECT item_status,error_code,error_message,attempt_count FROM analysis_job_items WHERE id=?", s.item());
		java.util.function.Supplier<Map<String, Object>> call = () -> jdbc.queryForMap(
			"SELECT transport_status,validation_status FROM analysis_llm_ledger WHERE request_id=? AND kind='CALL'", requestId);
		java.util.function.Supplier<AnalysisItemClaimRepository.Claim> reclaim = () -> {
			jdbc.update("UPDATE analysis_job_items SET next_retry_at=clock_timestamp()-interval '1 second' WHERE id=?", s.item());
			return tx.execute(st -> claims.claim(100)).stream().filter(c -> c.itemId().equals(s.item())).findFirst().orElseThrow();
		};

		// ① 첫 실행: GMS 응답은 받았지만 후처리가 닿지 않는다
		worker.execute(currentClaim(s));
		assertThat(gmsSends.get()).isEqualTo(1);
		assertThat(call.get()).containsEntry("transport_status", "RECEIVED").containsEntry("validation_status", "NOT_VALIDATED");
		assertThat(item.get()).containsEntry("item_status", "QUEUED").containsEntry("error_code", "TASK_MATCH_POSTPROCESS_PENDING")
			.containsEntry("error_message", "UNREACHABLE");
		assertThat(s.analysisRow().get("analysis_status")).as("초안은 다음 점유가 이어 쓴다").isEqualTo("RUNNING");
		assertThat(tx.execute(st -> claims.claim(100)).stream().noneMatch(c -> c.itemId().equals(s.item()))).as("재시도 시각 전에는 점유되지 않는다").isTrue();

		// ② 원장 점유(첫 송신)가 아직 살아 있으면 검증 재개가 막힌다 → 다시 대기(후처리 호출 없음)
		worker.execute(reclaim.get());
		assertThat(validateCalls.get()).as("검증 재개를 점유하지 못해 후처리를 부르지 않았다").isEqualTo(1);
		assertThat(item.get()).containsEntry("item_status", "QUEUED").containsEntry("error_code", "TASK_MATCH_POSTPROCESS_PENDING");

		// ③ 원장 점유가 끝난 뒤 복구 재실행, 그러나 후처리는 여전히 닿지 않는다 → 원장 RECEIVED 그대로
		Thread.sleep(ledgerLease * 1000L + 300);
		worker.execute(reclaim.get());
		assertThat(validateCalls.get()).isEqualTo(2);
		assertThat(call.get()).containsEntry("transport_status", "RECEIVED").containsEntry("validation_status", "NOT_VALIDATED");
		assertThat(item.get()).containsEntry("item_status", "QUEUED");

		// ④ 후처리 복구: 검증은 끝났지만 결과 저장 TX에서 워커가 죽는다 → 항목은 PROCESSING으로 남고 점유 만료 재큐잉이 되살린다
		Thread.sleep(ledgerLease * 1000L + 300);
		postprocessUp.set(true);
		crashOnPersist.set(true);
		var dying = reclaim.get();
		assertThatThrownBy(() -> worker.execute(dying)).isInstanceOf(Error.class);
		assertThat(validateCalls.get()).isEqualTo(3);
		assertThat(call.get()).containsEntry("transport_status", "RECEIVED").containsEntry("validation_status", "VALIDATED");
		assertThat(item.get()).containsEntry("item_status", "PROCESSING");
		expireLease(s.item());
		assertThat(requeue(s.item(), dying.attempt(), 3)).as("후처리 재시도 3회 뒤 세대 4여도 기본 한도 3에 걸리지 않는다").isEqualTo("REQUEUED");

		// ⑤ 재실행: 보관 검증 결과 재사용 → 저장 → 최종화. GMS·후처리 호출은 늘지 않는다
		var last = reclaim.get();
		worker.execute(last);
		assertThat(gmsSends.get()).as("GMS는 처음 한 번만").isEqualTo(1);
		assertThat(validateCalls.get()).as("검증이 끝난 결과는 후처리를 다시 부르지 않는다").isEqualTo(3);
		assertThat(persisted.get()).isEqualTo(1);
		org.mockito.Mockito.verify(finalizer).finalizeAnalysis(org.mockito.ArgumentMatchers.eq(s.analysis()), org.mockito.ArgumentMatchers.any(),
			org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq("analysis:" + s.analysis() + ":" + last.requestSequence()));
		assertThat(jdbc.queryForObject("SELECT count(*) FROM analysis_llm_ledger WHERE request_id=? AND kind='CALL'", Long.class, requestId))
			.as("시도는 하나뿐").isEqualTo(1L);
		assertThat(last.attempt()).as("첫 실행 + 재실행 4회").isEqualTo(5);
		assertThat(jdbc.queryForObject("SELECT postprocess_retry_count FROM analysis_job_items WHERE id=?", Integer.class, s.item()))
			.as("후처리 대기 재시도는 ①②③ 세 번뿐 — 점유 만료 재큐잉(④)은 세지 않는다").isEqualTo(3);
	}

	/** 이 시나리오 분석에 응답을 모두 보관했고 검증 전인 9.6 원장 호출 하나를 만든다(후처리 중단 상태). */
	static a509.sai42.analysis.llm.persistence.LlmLedgerCommands.Attempt storedTaskMatchAwaitingValidation(Scenario s, int leaseSeconds) {
		var fixed = ledgerFixed(s);
		var registrar = new a509.sai42.analysis.llm.persistence.LedgerCallRegistrar(jdbc, JSON);
		var attempt = registrar.attempt(UUID.randomUUID());
		var base = (tools.jackson.databind.node.ObjectNode) registrar.baseRegistration(fixed, a509.sai42.analysis.llm.api.AssessmentFailure.Stage.TASK_MATCH,
			Map.of("stage", "TASK_MATCH", "contract", "task-match-1.2", "model", "m"), List.of());
		LEDGER().registerCall(attempt, base.put("inputChecksum", "f".repeat(64)));
		var claim = LEDGER().claim(attempt, "worker-a", leaseSeconds);
		LEDGER().prepareSend(claim, "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
		byte[] response = "{\"choices\":[]}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
		LEDGER().receive(claim, response, true, response.length);
		return attempt;
	}

	/**
	 * 항목 가드: 후처리 대기 재시도는 전용 칸으로 세고, 앱 런타임 역할은 소유자 함수로만 다시 대기열에 올린다.
	 * <ul>
	 *   <li>앱 역할의 직접 UPDATE(PROCESSING → QUEUED)는 항목 가드가 거절한다(지금까지 구현의 결함: 시험이 소유자 계정이라 드러나지 않았다).</li>
	 *   <li>앱 역할이 소유자 함수로 다시 올리면 재시도 횟수가 1 오르고, 간격은 그 횟수로 정한다.</li>
	 *   <li>점유 만료 재큐잉으로 점유 세대가 올라가도 재시도 횟수·간격은 그대로다("추가 재시도 N회"가 줄지 않는다).</li>
	 *   <li>회차를 다 쓰면 실패로 닫는다.</li>
	 * </ul>
	 */
	@Test void postprocessRetriesAreCountedApartFromItemClaimsAndRunAsTheAppRole() throws Exception {
		var s = scenario();
		configureLlmBudgetWithTaskMatch();
		storedTaskMatchAwaitingValidation(s, 60);
		String role = "be3_postpone_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
		jdbc.execute("CREATE ROLE " + role + " NOLOGIN");
		jdbc.queryForList("SELECT sp_configure_be3_runtime_role('" + role + "')");
		// 운영 앱 역할은 BE3 밖 표(BE1·BE2 등)를 공통 부여로 읽고 쓴다(after-migration-grants.sql). 가드가 공고·프로필 표를 볼 때 필요하다
		jdbc.execute("""
			DO $$ DECLARE t record; BEGIN
			  FOR t IN SELECT c.relname FROM pg_class c WHERE c.relnamespace='public'::regnamespace AND c.relkind IN ('r','p')
			    AND c.relname <> 'flyway_schema_history' AND c.relname <> ALL(ARRAY['quality_policies','company_opportunity_analyses',
			      'eligibility_results','requirement_results','evaluation_preparation_results','analysis_evidence_links','analysis_filter_results',
			      'analysis_jobs','analysis_job_items','analysis_job_dispatches','analysis_invalidations','current_recommendations',
			      'recommendation_changes','analysis_llm_ledger','analysis_correction_observations']) LOOP
			    EXECUTE format('GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE public.%I TO %I', t.relname, '""" + role + """
			');
			  END LOOP; END $$""");
		var single = new org.springframework.jdbc.datasource.SingleConnectionDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword(), true);
		try {
			var session = new org.springframework.jdbc.core.JdbcTemplate(single);
			var recorder = new a509.sai42.analysis.worker.AnalysisItemFailureRecorder(
				new a509.sai42.analysis.worker.AnalysisItemOutcomeRepository(new NamedParameterJdbcTemplate(single)), new JdbcTransactionManager(single),
				new a509.sai42.analysis.worker.AnalysisItemFailureRecorder.PostprocessRetry(
					List.of(java.time.Duration.ofSeconds(60), java.time.Duration.ofSeconds(120)), 300));
			java.util.function.IntFunction<a509.sai42.analysis.taskfit.integration.TaskMatchPostprocessInterrupted> pending = status ->
				new a509.sai42.analysis.taskfit.integration.TaskMatchPostprocessInterrupted(
					a509.sai42.analysis.taskfit.integration.TaskMatchPostprocessInterrupted.Reason.PENDING, status, "fixture", null);
			java.util.function.Supplier<Map<String, Object>> item = () -> jdbc.queryForMap("""
				SELECT item_status,error_code,error_message,attempt_count,postprocess_retry_count,
				       EXTRACT(EPOCH FROM next_retry_at-clock_timestamp())::int AS wait FROM analysis_job_items WHERE id=?""", s.item());
			java.util.function.Supplier<AnalysisItemClaimRepository.Claim> reclaim = () -> {
				jdbc.update("UPDATE analysis_job_items SET next_retry_at=clock_timestamp()-interval '1 second' WHERE id=?", s.item());
				return tx.execute(st -> claims.claim(100)).stream().filter(c -> c.itemId().equals(s.item())).findFirst().orElseThrow();
			};

			var first = currentClaim(s);
			session.execute("SET SESSION AUTHORIZATION " + role);
			assertThatThrownBy(() -> session.update("UPDATE analysis_job_items SET item_status='QUEUED' WHERE id=?", s.item()))
				.as("앱 역할의 직접 재큐잉은 항목 가드에서 거절된다(소유자 전용 전환, 소유자 확인 함수도 앱 역할에는 닫혀 있다)")
				.isInstanceOf(org.springframework.dao.DataAccessException.class).hasStackTraceContaining("fn_be3_item_guard");
			assertThat(jdbc.queryForObject("SELECT item_status FROM analysis_job_items WHERE id=?", String.class, s.item())).isEqualTo("PROCESSING");
			assertThat(recorder.record(first, a509.sai42.analysis.worker.AnalysisExecutionPipeline.Stage.INFER, pending.apply(0))).isFalse();
			session.execute("RESET SESSION AUTHORIZATION");
			assertThat(item.get()).containsEntry("item_status", "QUEUED").containsEntry("error_code", "TASK_MATCH_POSTPROCESS_PENDING")
				.containsEntry("error_message", "UNREACHABLE").containsEntry("postprocess_retry_count", 1);
			assertThat((Integer) item.get().get("wait")).as("첫 재시도는 원장 lease(300초) 뒤").isGreaterThan(250);
			assertThat(s.analysisRow().get("analysis_status")).isEqualTo("RUNNING");

			// 점유 만료 재큐잉이 끼어도(점유 세대 2 → 3) 후처리 재시도 횟수는 1 그대로다
			var second = reclaim.get();
			expireLease(s.item());
			assertThat(requeue(s.item(), second.attempt(), 3)).isEqualTo("REQUEUED");
			var third = reclaim.get();
			assertThat(third.attempt()).isEqualTo(3);
			assertThat(item.get()).containsEntry("postprocess_retry_count", 1);
			// 옛 세대의 점유로는 다시 올릴 수 없다
			session.execute("SET SESSION AUTHORIZATION " + role);
			assertThat(recorder.record(second, a509.sai42.analysis.worker.AnalysisExecutionPipeline.Stage.INFER, pending.apply(503))).isFalse();
			session.execute("RESET SESSION AUTHORIZATION");
			assertThat(item.get()).containsEntry("item_status", "PROCESSING").containsEntry("postprocess_retry_count", 1);

			session.execute("SET SESSION AUTHORIZATION " + role);
			assertThat(recorder.record(third, a509.sai42.analysis.worker.AnalysisExecutionPipeline.Stage.INFER, pending.apply(503))).isFalse();
			session.execute("RESET SESSION AUTHORIZATION");
			assertThat(item.get()).containsEntry("item_status", "QUEUED").containsEntry("error_message", "HTTP_503")
				.containsEntry("postprocess_retry_count", 2);
			assertThat((Integer) item.get().get("wait")).as("점유 세대가 3이어도 간격은 두 번째 재시도 값").isBetween(100, 120);

			// 추가 재시도 2회를 다 쓴 뒤의 대기는 실패로 닫는다
			// 이번에는 점유(QUEUED → PROCESSING)·연장·결과 표 쓰기·종료(→ FAILED)까지 앱 역할로 한다. 가드·제약이 호출자 권한으로 부르는
			// 내부 함수를 설정기가 열어야 가능하다(V202611111910_03 4번, V202611121000_03). 그 전에는 "permission denied for function"으로 막혔다
			jdbc.update("UPDATE analysis_job_items SET next_retry_at=clock_timestamp()-interval '1 second' WHERE id=?", s.item());
			session.execute("SET SESSION AUTHORIZATION " + role);
			var roleClaims = new AnalysisItemClaimRepository(new NamedParameterJdbcTemplate(single));
			// 다른 시험의 대기 항목까지 가져가지 않게 이 작업만 남을 때까지가 아니라 한 번만 점유하고 이 항목을 찾는다
			var fourth = new TransactionTemplate(new JdbcTransactionManager(single)).execute(st -> roleClaims.claim(100)).stream()
				.filter(c -> c.itemId().equals(s.item())).findFirst().orElseThrow();
			assertThat(fourth.attempt()).isEqualTo(4);
			assertThat(roleClaims.extendLease(fourth, 300)).as("앱 역할의 점유 연장").isTrue();
			assertThat(session.update("UPDATE company_opportunity_analyses SET decision_basis_at=clock_timestamp() WHERE id=?", s.analysis()))
				.as("앱 역할의 분석 초안 갱신(101 CHECK 제약·가드)").isEqualTo(1);
			assertThat(session.update("UPDATE requirement_results SET reason_text='fixture-by-role' WHERE analysis_id=?", s.analysis()))
				.as("앱 역할의 과업 결과 갱신(103 가드)").isEqualTo(2);
			assertThat(recorder.record(fourth, a509.sai42.analysis.worker.AnalysisExecutionPipeline.Stage.INFER, pending.apply(500))).isTrue();
			session.execute("RESET SESSION AUTHORIZATION");
			assertThat(item.get()).containsEntry("item_status", "FAILED").containsEntry("error_code", "TASK_MATCH_POSTPROCESS_EXHAUSTED");
		} finally {
			single.destroy();
		}
	}

	/**
	 * 검증 재개 점유(lease)가 살아 있는 동안 다른 복구는 점유하지 못하고, lease가 끝난 뒤 다른 복구가 점유하면
	 * 늦게 끝난 옛 복구는 검증 결과를 기록하지 못한다(점유 토큰·세대). 보관 응답은 한 번만 검증 완료가 된다.
	 */
	@Test void resumedValidationIsExclusiveAndAnExpiredResumerCannotRecordItsResult() throws Exception {
		var s = scenario();
		configureLlmBudgetWithTaskMatch();
		var attempt = storedTaskMatchAwaitingValidation(s, 1);
		var validated = JSON.readTree("{\"wireRequestSha256\":\"" + "a".repeat(64) + "\",\"matches\":[]}");
		Thread.sleep(1200);

		var slow = LEDGER().resumeValidation(attempt, "recovery-slow", 1);
		assertThatThrownBy(() -> LEDGER().resumeValidation(attempt, "recovery-fast", 60)).as("점유 중에는 다른 복구가 들어오지 못한다")
			.hasStackTraceContaining("Call already claimed");
		Thread.sleep(1200);
		var fast = LEDGER().resumeValidation(attempt, "recovery-fast", 60);
		assertThat(fast.fence()).as("새 점유는 세대가 올라간다").isGreaterThan(slow.fence());

		assertThatThrownBy(() -> LEDGER().validate(slow, a509.sai42.analysis.llm.persistence.LlmLedgerCommands.ValidationStatus.VALIDATED, validated, null, null))
			.as("lease가 끝나 점유를 넘겨준 옛 복구는 기록하지 못한다").isInstanceOf(RuntimeException.class);
		assertThat(jdbc.queryForObject("SELECT validation_status FROM analysis_llm_ledger WHERE request_id=? AND kind='CALL'", String.class,
			attempt.requestId())).isEqualTo("NOT_VALIDATED");
		LEDGER().validate(fast, a509.sai42.analysis.llm.persistence.LlmLedgerCommands.ValidationStatus.VALIDATED, validated, null, null);
		assertThat(jdbc.queryForObject("SELECT validation_status FROM analysis_llm_ledger WHERE request_id=? AND kind='CALL'", String.class,
			attempt.requestId())).isEqualTo("VALIDATED");
		assertThatThrownBy(() -> LEDGER().resumeValidation(attempt, "recovery-late", 60)).as("검증이 끝난 응답은 다시 재개할 수 없다")
			.hasStackTraceContaining("Claim cannot replay or replace a response");
	}

	/**
	 * V202611121010_03: 후처리 인증 실패(401·403) 뒤 항목은 닫히지 않고 운영자 재개 대기로 남는다.
	 * 워커가 자동으로 점유하지 않고, 운영자가 소유자 SQL로 풀면 다시 점유돼 <b>같은 원장 시도의 보관 응답</b>으로 검증을 재개한다(새 시도·재송신 없음).
	 */
	@Test void authFailureHoldsTheItemForAnOperatorAndResumesTheSameStoredAttempt() throws Exception {
		var s = scenario();
		configureLlmBudgetWithTaskMatch();
		var attempt = storedTaskMatchAwaitingValidation(s, 1);
		var recorder = new a509.sai42.analysis.worker.AnalysisItemFailureRecorder(
			new a509.sai42.analysis.worker.AnalysisItemOutcomeRepository(new NamedParameterJdbcTemplate(jdbc.getDataSource())),
			new JdbcTransactionManager(jdbc.getDataSource()), a509.sai42.analysis.worker.AnalysisItemFailureRecorder.PostprocessRetry.defaults(1));
		var auth = new a509.sai42.analysis.taskfit.integration.TaskMatchPostprocessInterrupted(
			a509.sai42.analysis.taskfit.integration.TaskMatchPostprocessInterrupted.Reason.AUTH, 401, "fixture", null);
		java.util.function.Supplier<Map<String, Object>> item = () -> jdbc.queryForMap("""
			SELECT item_status,error_code,error_message,postprocess_retry_count,next_retry_at='infinity'::timestamptz AS held FROM analysis_job_items WHERE id=?""",
			s.item());
		java.util.function.Supplier<java.util.Optional<AnalysisItemClaimRepository.Claim>> claimNow = () ->
			tx.execute(st -> claims.claim(100)).stream().filter(c -> c.itemId().equals(s.item())).findFirst();
		String release = "SELECT sp_be3_release_operator_held_analysis_item(?::uuid)";

		assertThat(jdbc.queryForObject(release, String.class, s.item())).as("대기가 아닌 항목은 풀지 않는다").isEqualTo("NOT_HELD");
		var first = currentClaim(s);
		assertThat(recorder.record(first, a509.sai42.analysis.worker.AnalysisExecutionPipeline.Stage.INFER, auth)).as("닫지 않는다").isFalse();
		assertThat(item.get()).containsEntry("item_status", "QUEUED").containsEntry("error_code", "TASK_MATCH_AI_AUTH")
			.containsEntry("error_message", "HTTP_401").containsEntry("postprocess_retry_count", 0).containsEntry("held", true);
		assertThat(s.analysisRow().get("analysis_status")).isEqualTo("RUNNING");
		assertThat(claimNow.get()).as("운영자가 풀기 전에는 워커가 점유하지 않는다").isEmpty();
		// 점유 만료 재큐잉 함수도 대기 항목을 건드리지 않는다(PROCESSING만 대상)
		assertThat(requeue(s.item(), first.attempt(), 10)).isEqualTo("STALE");

		// 운영자: 인증을 고친 뒤 소유자 SQL로 푼다 → 바로 점유 가능
		assertThat(jdbc.queryForObject(release, String.class, s.item())).isEqualTo("RELEASED");
		assertThat(jdbc.queryForObject(release, String.class, s.item())).as("두 번 풀지 않는다").isEqualTo("NOT_HELD");
		var resumed = claimNow.get().orElseThrow();
		assertThat(resumed.attempt()).isEqualTo(first.attempt() + 1);

		// 재개: 같은 원장 시도(번호 그대로)의 보관 응답을 검증 재개로 끝낸다. 새 시도를 만들지 않는다
		var registrar = new a509.sai42.analysis.llm.persistence.LedgerCallRegistrar(jdbc, JSON);
		assertThat(registrar.attempt(attempt.requestId()).number()).isEqualTo(attempt.number());
		Thread.sleep(1200);
		var claim = LEDGER().resumeValidation(attempt, "recovery-a", 60);
		LEDGER().validate(claim, a509.sai42.analysis.llm.persistence.LlmLedgerCommands.ValidationStatus.VALIDATED,
			JSON.readTree("{\"wireRequestSha256\":\"" + "a".repeat(64) + "\",\"matches\":[]}"), null, null);
		assertThat(jdbc.queryForMap("SELECT count(*) calls, max(transport_status) transport, max(validation_status) validation "
			+ "FROM analysis_llm_ledger WHERE request_id=? AND kind='CALL'", attempt.requestId()))
			.containsEntry("calls", 1L).containsEntry("transport", "RECEIVED").containsEntry("validation", "VALIDATED");

		// 검증이 끝난 뒤에는 운영자 대기로 둘 것이 없다: 다시 인증 실패가 와도 닫는다
		assertThat(recorder.record(resumed, a509.sai42.analysis.worker.AnalysisExecutionPipeline.Stage.INFER, auth)).isTrue();
		assertThat(item.get()).containsEntry("item_status", "FAILED").containsEntry("error_code", "TASK_MATCH_AI_AUTH");
	}

	/**
	 * (AI·인프라 재현): 인증 보류 → 해제 → 재점유를 두 번 하면 점유 세대가 3이 된다. 지금까지는 그다음 워커 점유가 한 번만
	 * 만료돼도 만료 복구 기본 한도 3에 걸려 RECOVERY_EXHAUSTED로 닫혔다. 수동 재개로 생긴 세대는 operator_resume_count로 빼고 센다.
	 */
	@Test void operatorResumesDoNotSpendTheExpiredClaimRecoveryBudget() {
		var s = scenario();
		configureLlmBudgetWithTaskMatch();
		storedTaskMatchAwaitingValidation(s, 1);
		var recorder = new a509.sai42.analysis.worker.AnalysisItemFailureRecorder(
			new a509.sai42.analysis.worker.AnalysisItemOutcomeRepository(new NamedParameterJdbcTemplate(jdbc.getDataSource())),
			new JdbcTransactionManager(jdbc.getDataSource()), a509.sai42.analysis.worker.AnalysisItemFailureRecorder.PostprocessRetry.defaults(1));
		var auth = new a509.sai42.analysis.taskfit.integration.TaskMatchPostprocessInterrupted(
			a509.sai42.analysis.taskfit.integration.TaskMatchPostprocessInterrupted.Reason.AUTH, 403, "fixture", null);
		java.util.function.Supplier<AnalysisItemClaimRepository.Claim> claimNow = () ->
			tx.execute(st -> claims.claim(100)).stream().filter(c -> c.itemId().equals(s.item())).findFirst().orElseThrow();
		String release = "SELECT sp_be3_release_operator_held_analysis_item(?::uuid)";

		var claim = currentClaim(s);
		int firstAttempt = claim.attempt();
		for (int round = 1; round <= 2; round++) {
			assertThat(recorder.record(claim, a509.sai42.analysis.worker.AnalysisExecutionPipeline.Stage.INFER, auth)).as("보류 %d회", round).isFalse();
			assertThat(jdbc.queryForObject(release, String.class, s.item())).isEqualTo("RELEASED");
			claim = claimNow.get();
		}
		assertThat(claim.attempt()).as("수동 재개 두 번 뒤 점유 세대").isEqualTo(firstAttempt + 2);
		assertThat(jdbc.queryForMap("SELECT operator_resume_count,postprocess_retry_count FROM analysis_job_items WHERE id=?", s.item()))
			.containsEntry("operator_resume_count", 2).containsEntry("postprocess_retry_count", 0);

		// 이 워커가 죽어 점유가 한 번 만료된다 → 기본 한도 3에서도 다시 대기열에 오른다(닫히지 않는다)
		expireLease(s.item());
		assertThat(requeue(s.item(), claim.attempt(), 3)).isEqualTo("REQUEUED");
		assertThat(jdbc.queryForObject("SELECT analysis_status FROM company_opportunity_analyses WHERE analysis_job_item_id=?", String.class, s.item()))
			.isEqualTo("RUNNING");

		// 점유 만료만 센다: 만료가 한도(3)만큼 쌓이면 그때 닫힌다
		var next = claimNow.get();
		expireLease(s.item());
		assertThat(requeue(s.item(), next.attempt(), 3)).isEqualTo("REQUEUED");
		next = claimNow.get();
		expireLease(s.item());
		assertThat(requeue(s.item(), next.attempt(), 3)).as("만료로 생긴 세대 %d", next.attempt() - 2).isEqualTo("EXHAUSTED");
	}

	/**
	 * §10 입력 해시 봉투(D1~D5 확정 11-11)를 실제 BE2 채택 표에서 만든다: 채택 묶음의 S2가 채택한 R 3개의 봉인 해시·형식, 확정 프로필의 056 근거.
	 * 봉인 형식이 없는 R(BE2 정규화기 봉인)은 봉투를 만들지 않고 보류 사유를 낸다.
	 */
	@Test void inputHashEnvelopeReadsAdoptedSealsAndHoldsWithoutSealSchema() {
		var s = scenario();
		var claim = currentClaim(s);
		var hashing = new a509.sai42.analysis.worker.EnvelopeAnalysisInputHashing(new NamedParameterJdbcTemplate(jdbc.getDataSource()),
			new a509.sai42.analysis.input.FixedInputEnvelopeAssembler.Catalog("criteria-catalog-v1", "be3-reason-codes/v1"));
		var ready = new a509.sai42.analysis.input.NoticeFixedInputSource.Area(a509.sai42.analysis.input.NoticeFixedInputSource.AreaStatus.READY_DATA, null);
		var empty = new a509.sai42.analysis.input.NoticeFixedInputSource.Area(a509.sai42.analysis.input.NoticeFixedInputSource.AreaStatus.EMPTY_CONFIRMED, UUID.randomUUID());
		var input = new a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput(s.unitRevision(), 1, s.bundle(), 1, "fixture-" + s.bundle(),
			empty, List.of(), empty, List.of(), List.of(), ready,
			List.of(new a509.sai42.analysis.input.NoticeFixedInputSource.CoreTask(s.taskA(), "a", null, null, null, List.of(UUID.randomUUID())),
				new a509.sai42.analysis.input.NoticeFixedInputSource.CoreTask(s.taskB(), "b", null, null, null, List.of(UUID.randomUUID()))),
			List.of(new a509.sai42.analysis.input.NoticeFixedInputSource.TaskWeight(s.taskA(), new java.math.BigDecimal("0.50"), "equal-weight/v1", "EQUAL"),
				new a509.sai42.analysis.input.NoticeFixedInputSource.TaskWeight(s.taskB(), new java.math.BigDecimal("0.5"), "equal-weight/v1", "EQUAL")));

		// 채택이 끝난 뒤 그 묶음 R의 봉인 형식만 비운다(넓힌 S2 채택 검사는 채택 때만 본다, BE2 11-12)
		tx.executeWithoutResult(st -> {
			jdbc.execute("SET LOCAL session_replication_role = replica");
			jdbc.update("""
				UPDATE notice_result_set SET seal_schema_version=NULL
				WHERE id IN (SELECT result_set_id FROM notice_review_input_adoption a JOIN notice_adoption_bundle b ON b.review_snapshot_id=a.review_snapshot_id WHERE b.id=?)
				""", s.bundle());
		});
		// 시나리오의 R은 정규화기 봉인(형식 없음): 형식 없는 봉인 해시는 봉투 v1에 넣을 수 없어 보류
		assertThatThrownBy(() -> hashing.inputHash(claim, input)).isInstanceOf(IllegalStateException.class)
			.hasMessageStartingWith("INPUT_ENVELOPE_NOT_READY").hasMessageContaining("seal schema version");

		tx.executeWithoutResult(st -> {
			jdbc.execute("SET LOCAL session_replication_role = replica");
			jdbc.update("""
				UPDATE notice_result_set SET seal_schema_version='notice-result-set-seal/v2'
				WHERE id IN (SELECT result_set_id FROM notice_review_input_adoption a JOIN notice_adoption_bundle b ON b.review_snapshot_id=a.review_snapshot_id WHERE b.id=?)
				""", s.bundle());
		});
		var envelope = hashing.envelope(claim, input);
		assertThat(envelope.get("adoption").get("resultSets")).hasSize(3);
		var ids = new java.util.ArrayList<String>();
		envelope.get("adoption").get("resultSets").forEach(r -> {
			ids.add(r.get("resultSetId").asString());
			assertThat(r.get("sealHash").asString()).as("BE2 봉인 해시 원문").isEqualTo(r.get("resultSetId").asString());
		});
		assertThat(ids).isSorted();
		assertThat(envelope.get("subject").get("companyId").asString()).isEqualTo(s.company().toString());
		assertThat(envelope.get("subject").get("opportunityId").asString()).isEqualTo(s.unit().toString());
		assertThat(envelope.get("profile").get("profileVersion").asLong()).isEqualTo(1L);
		assertThat(envelope.get("profile").get("companyEvidence")).isEmpty();
		assertThat(envelope.get("weights").get("values").get(s.taskA().toString()).asString()).isEqualTo("0.5");
		String hash = hashing.inputHash(claim, input);
		assertThat(hash).matches("[0-9a-f]{64}").isEqualTo(hashing.inputHash(claim, input));
		assertThat(hash).isEqualTo(a509.sai42.analysis.input.JcsCanonicalizer.sha256(envelope));
	}

	/**
	 * §14 회사 단위 필요 정보(11-10, 11-12 다시 넣음): 게시·현재 분석의 COMPANY_INFO_REQUIRED 조건과 요청한 정형 필터(업종·지역)의
	 * UNDETERMINED 행만, 공고 버전·자격 요약·재분석 상태와 함께 모은다.
	 */
	@Test void requiredConditionsReadOnlyPublishedCurrentCompanyInfoRequiredResults() {
		var s = scenario();
		assertThat(s.finalize("required-" + s.item())).isEqualTo("PUBLISHED");
		var repository = new a509.sai42.analysis.repository.AnalysisQueryRepository(new NamedParameterJdbcTemplate(jdbc.getDataSource()));
		var codes = List.of(a509.sai42.analysis.eligibility.StructuredFilterResults.INDUSTRY, a509.sai42.analysis.eligibility.StructuredFilterResults.REGION);
		assertThat(repository.requiredConditions(s.company(), codes)).as("원문 확인 필요만 있으면 비어 있다").isEmpty();

		UUID rule = UUID.randomUUID();
		tx.executeWithoutResult(st -> { // 테스트 전용: 게시 뒤 결과는 불변이라 트리거를 끄고 부족 조건 판정·정형 필터 행을 넣는다
			jdbc.execute("SET LOCAL session_replication_role = replica");
			jdbc.update("""
				INSERT INTO eligibility_results(id,analysis_id,eligibility_rule_id,is_not_applicable,judgment_status,reason_text,application_scope,policy_version)
				VALUES(?,?,?,false,'COMPANY_INFO_REQUIRED','fixture','ALL','v1')""", UUID.randomUUID(), s.analysis(), rule);
			jdbc.update("DELETE FROM analysis_filter_results WHERE analysis_id=?", s.analysis());
			for (String[] f : new String[][] {{"STRUCTURED_INDUSTRY", "UNDETERMINED", "INDUSTRY_NOT_PROVIDED"},
				{"STRUCTURED_REGION", "PASSED", "REGION_WITHIN_LIMIT"}, {"STRUCTURED_SANCTION", "UNDETERMINED", "SANCTION_UNKNOWN"}})
				jdbc.update("""
					INSERT INTO analysis_filter_results(id,analysis_id,rule_code,application_status,reason_text,input_refs_json,basis_refs_json,policy_version)
					VALUES(?,?,?,?,?,'[]'::jsonb,'[]'::jsonb,'structured-eligibility/v1')""", UUID.randomUUID(), s.analysis(), f[0], f[1], f[2]);
		});
		var rows = repository.requiredConditions(s.company(), codes);
		assertThat(rows).as("010 행 먼저, 요청하지 않은 제재·통과한 지역 필터는 빠진다").hasSize(2);
		assertThat(rows.getFirst().noticeId()).isEqualTo(s.unit());
		assertThat(rows.getFirst().noticeVersionId()).isEqualTo(s.unitRevision());
		assertThat(rows.getFirst().ruleId()).isEqualTo(rule);
		assertThat(rows.getFirst().filterCode()).isNull();
		assertThat(rows.getFirst().eligibilitySummary()).isNotNull();
		assertThat(rows.getFirst().reanalysis()).as("최신 작업이 끝났으면 재분석 상태 없음").isNull();
		assertThat(rows.get(1).ruleId()).isNull();
		assertThat(rows.get(1).filterCode()).isEqualTo("STRUCTURED_INDUSTRY");
		assertThat(rows.get(1).filterReason()).isEqualTo("INDUSTRY_NOT_PROVIDED");
		assertThat(rows.get(1).analysisId()).isEqualTo(s.analysis());

		tx.executeWithoutResult(st -> {
			jdbc.execute("SET LOCAL session_replication_role = replica");
			jdbc.update("UPDATE current_recommendations SET publication_status='BLOCKED',blocked_at=now(),block_reason='QUALITY_DOWNGRADE' WHERE analysis_id=?",
				s.analysis());
		});
		assertThat(repository.requiredConditions(s.company(), codes)).as("게시가 차단된 분석은 뺀다").isEmpty();
	}
}
