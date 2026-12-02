package a509.sai42.support;

import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * BE2 채택 묶음 fixture(check_llm_ledger.py seed_task_adoption과 같은 모양): 부모 공고 003에 S1 입력 선택·S2 검수·S3 핵심 과업 선택·
 * 채택 묶음·포인터. 실제 Flyway 스키마의 제약을 그대로 통과하는 값만 쓴다.
 */
public final class AdoptionFixture {

	/** @param bundle 채택 묶음, taskA·taskB 대표 011(본문·첨부), merged 병합 비대표, otherAreaTask 평가 영역 R의 011 */
	public record Adoption(UUID bundle, UUID taskA, UUID taskB, UUID merged, UUID otherAreaTask, UUID review, UUID taskSelection) {
	}

	private final JdbcTemplate jdbc;
	private final TransactionTemplate tx;

	public AdoptionFixture(JdbcTemplate jdbc, TransactionTemplate tx) {
		this.jdbc = jdbc;
		this.tx = tx;
	}

	public Adoption seed(UUID parent) {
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
			jdbc.update("""
				INSERT INTO notice_adoption_bundle(id,opportunity_revision_id,review_snapshot_id,task_selection_id,task_readiness,schema_version,
				    content_hash,normalized_content) VALUES(?,?,?,?,'READY','v1',?,'{}')""", bundle, parent, review, taskSelection, "fixture-" + bundle);
			jdbc.update("""
				INSERT INTO notice_adoption_pointer_history(opportunity_revision_id,pointer_seq,adoption_bundle_id,adopted_at,actor_type,actor_ref,reason_code)
				VALUES(?,1,?,now(),'SYSTEM','fixture','FIXTURE')""", parent, bundle);
			jdbc.update("INSERT INTO notice_adoption_pointer(opportunity_revision_id,adoption_bundle_id,pointer_seq) VALUES(?,?,1)", parent, bundle);
		});
		return new Adoption(bundle, taskA, taskB, merged, otherTask, review, taskSelection);
	}

	/** 같은 S2에서 S3를 다시 고른 다음 채택 세대(포인터 2)의 SQL. 구성원이 달라야 새 묶음이 된다. 실행은 호출자가 한다. */
	public static String advanceSql(UUID parent, Adoption adoption) {
		UUID next = UUID.randomUUID(), selection = UUID.randomUUID();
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
			""".formatted(next, parent, adoption.review(), adoption.taskSelection(), selection, adoption.bundle());
	}

	public Map<String, Object> pointer(UUID parent) {
		return jdbc.queryForMap("SELECT adoption_bundle_id,pointer_seq FROM notice_adoption_pointer WHERE opportunity_revision_id=?", parent);
	}
}
