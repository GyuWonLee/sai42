package a509.sai42.support;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import a509.sai42.analysis.llm.persistence.LlmLedgerCommands;
import a509.sai42.common.idempotency.RequestHasher;
import tools.jackson.databind.json.JsonMapper;

/** Published history for service tests using the actual Flyway schema. */
public final class PublicationRegressionFixture {
    private static final String HASH = "a".repeat(64);
    private static final String DECISION = """
        {"schema_version":1,
         "start":{"policy_version":"v1","allowed_for_analysis":true,"allowed_for_publication":true,"reason_code":null},
         "final":{"policy_version":"v1","allowed_for_analysis":true,"allowed_for_publication":true,"reason_code":null}}
        """;
    private static final String SUMMARY = """
        {"schema_version":1,"reasons":[],"company_strengths":[],"required_actions":[],
         "flags":{"needs_company_input":false,"needs_source_review":false},
         "sorting_basis":{"task_fit_score":null,"eligibility_confirmation_ratio":null,"effective_deadline_at":null}}
        """;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public PublicationRegressionFixture(JdbcTemplate jdbc,TransactionTemplate tx) {
        this.jdbc=jdbc;
        this.tx=tx;
    }

    public UUID company() {
        UUID id=UUID.randomUUID();
        jdbc.update("INSERT INTO companies(id,business_registration_no,company_status) VALUES(?,?,'ACTIVE')",
            id,Long.toString(java.util.concurrent.ThreadLocalRandom.current().nextLong(1_000_000_000L,10_000_000_000L)));
        return id;
    }

    public UUID profile(UUID company,String basis) {
        UUID id=UUID.randomUUID();
        jdbc.update("""
            INSERT INTO company_profile_revisions(id,company_id,revision_no,schema_version,profile_status,profile_hash,
                features_json,frozen_inputs_json,generation_policy_version,basis_at,finalized_at,change_reason,data_basis)
            SELECT ?,?,coalesce(max(revision_no),0)+1,'v1','FINALIZED',?,'{"schema_version":1,"collection_state":{}}',
                '{}','profile/v1',now(),now(),'TEST',?
            FROM company_profile_revisions WHERE company_id=?
            """,id,company,HASH,basis,company);
        return id;
    }

    public UUID revision(UUID parent) {
        UUID notice=UUID.randomUUID(),revision=UUID.randomUUID();
        jdbc.update("""
            INSERT INTO opportunity(id,source_system,source_record_key,first_seen_at,last_seen_at,record_status,
                opportunity_kind,unit_type,source_unit_key)
            VALUES(?,'G2B',?,now(),now(),'ACTIVE','PROCUREMENT',?,?)
            """,notice,notice.toString(),parent==null?"ANNOUNCEMENT":"APPLICATION_UNIT",parent==null?"":"1");
        jdbc.update("""
            INSERT INTO opportunity_revision(id,opportunity_id,parent_opportunity_revision_id,revision_no,notice_title,
                schema_version,structure_version,input_hash,canonical_hash,canonical_payload,input_source_refs_json,
                quality_state_json,overall_status,current_transition_seq,history_completeness,revision_status,finalized_at,input_components_json)
            VALUES(?,?,?,1,'Publication fixture','v1','notice-structure/v1',?,?,'{}','[]',
                '{"collection_status":"SUCCEEDED","extraction_status":"SUCCEEDED","normalization_status":"SUCCEEDED","review_status":"APPROVED"}',
                'READY',1,'COMPLETE','FINALIZED',now(),
                '{"schema":"v1","components":{"list_item":{"status":"EMPTY","content_sha256":null},"basis_amount":{"status":"EMPTY","content_sha256":null},
                "license_limit":{"status":"EMPTY","content_sha256":null},"participation_region":{"status":"EMPTY","content_sha256":null}}}')
            """,revision,notice,parent,revision.toString(),revision.toString());
        jdbc.update("""
            INSERT INTO processing_run(id,opportunity_revision_id,event_type,policy_version,transition_seq,idempotency_key,
                previous_quality_json,next_quality_json,actor_type,actor_ref,occurred_at,reason_code,reason_text)
            SELECT ?,id,'QUALITY_TRANSITION','notice-quality/v1',1,?,'{"initial":true}',
                jsonb_build_object('overall_status',overall_status,'quality_state_json',quality_state_json),
                'SYSTEM','fixture',now(),'FIXTURE_READY','Fixture' FROM opportunity_revision WHERE id=?
            """,UUID.randomUUID(),"fixture:"+revision,revision);
        return revision;
    }

    public UUID running(UUID profile,String basis,UUID revision) {
        UUID id=UUID.randomUUID();
        jdbc.update("""
            INSERT INTO company_opportunity_analyses(id,opportunity_revision_id,company_profile_revision_id,
                data_basis,analysis_status,request_sequence,publication_outcome,policy_version,model_version,
                prompt_version,input_hash,fixed_input_json,target_item_ids_json,application_context_json)
            VALUES(?,?,?,?,'RUNNING',1,'PENDING','v1','fixture','v1',?,'{}','[]',
                '{"schema_version":1,"application_role":"PARTICIPATING_COMPANY","application_scope":"SINGLE"}')
            """,id,revision,profile,basis,HASH);
        return id;
    }

