package a509.sai42.conversation;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import a509.sai42.analysis.worker.AnalysisItemClaimRepository;
/** Valid BE3 publication fixture reused from Be3FinalizeAnalysisMigrationTest.
 * All actual FK/check/trigger constraints and the actual finalizer stay enabled. */
final class ChatBe3InvalidationFixture {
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
    static Scenario published(DataSource data) {
        jdbc=new JdbcTemplate(data);tx=new TransactionTemplate(new DataSourceTransactionManager(data));
        claims=new AnalysisItemClaimRepository(new NamedParameterJdbcTemplate(data));
        var scenario=scenario();
        if(!"PUBLISHED".equals(scenario.finalize("chat-test:"+scenario.analysis())))throw new IllegalStateException("fixture not published");
        return scenario;
    }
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
			VALUES(?,?,1,'v1','FINALIZED',?,'{"schema_version":1,"collection_state":{}}','{}','profile/v1',now(),now(),'TEST','COMPANY_SHARED')
			""", profile, company, "a".repeat(64));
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
			VALUES(?,?,'COMPANY_SHARED','ON_DEMAND_REQUESTED',fn_be3_normalize_application_context(?::jsonb),
			    fn_be3_application_context_hash(?::jsonb),'task-fit-v1',now())
			""", job, company, CONTEXT, CONTEXT);
		jdbc.update("""
			INSERT INTO analysis_job_items(id,analysis_job_id,company_id,opportunity_id,data_basis,request_sequence)
			VALUES(?,?,?,?,'COMPANY_SHARED',1)""", UUID.randomUUID(), job, company, unit);
		var claim = tx.execute(s -> claims.claim(100)).stream().filter(c -> c.jobId().equals(job)).findFirst().orElseThrow();

		UUID analysis = UUID.randomUUID();
		String fixed = fixedOverride != null ? fixedOverride : "{\"adoption\":{\"bundleId\":\"" + bundle + "\",\"pointerSeq\":1,\"contentHash\":\"fixture-" + bundle
			+ "\",\"tasksArea\":{\"status\":\"" + taskAreaStatus + "\",\"proofRef\":null}}}";
		jdbc.update("""
			INSERT INTO company_opportunity_analyses(id,opportunity_revision_id,company_profile_revision_id,data_basis,analysis_status,
			    request_sequence,publication_outcome,policy_version,model_version,prompt_version,input_hash,fixed_input_json,
			    target_item_ids_json,application_context_json,analysis_job_id,analysis_job_item_id,start_quality_transition_id)
			VALUES(?,?,?,'COMPANY_SHARED','RUNNING',1,'PENDING','v1','fixture','v1',?,?::jsonb,?::jsonb,fn_be3_normalize_application_context(?::jsonb),?,?,?)
			""", analysis, unitRevision, profile, "b".repeat(64), fixed, onlyTaskA ? "[\"" + taskA + "\"]" : "[\"" + taskA + "\",\"" + taskB + "\"]", CONTEXT,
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

}