    public UUID publish(UUID profile,String basis,UUID revision) {
        UUID id=running(profile,basis,revision);
        tx.executeWithoutResult(status -> {
            jdbc.update("""
                UPDATE company_opportunity_analyses a SET analysis_status='SUCCEEDED',analysis_version=1,
                    publication_outcome='PUBLISHED',current_validity='CURRENT',start_quality_transition_id=p.id,
                    final_quality_transition_id=p.id,quality_decision_json=?::jsonb,model_output_json='{}',
                    eligibility_summary='SATISFIED',task_fit_summary='UNDETERMINED',recommendation_group='ENRICHMENT_REQUIRED',
                    primary_reason='FIXTURE',result_summary_json=?::jsonb,decision_basis_at=now(),completed_at=now(),finalized_at=now()
                FROM processing_run p JOIN opportunity_revision r ON r.id=p.opportunity_revision_id
                WHERE a.id=? AND p.opportunity_revision_id=a.opportunity_revision_id
                    AND p.event_type='QUALITY_TRANSITION' AND p.transition_seq=r.current_transition_seq
                """,DECISION,SUMMARY,id);
            jdbc.update("""
                INSERT INTO recommendation_changes(id,new_analysis_id,change_type,change_reason,changed_at,
                    publication_event_key,company_id,opportunity_id,data_basis)
                SELECT ?,a.id,'INITIAL','fixture',now(),?,p.company_id,r.opportunity_id,a.data_basis
                FROM company_opportunity_analyses a JOIN company_profile_revisions p ON p.id=a.company_profile_revision_id
                    JOIN opportunity_revision r ON r.id=a.opportunity_revision_id WHERE a.id=?
                """,UUID.randomUUID(),"fixture:"+id,id);
            jdbc.update("""
                INSERT INTO current_recommendations(id,company_id,opportunity_id,data_basis,analysis_id,publication_status,
                    published_at,published_request_sequence,published_quality_transition_seq)
                SELECT ?,p.company_id,r.opportunity_id,a.data_basis,a.id,'VISIBLE',now(),a.request_sequence,r.current_transition_seq
                FROM company_opportunity_analyses a JOIN company_profile_revisions p ON p.id=a.company_profile_revision_id
                    JOIN opportunity_revision r ON r.id=a.opportunity_revision_id WHERE a.id=?
                """,UUID.randomUUID(),id);
        });
        return id;
    }

    public UUID message(UUID user,UUID analysis) {
        UUID conversation=UUID.randomUUID(),message=UUID.randomUUID();
        jdbc.update("""
            INSERT INTO ai_conversations(id,company_id,opportunity_id,owner_user_id,conversation_status,started_at,conversation_type)
            SELECT ?,p.company_id,r.opportunity_id,?,'CLOSED',now(),'NOTICE'
            FROM company_opportunity_analyses a JOIN company_profile_revisions p ON p.id=a.company_profile_revision_id
                JOIN opportunity_revision r ON r.id=a.opportunity_revision_id WHERE a.id=?
            """,conversation,user,analysis);
        jdbc.update("""
            INSERT INTO ai_messages(id,ai_conversation_id,opportunity_revision_id,company_profile_revision_id,analysis_id,
                message_sequence,message_role,message_type,body_text,generation_status)
            SELECT ?,?,opportunity_revision_id,company_profile_revision_id,id,1,'ASSISTANT','CHAT','fixture','COMPLETED'
            FROM company_opportunity_analyses WHERE id=?
            """,message,conversation,analysis);
        return message;
    }

    public UUID artifact(UUID analysis,UUID profile) {
        configureArtifactBudget();
        var commands=new LlmLedgerCommands(jdbc);
        var attempt=new LlmLedgerCommands.Attempt(UUID.randomUUID(),1);
        var registration=new JsonMapper().readTree("""
            {"analysisId":"%s","stage":"EXTRACTION","inputHash":"%s","inputChecksum":"%s",
             "manifestChecksum":"%s","manifestJson":{},"manifestCanonicalText":"{}",
             "sourceRefs":{"schema_version":1,"companyProfile":{"revisionId":"%s","revisionEvidenceIds":[]},
             "evidence":[],"resources":[]}}
            """.formatted(analysis,HASH,"b".repeat(64),RequestHasher.sha256("{}"),profile));
        commands.registerCall(attempt,registration);
        commands.prepareSend(commands.claim(attempt,"fixture",60),"{}".getBytes(StandardCharsets.UTF_8));
        return attempt.requestId();
    }

    private void configureArtifactBudget() {
        if(Boolean.TRUE.equals(jdbc.queryForObject("SELECT fn_be3_llm_limits('EXTRACTION') IS NOT NULL",Boolean.class))) return;
        String prefix="fixture_"+UUID.randomUUID().toString().replace("-","");
        String worker=prefix+"_worker",recovery=prefix+"_recovery",cost=prefix+"_cost";
        for(String role:java.util.List.of(worker,recovery,cost)) jdbc.execute("CREATE ROLE "+role+" LOGIN");
        jdbc.queryForList("""
            SELECT sp_configure_be3_llm_runtime_roles(?::name,?::name,?::name,
                (SELECT jsonb_object_agg(stage,jsonb_build_object('requestMaxBytes',4096,'responseMaxBytes',4096))
                 FROM unnest(ARRAY['EXTRACTION','EVIDENCE_SELECTION','CLASSIFICATION','PLAN','SCORING']) AS stages(stage)))
            """,worker,recovery,cost);
    }

    public boolean purged(UUID request) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT purged_at IS NOT NULL AND request_body_bytes IS NULL FROM analysis_llm_ledger WHERE request_id=?
            """,Boolean.class,request));
    }

    public String status(UUID analysis) {
        return jdbc.queryForObject("SELECT publication_status FROM current_recommendations WHERE analysis_id=?",String.class,analysis);
    }

    public UUID referencedAnalysis(UUID message) {
        return jdbc.queryForObject("SELECT analysis_id FROM ai_messages WHERE id=?",UUID.class,message);
    }
}
