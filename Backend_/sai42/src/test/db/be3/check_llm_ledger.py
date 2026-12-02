"""Real PostgreSQL16 contract checks. No model, S3, production DB or quality-function doubles.

Run with an explicitly named disposable postgres:16 container, e.g.
 python check_llm_ledger.py --container <name> --shared-ref origin/backend --phase1-ref ec
The script creates a new isolated database and leaves it for inspection in that container.
"""
import argparse, base64, concurrent.futures, hashlib, json, subprocess, uuid
from datetime import datetime, timezone
from pathlib import Path

ROOT = next(p for p in Path(__file__).resolve().parents if (p / '.git').exists())
DBSQL = ROOT / 'Backend_/sai42/src/main/resources/db/migration'
ap = argparse.ArgumentParser()
ap.add_argument('--container', required=True)
ap.add_argument('--shared-ref', default='origin/backend')
ap.add_argument('--phase1-ref', default='ec')
ap.add_argument('--report', type=Path)
args = ap.parse_args()
database = 'llm_' + uuid.uuid4().hex[:12]
def run(command, stdin=None):
    p = subprocess.run(command, input=stdin, text=True, encoding='utf-8', capture_output=True)
    if p.returncode:
        raise RuntimeError(p.stdout[-2500:] + '\n' + p.stderr[-5000:])
    return p.stdout
def git(*cmd): return run(['git', '-C', str(ROOT), *cmd])
def sql(body, db=database):
    return run(['docker','exec','-i',args.container,'psql','-X','-q','-A','-t','-U','postgres','-d',db,'-v','ON_ERROR_STOP=1'],body)
def lit(value): return "'" + str(value).replace("'", "''") + "'"
def js(value): return lit(json.dumps(value, ensure_ascii=False, separators=(',',':'))) + '::jsonb'
def sha(value): return hashlib.sha256(value.encode()).hexdigest()
def uid(): return str(uuid.uuid4())
def migrations(ref):
    names=git('ls-tree','-r','--name-only',ref,'Backend_/sai42/src/main/resources/db/migration').splitlines()
    return {Path(p).name:git('show',ref+':'+p) for p in names if p.endswith('.sql')}

print('Shared:',git('rev-parse',args.shared_ref).strip(),'phase1:',git('rev-parse',args.phase1_ref).strip(),flush=True)
sql('CREATE DATABASE '+database, 'postgres')
shared={name: body for name, body in migrations(args.shared_ref).items()
        if '_03__' not in name or name < 'V202611052300'}
shared.update({n:b for n,b in migrations(args.phase1_ref).items() if '_03__' in n and n < 'V202611052300'})
sql('''DO $$ BEGIN IF NOT EXISTS(SELECT FROM pg_roles WHERE rolname='sai42_app') THEN CREATE ROLE sai42_app LOGIN; END IF;
 IF NOT EXISTS(SELECT FROM pg_roles WHERE rolname='sai42_migrator') THEN CREATE ROLE sai42_migrator; END IF; END $$;''')
sql('\n'.join(b.replace('${flyway:defaultSchema}','public') for n,b in sorted(shared.items())))
sql('GRANT SELECT,INSERT,UPDATE,DELETE ON companies,opportunity TO sai42_app;')
legacy_event=uid(); legacy_target=uid()
sql(f"INSERT INTO analysis_invalidations(id,reason,target_type,target_id,requested_by_module,occurred_at) VALUES('{legacy_event}','NOTICE_CANCELLED','NOTICE','{legacy_target}','BE2',now())")
# Exercise installation against broad default ACLs, the C02 production hazard.
sql('ALTER DEFAULT PRIVILEGES GRANT ALL ON TABLES TO sai42_app; ALTER DEFAULT PRIVILEGES GRANT EXECUTE ON FUNCTIONS TO sai42_app;')
for name in ['V202611052300_03__expand_be3_invalidation_targets.sql','V202611052301_03__create_be3_llm_ledger.sql','V202611052302_03__create_be3_llm_runtime_role_configuration.sql',
             'V202611071101_03__invalidate_be3_abandoned_company.sql']:
    sql('BEGIN;\n'+(DBSQL/name).read_text(encoding='utf-8-sig').replace('${flyway:defaultSchema}','public')+'\nCOMMIT;')

company, other, profile, notice, revision, analysis, user, item, supplement, evidence, link = [uid() for _ in range(11)]
manifest={'schema_version':1,'rubricVersion':'rubric-v1','rubricChecksum':'c'*64,'promptChecksum':'d'*64,
          'requestOptions':{'temperature':0,'response_format':'json_object'}}
mt=json.dumps(manifest,separators=(',',':')); mh=sha(mt); ih='a'*64
quality={'collection_status':'SUCCEEDED','extraction_status':'SUCCEEDED','normalization_status':'SUCCEEDED','review_status':'APPROVED'}
components={'schema':'v1','components':{k:{'status':'COLLECTED','content_sha256':'f'*64} for k in ['list_item','basis_amount','license_limit','participation_region']}}
refs={'schema_version':1,'companyProfile':{'revisionId':profile,'revisionEvidenceIds':[link]},
      'evidence':[{'domain':'COMPANY','evidenceId':link,'fragmentId':'/value','textSha256':'e'*64}], 'resources':[]}
worker='llmw_'+database; recovery='llmr_'+database; approver='llmc_'+database
budget={s:{'requestMaxBytes':4096,'responseMaxBytes':4096} for s in ['EXTRACTION','EVIDENCE_SELECTION','CLASSIFICATION','PLAN','SCORING']}
fixture=f"""
INSERT INTO companies(id,business_registration_no,company_status) VALUES('{company}','1234567890','ACTIVE'),('{other}','2345678901','ACTIVE');
INSERT INTO users(id,email_normalized,email_domain,display_name,password_hash,service_role,account_status,email_verified_at)
 VALUES('{user}','synthetic@example.test','example.test','Synthetic','not-a-password','USER','ACTIVE',now());
INSERT INTO opportunity(id,source_system,source_record_key,first_seen_at,last_seen_at,record_status,opportunity_kind,unit_type,source_unit_key)
 VALUES('{notice}','G2B','synthetic',now(),now(),'ACTIVE','PROCUREMENT','APPLICATION_UNIT','unit');
INSERT INTO opportunity_revision(id,opportunity_id,revision_no,notice_title,schema_version,structure_version,input_hash,canonical_hash,
 canonical_payload,input_source_refs_json,quality_state_json,overall_status,current_transition_seq,history_completeness,revision_status,finalized_at,input_components_json)
 VALUES('{revision}','{notice}',1,'Synthetic notice','v1','notice-structure/v1','opaque-be2-input','opaque-be2-canonical',
 '{{}}','[]',{js(quality)},'READY',1,'COMPLETE','FINALIZED',now(),{js(components)});
INSERT INTO company_profile_revisions(id,company_id,revision_no,schema_version,profile_status,profile_hash,features_json,frozen_inputs_json,
 generation_policy_version,basis_at,finalized_at,change_reason,data_basis)
 VALUES('{profile}','{company}',1,'v1','FINALIZED','{'f'*64}','{{"schema_version":1,"collection_state":{{}}}}','{{}}','profile/v1',now(),now(),'TEST','COMPANY_SHARED');
INSERT INTO user_supplements(id,company_id,author_user_id,field_code,value_json,scope_json,supplement_type,verification_status,submitted_at,item_id,item_version,item_status)
 VALUES('{supplement}','{company}','{user}','annualRevenue','100','{{}}','DIRECT_INPUT','UNVERIFIED',now(),'{item}',1,'ACTIVE');
INSERT INTO company_evidence(id,company_id,user_supplement_id,evidence_type,title,structured_value_json,verification_status,content_hash,availability_status)
 VALUES('{evidence}','{company}','{supplement}','FINANCIAL','Synthetic','{{}}','UNVERIFIED','{'e'*64}','AVAILABLE');
INSERT INTO company_profile_revision_evidence(id,company_profile_revision_id,company_evidence_id,evidence_role,included_reason,evidence_hash)
 VALUES('{link}','{profile}','{evidence}','GENERAL','TEST','{'e'*64}');
INSERT INTO company_opportunity_analyses(id,opportunity_revision_id,company_profile_revision_id,data_basis,analysis_status,request_sequence,
 publication_outcome,policy_version,model_version,prompt_version,input_hash,fixed_input_json,target_item_ids_json,application_context_json)
 VALUES('{analysis}','{revision}','{profile}','COMPANY_SHARED','RUNNING',1,'PENDING','v1','synthetic','v1','{ih}','{{}}','[]',
 '{{"schema_version":1,"application_role":"PARTICIPATING_COMPANY","application_scope":"SINGLE"}}');
CREATE ROLE {worker} LOGIN; CREATE ROLE {recovery} LOGIN; CREATE ROLE {approver} LOGIN;
"""
sql(fixture)

checks=[]
def check(name, expression):
    sql('DO $$ BEGIN IF ('+expression+') IS DISTINCT FROM true THEN RAISE EXCEPTION '+lit(name)+'; END IF; END $$;')
    checks.append(name)
def reject(name, command, state='23514'):
    sql('DO $test$ BEGIN BEGIN '+command+'; EXCEPTION WHEN SQLSTATE '+lit(state)+" THEN RETURN; END; RAISE EXCEPTION 'Expected rejection: %', "+lit(name)+"; END $test$;")
    checks.append(name)
def call(req, transition, payload, attempt=1):
    return f"public.sp_be3_llm_record_call('{req}',{attempt},{lit(transition)},{js(payload)})"
def registered(req, stage='CLASSIFICATION', plan=None):
    p={'analysisId':analysis,'stage':stage,'inputHash':ih,'inputChecksum':'1'*64,'manifestChecksum':mh,
       'manifestJson':manifest,'manifestCanonicalText':mt,'sourceRefs':refs}
    if plan:p['planRowId']=plan
    return p
def claim(req,attempt=1):
    token=uid()
    sql('SELECT '+call(req,'CLAIM',{'claimOwner':'synthetic-worker','claimToken':token,'leaseSeconds':300},attempt))
    fence=int(sql(f"SELECT fencing_seq FROM analysis_llm_ledger WHERE request_id='{req}' AND attempt_no={attempt}").strip())
    return {'claimToken':token,'fencingSeq':fence}
def send(req, ownership):
    body='{"model":"synthetic","input":"private synthetic company text"}'
    sql('SELECT '+call(req,'PREPARE_SEND',ownership|{'requestBodyBase64':base64.b64encode(body.encode()).decode(),'requestSha256':sha(body)}))

check('inactive ledger DML/SELECT revoked',"NOT has_table_privilege('sai42_app','analysis_llm_ledger','SELECT,INSERT,UPDATE,DELETE')")
check('existing BE1/BE2 DML preserved',"has_table_privilege('sai42_app','companies','SELECT,INSERT,UPDATE,DELETE') AND has_table_privilege('sai42_app','opportunity','SELECT,INSERT,UPDATE,DELETE')")
check('existing UUID invalidation survives text upgrade',f"(SELECT target_id={lit(legacy_target)} FROM analysis_invalidations WHERE id='{legacy_event}')")
check('inactive function default ACL revoked',"NOT has_function_privilege('sai42_app','sp_be3_llm_record_call(uuid,integer,text,jsonb)','EXECUTE')")
check('inactive text invalidation default ACL revoked',"NOT has_function_privilege('sai42_app','sp_invalidate_analyses(uuid,text,text,text,uuid,text,timestamptz,text)','EXECUTE')")
check('inactive source helper default ACL revoked',"NOT has_function_privilege('sai42_app','fn_be3_evidence_matches_invalidation(uuid,uuid,text,text)','EXECUTE')")
sql(f"SELECT sp_configure_be3_llm_runtime_roles('{worker}','{recovery}','{approver}',{js(budget)})")
check('worker private payload columns denied',f"NOT has_column_privilege('{worker}','analysis_llm_ledger','request_body','SELECT')")
check('worker metadata readable',f"has_column_privilege('{worker}','analysis_llm_ledger','transport_status','SELECT')")
check('worker cannot purge',f"NOT has_function_privilege('{worker}','sp_be3_llm_purge(uuid,text,uuid,text,text,timestamptz)','EXECUTE')")
sql(f"SELECT sp_check_be3_llm_runtime_role('{worker}')")
check('private installer default ACL revoked',"NOT has_function_privilege('sai42_app','sp_configure_be3_llm_runtime_roles(name,name,name,jsonb)','EXECUTE')")
vectors=json.loads((Path(__file__).parent/'java_plan_hash_vectors.json').read_text(encoding='utf-8-sig'))
for vector in vectors['vectors']:
    check('Java canonical vector '+vector['name'],
          f"fn_be3_llm_sha(convert_to({lit(vector['plan_canonical_text'])},'UTF8'))={lit(vector['plan_hash'])}")
    check('null/omitted Java hash differ '+vector['name'],
          f"fn_be3_llm_sha(convert_to({lit(vector['key_omitted_text'])},'UTF8'))<> {lit(vector['plan_hash'])}")

request=uid(); payload=registered(request)
sql('SELECT '+call(request,'REGISTER',payload))
check('REGISTER identical request reuses row',f"{call(request,'REGISTER',payload)}=(SELECT id FROM analysis_llm_ledger WHERE request_id='{request}')")
reject('request identity mismatch','PERFORM '+call(request,'REGISTER',payload|{'inputChecksum':'2'*64}))
reject('idempotent REGISTER still rejects altered manifest body','PERFORM '+call(request,'REGISTER',payload|{'manifestJson':{}}))
reject('JSON null command rejected','PERFORM '+call(request,'CLAIM',{'claimOwner':None,'claimToken':uid(),'leaseSeconds':10}),'22023')
reject('foreign company profile refs rejected','PERFORM '+call(uid(),'REGISTER',registered(request)|{'sourceRefs':refs|{'companyProfile':{'revisionId':uid(),'revisionEvidenceIds':[]}}}))
own=claim(request); send(request,own)
reject('UNKNOWN not automatically replayed','PERFORM '+call(request,'REGISTER',payload,2),'42501')
sql(f"UPDATE analysis_llm_ledger SET lease_expires_at=now()-interval '1 second' WHERE request_id='{request}'")
sql('SELECT '+call(request,'MARK_UNKNOWN',{}))
check('expired dispatch becomes UNKNOWN',f"(SELECT transport_status='UNKNOWN' FROM analysis_llm_ledger WHERE request_id='{request}')")
reject('UNKNOWN replay blocked','PERFORM '+call(request,'REGISTER',payload,2),'42501')
sql(f'SET SESSION AUTHORIZATION {worker};') # permission exercised below in a single session
try:
    sql(f'SET SESSION AUTHORIZATION {worker}; SELECT '+call(request,'APPROVE_REPLAY',{'approvalReason':'TEST_APPROVED','budgetApprovalId':'synthetic-budget'}))
    raise AssertionError('worker approved paid replay')
except RuntimeError as e:
    if 'permission denied' not in str(e): raise
checks.append('worker cannot approve cost replay')
sql(f'SET SESSION AUTHORIZATION {approver}; SELECT '+call(request,'APPROVE_REPLAY',{'approvalReason':'TEST_APPROVED','budgetApprovalId':'synthetic-budget'}))
sql('SELECT '+call(request,'REGISTER',payload,2))
own2=claim(request,2)
check('fence increases across attempts',f"(SELECT fencing_seq>{own['fencingSeq']} FROM analysis_llm_ledger WHERE request_id='{request}' AND attempt_no=2)")
reject('old attempt fence rejected','PERFORM '+call(request,'RECEIVE',own|{'responseBodyBase64':'e30=','captureComplete':True,'observedBytes':2}),'42501')

request2=uid(); sql('SELECT '+call(request2,'REGISTER',registered(request2)|{'inputChecksum':'2'*64}))
o=claim(request2); send(request2,o)
raw='{"choices":[{"message":{"content":"{invalid model json"}}]}'
sql('SELECT '+call(request2,'RECEIVE',o|{'responseBodyBase64':base64.b64encode(raw.encode()).decode(),'captureComplete':True,'observedBytes':len(raw)}))
sql('SELECT '+call(request2,'VALIDATE',o|{'validationStatus':'REJECTED','modelContent':'{invalid model json','failureKind':'MODEL_JSON_INVALID'}))
check('malformed model response remains stored',f"(SELECT response_envelope={lit(raw)} AND validation_status='REJECTED' FROM analysis_llm_ledger WHERE request_id='{request2}')")
reject('received/rejected response never automatically resent','PERFORM '+call(request2,'REGISTER',registered(request2)|{'inputChecksum':'2'*64},2),'42501')

badutf=uid(); sql('SELECT '+call(badutf,'REGISTER',registered(badutf)|{'inputChecksum':'6'*64}))
bu=claim(badutf);send(badutf,bu)
sql('SELECT '+call(badutf,'RECEIVE',bu|{'responseBodyBase64':'/w==','captureComplete':True,'observedBytes':1}))
check('invalid UTF8 bytes preserved with encoding rejection',f"(SELECT response_body_bytes=decode('ff','hex') AND response_envelope IS NULL AND failure_kind='RESPONSE_ENCODING_INVALID' FROM analysis_llm_ledger WHERE request_id='{badutf}')")
partial=uid(); sql('SELECT '+call(partial,'REGISTER',registered(partial)|{'inputChecksum':'7'*64}))
po=claim(partial);send(partial,po)
sql('SELECT '+call(partial,'RECEIVE',po|{'responseBodyBase64':'ew==','captureComplete':False,'observedBytes':5000}))
check('truncated response never treated as whole response SHA',f"(SELECT response_sha256 IS NULL AND response_capture_sha256 IS NOT NULL AND validation_status='REJECTED' FROM analysis_llm_ledger WHERE request_id='{partial}')")
reject('truncated response cannot validate','PERFORM '+call(partial,'VALIDATE',po|{'validationStatus':'VALIDATED','result':{}}))
notstored=uid(); sql('SELECT '+call(notstored,'REGISTER',registered(notstored)|{'inputChecksum':'8'*64}))
no=claim(notstored);send(notstored,no)
sql('SELECT '+call(notstored,'RECEIVE_NOT_STORED',no|{'providerRequestId':'req-body-lost','observedBytes':100}))
check('received storage failure is explicit unresolved outcome',f"(SELECT transport_status='RECEIVED_NOT_STORED' AND claim_token IS NULL AND wait_reason='RECOVERY_REQUIRED' FROM analysis_llm_ledger WHERE request_id='{notstored}')")
check('provider ID survives response storage failure',f"(SELECT provider_request_id='req-body-lost' FROM analysis_llm_ledger WHERE request_id='{notstored}')")
reject('storage failure cannot automatically replay','PERFORM '+call(notstored,'REGISTER',registered(notstored)|{'inputChecksum':'8'*64},2),'42501')
oversize=uid(); sql('SELECT '+call(oversize,'REGISTER',registered(oversize)|{'inputChecksum':'9'*64}))
oo=claim(oversize)
reject('wrong exact wire hash cannot dispatch','PERFORM '+call(oversize,'PREPARE_SEND',oo|{'requestBodyBase64':'e30=','requestSha256':'0'*64}),'22023')
reject('oversized request cannot enter dispatch','PERFORM '+call(oversize,'PREPARE_SEND',oo|{'requestBodyBase64':base64.b64encode(b'x'*4097).decode(),'requestSha256':hashlib.sha256(b'x'*4097).hexdigest()}),'22023')
check('request budget failure leaves unsent claim',f"(SELECT transport_status='CLAIMED' AND request_body IS NULL FROM analysis_llm_ledger WHERE request_id='{oversize}')")

# The plan uses the real Java record shape and the exact planHash:null canonical contract.
classification=uid(); cp=registered(classification)|{'inputChecksum':'5'*64}
sql('SELECT '+call(classification,'REGISTER',cp)); co=claim(classification);send(classification,co)
sql('SELECT '+call(classification,'RECEIVE',co|{'responseBodyBase64':'e30=','captureComplete':True,'observedBytes':2}))
sql('SELECT '+call(classification,'VALIDATE',co|{'validationStatus':'VALIDATED','result':{'classificationRequestId':classification,'inputHash':ih}}))
plan={'planId':uid(),'planVersion':'plan-v1','planHash':None,'analysisId':analysis,'inputHash':ih,'classificationRequestId':classification,
      'fixedVersions':{'profileRevisionId':profile,'profileVersion':1,'profileHash':'f'*64,'noticeVersionId':revision,'noticeVersionNo':1,
                       'adoptionGeneration':None,'noticeInputHash':'opaque-be2-input','structureVersion':'notice-structure/v1','canonicalHash':'opaque-be2-canonical'},
      'manifestChecksum':mh,'rubricVersion':'rubric-v1','eligibility':{'summary':'SATISFIED','judgments':{},'reviewRequired':False},
      'officialItems':[{'criterionId':uid(),'maxScore':20,'method':'QUALITATIVE','rubricId':'rubric-v1','allowedEvidence':refs['evidence'],'evaluable':True}],
      'bonusItems':[],'deferredItems':[],'status':'READY'}
canonical=json.dumps(plan,separators=(',',':')); plan['planHash']=sha(canonical)
regplan=f"sp_be3_llm_register_plan('{analysis}',{js(plan)},{lit(canonical)},{js(manifest)},{lit(mt)})"
planrow=sql('SELECT '+regplan).strip()
check('PLAN idempotent',regplan+'='+lit(planrow)+'::uuid')
check('retained plan read includes exact canonical text',f"sp_be3_llm_read_plan('{planrow}')->>'plan_canonical_text'={lit(canonical)}")
reject('PLAN immutable',f"UPDATE analysis_llm_ledger SET plan_json='{{}}' WHERE id='{planrow}'")
reject('running analysis cannot adopt a PLAN',f"UPDATE company_opportunity_analyses SET adopted_plan_id='{planrow}' WHERE id='{analysis}'")
reject('unstructured score candidate rejected by 101',f"UPDATE company_opportunity_analyses SET model_output_json='{{}}' WHERE id='{analysis}'")
unsafe=json.loads(json.dumps(plan));unsafe['planId']=uid();unsafe['planHash']=None;unsafe['officialItems'][0]['companyName']='private value'
unsafe_text=json.dumps(unsafe,separators=(',',':'));unsafe['planHash']=sha(unsafe_text)
reject('PLAN cannot retain company text through extra fields',f"PERFORM sp_be3_llm_register_plan('{analysis}',{js(unsafe)},{lit(unsafe_text)},{js(manifest)},{lit(mt)})")
gate=json.loads(json.dumps(plan));gate['planId']=uid();gate['planHash']=None;gate['eligibility']['reviewRequired']=True
gate_text=json.dumps(gate,separators=(',',':'));gate['planHash']=sha(gate_text)
gate_req=uid()
# Register the review plan and attempt a call in the rejected subtransaction: the plan rolls back with it.
gate_payload=registered(gate_req,'SCORING',uid())|{'inputChecksum':'d'*64}
gate_register=f"sp_be3_llm_register_plan('{analysis}',{js(gate)},{lit(gate_text)},{js(manifest)},{lit(mt)})"
reject('gate review blocks additional paid scoring',f"PERFORM sp_be3_llm_record_call('{gate_req}',1,'REGISTER',jsonb_set({js(gate_payload)},'{{planRowId}}',to_jsonb({gate_register})))")
omitted=json.loads(canonical);del omitted['planHash']
reject('planHash omission differs from null','PERFORM '+regplan.replace(lit(canonical),lit(json.dumps(omitted,separators=(',',':')))))
request3=uid(); p3=registered(request3,'SCORING',planrow)|{'inputChecksum':'3'*64}
sql('SELECT '+call(request3,'REGISTER',p3)); o3=claim(request3);send(request3,o3)
score={'scoringRequestId':request3,'planHash':plan['planHash'],'officialScores':[{'itemRef':plan['officialItems'][0]['criterionId'],
       'status':'EVALUATED','score':15,'reason':'synthetic','evidence':refs['evidence']}],'bonusScores':[],'inputLimitations':[]}
envelope=json.dumps({'model':'synthetic','choices':[{'message':{'content':json.dumps(score)}}]},separators=(',',':'))
receive=o3|{'responseBodyBase64':base64.b64encode(envelope.encode()).decode(),'captureComplete':True,'observedBytes':len(envelope)}
reject('non-count provider usage cannot retain private text','PERFORM '+call(request3,'RECEIVE',receive|{'usage':{'private_text':'private company text'}}))
sql('SELECT '+call(request3,'RECEIVE',receive|{'providerRequestId':'req-synthetic','actualModel':'synthetic-model','finishReason':'stop',
    'usage':{'input_tokens':11,'output_tokens':22,'total_tokens':33}}))
bad=json.loads(json.dumps(score));bad['officialScores'][0]['score']=21
reject('score above fixed RFP maximum rejected','PERFORM '+call(request3,'VALIDATE',o3|{'validationStatus':'VALIDATED','result':bad}))
sql('SELECT '+call(request3,'VALIDATE',o3|{'validationStatus':'VALIDATED','result':score,'modelContent':json.dumps(score)}))
check('scoring accepted',f"(SELECT validation_status='VALIDATED' FROM analysis_llm_ledger WHERE request_id='{request3}')")
check('API response does not itself finalize 101',f"(SELECT analysis_status='RUNNING' AND adopted_plan_id IS NULL FROM company_opportunity_analyses WHERE id='{analysis}')")

split_draft = (Path(__file__).parent / 'check_split_manifest_contract.sql').read_text(encoding='utf-8')
sql(split_draft + f"""
    DO $legacy$ BEGIN
        IF (SELECT count(*) FROM analysis_llm_ledger
            WHERE id='{planrow}' OR request_id IN ('{classification}', '{request3}')) <> 3
            OR NOT EXISTS (SELECT FROM analysis_llm_ledger WHERE request_id='{request3}' AND plan_row_id='{planrow}')
        THEN RAISE EXCEPTION 'Legacy CALL/PLAN fixture is incomplete'; END IF;
    END $legacy$;
    SELECT pg_temp.require_manifest_binding('LEGACY', a.execution_manifest_checksum, NULL, NULL,
        COALESCE(l.stage, 'PLAN'), l.manifest_checksum, l.manifest_canonical_text, l.manifest_json)
    FROM analysis_llm_ledger l JOIN company_opportunity_analyses a ON a.id=l.analysis_id
    WHERE l.id='{planrow}' OR l.request_id IN ('{classification}', '{request3}');
    SELECT pg_temp.require_downstream_link(a.execution_manifest_checksum, p.manifest_checksum,
        a.execution_manifest_checksum, c.manifest_checksum, p.plan_json->>'manifestChecksum')
    FROM analysis_llm_ledger p JOIN analysis_llm_ledger c ON c.plan_row_id=p.id
    JOIN company_opportunity_analyses a ON a.id=p.analysis_id
    WHERE p.id='{planrow}' AND c.request_id='{request3}';
    DO $links$
    DECLARE
        p analysis_llm_ledger%ROWTYPE;
        classifier analysis_llm_ledger%ROWTYPE;
        scorer analysis_llm_ledger%ROWTYPE;
        output jsonb;
        root_digest text := '{mh}';
        downstream_digest text := '{sha("approved downstream fixture")}';
    BEGIN
        SELECT * INTO STRICT p FROM analysis_llm_ledger WHERE id='{planrow}';
        SELECT * INTO STRICT classifier FROM analysis_llm_ledger WHERE request_id='{classification}';
        SELECT * INTO STRICT scorer FROM analysis_llm_ledger WHERE request_id='{request3}';
        output := (scorer.validated_result_json - ARRAY['scoringRequestId','planHash']) ||
            jsonb_build_object('schema_version',1,'result_kind','LLM_ASSESSMENT','planRowId',p.id,
                'planId',p.plan_id,'planHash',p.plan_hash,'manifestChecksum',root_digest,'scoringCallId',scorer.id);

        -- Existing stored rows pass without rewriting their manifest or result.
        PERFORM pg_temp.require_plan_reuse('{analysis}','{ih}',root_digest,root_digest,root_digest,p,classifier);
        PERFORM pg_temp.require_adopted_scoring('{analysis}','{ih}',root_digest,root_digest,root_digest,p,scorer,output);

        -- Exercise the proposed links with copies. No persisted row is changed.
        p.manifest_checksum := downstream_digest;
        p.plan_json := jsonb_set(p.plan_json,'{{manifestChecksum}}',to_jsonb(downstream_digest));
        classifier.manifest_checksum := downstream_digest;
        scorer.manifest_checksum := downstream_digest;
        output := jsonb_set(output,'{{manifestChecksum}}',to_jsonb(downstream_digest));
        PERFORM pg_temp.require_plan_reuse('{analysis}','{ih}',root_digest,root_digest,root_digest,p,classifier);
        PERFORM pg_temp.require_adopted_scoring('{analysis}','{ih}',root_digest,root_digest,root_digest,p,scorer,output);

        BEGIN
            PERFORM pg_temp.require_plan_reuse('{analysis}','changed',root_digest,root_digest,root_digest,p,classifier);
            RAISE EXCEPTION 'Expected changed classification input to be rejected';
        EXCEPTION WHEN check_violation THEN
            IF SQLERRM <> 'CLASSIFICATION_PLAN_LINK_MISMATCH' THEN RAISE; END IF;
        END;
        BEGIN
            PERFORM pg_temp.require_plan_reuse('{analysis}','{ih}',root_digest,root_digest,repeat('0',64),p,classifier);
            RAISE EXCEPTION 'Expected an unrelated classifier root to be rejected';
        EXCEPTION WHEN check_violation THEN
            IF SQLERRM <> 'DOWNSTREAM_LINK_MISMATCH' THEN RAISE; END IF;
        END;
        BEGIN
            scorer.plan_row_id := gen_random_uuid();
            PERFORM pg_temp.require_adopted_scoring('{analysis}','{ih}',root_digest,root_digest,root_digest,p,scorer,output);
            RAISE EXCEPTION 'Expected another scoring plan to be rejected';
        EXCEPTION WHEN check_violation THEN
            IF SQLERRM <> 'ADOPTED_SCORING_LINK_MISMATCH' THEN RAISE; END IF;
        END;
        BEGIN
            scorer.plan_row_id := p.id;
            scorer.access_blocked_at := now();
            PERFORM pg_temp.require_adopted_scoring('{analysis}','{ih}',root_digest,root_digest,root_digest,p,scorer,output);
            RAISE EXCEPTION 'Expected blocked scoring source to be rejected';
        EXCEPTION WHEN check_violation THEN
            IF SQLERRM <> 'ADOPTED_SCORING_LINK_MISMATCH' THEN RAISE; END IF;
        END;
    END $links$;""")
checks.append('split manifest draft preserves legacy CALL/PLAN digests written by actual ledger commands')
checks.append('split manifest draft accepts a separate downstream digest and rejects root, config, byte and result drift')
checks.append('split manifest draft checks classification plan reuse and scoring adoption links against legacy and split fixtures')

invalidation=uid(); command=f"sp_invalidate_analyses('{invalidation}','COMPANY_PROFILE_ITEM_DELETED','COMPANY_PROFILE_ITEM','{item}'::text,'{company}','BE1', '2026-11-05T01:00:00Z',NULL)"
sql('BEGIN; SELECT '+command+'; ROLLBACK;')
check('deletion transaction rollback restores CALL',f"(SELECT purged_at IS NULL AND request_body IS NOT NULL FROM analysis_llm_ledger WHERE request_id='{request3}')")
check('deletion rollback removes 137 event',f"NOT EXISTS(SELECT FROM analysis_invalidations WHERE id='{invalidation}')")
check('CALL-only affected analysis not counted as published',command+'=0')
check('CALL payload purged with original invalidation',f"NOT EXISTS(SELECT FROM analysis_llm_ledger WHERE kind='CALL' AND (access_blocked_at IS NULL OR purged_at IS NULL OR request_body IS NOT NULL OR response_envelope IS NOT NULL OR validated_result_json IS NOT NULL))")
check('PLAN metadata remains immutable and retained',f"EXISTS(SELECT FROM analysis_llm_ledger WHERE id='{planrow}' AND kind='PLAN')")
reject('late response cannot refill purged call','PERFORM '+call(request3,'RECEIVE',o3|{'responseBodyBase64':'e30=','captureComplete':True,'observedBytes':2}),'42501')
check('same committed invalidation reuses count',command+'=0')
reject('same invalidation ID different occurredAt rejected','PERFORM '+command.replace('01:00:00Z','02:00:00Z'))
reject('private artifact read denied after purge',f"PERFORM sp_be3_llm_read_call((SELECT id FROM analysis_llm_ledger WHERE request_id='{request3}'))",'42501')
reject('purged classification prevents PLAN reuse','PERFORM '+regplan)
reject('retained PLAN getter blocks deleted-input reuse',f"PERFORM sp_be3_llm_read_plan('{planrow}')",'42501')
sql(f"INSERT INTO user_supplements(id,company_id,author_user_id,field_code,value_json,scope_json,supplement_type,verification_status,submitted_at,item_id,item_version,item_status) VALUES('{uid()}','{company}','{user}','annualRevenue','100','{{}}','DIRECT_INPUT','UNVERIFIED',now(),'{item}',2,'DELETED')")
check('old 056 reference blocked by latest stable-item deletion',f"NOT fn_be3_llm_sources_usable('{analysis}',{js(refs)})")
sql(f"GRANT SELECT ON analysis_llm_ledger TO {worker}")
reject('common grants regression detected',f"PERFORM sp_check_be3_llm_runtime_role('{worker}')",'42501')
sql(f"REVOKE SELECT ON analysis_llm_ledger FROM {worker}")

# Two real database sessions compete for the same request. Exactly one claim succeeds.
request4=uid(); p4=registered(request4)|{'inputChecksum':'4'*64,'sourceRefs':refs|{'companyProfile':{'revisionId':profile,'revisionEvidenceIds':[]},'evidence':[]}}
sql('SELECT '+call(request4,'REGISTER',p4))
def contender(_):
    try:
        sql('BEGIN; SELECT '+call(request4,'CLAIM',{'claimOwner':'racer','claimToken':uid(),'leaseSeconds':300})+'; SELECT pg_sleep(0.2); COMMIT;')
        return True
    except RuntimeError as e:
        if 'already claimed' not in str(e) and 'cannot replay' not in str(e):raise
        return False
with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
    outcomes=list(pool.map(contender,range(2)))
assert sum(outcomes)==1,outcomes
checks.append('two sessions cannot both claim one request')

# Automatic collection exclusion is company-wide and protects both data bases, including CALL-only work.
record, public_profile, public_analysis = uid(),uid(),uid()
sql(f"""INSERT INTO company_projects(id,company_id,project_name,amount_scope,verification_status,completion_status,project_hash,project_kind)
 VALUES('{record}','{company}','Synthetic RND','UNKNOWN','UNVERIFIED','UNKNOWN','synthetic','RND');
 INSERT INTO company_profile_revisions(id,company_id,revision_no,schema_version,profile_status,profile_hash,features_json,frozen_inputs_json,
 generation_policy_version,basis_at,finalized_at,change_reason,data_basis)
 SELECT '{public_profile}',company_id,2,schema_version,profile_status,profile_hash,features_json,frozen_inputs_json,generation_policy_version,basis_at,finalized_at,change_reason,'PUBLIC_ONLY'
 FROM company_profile_revisions WHERE id='{profile}';
 INSERT INTO company_opportunity_analyses(id,opportunity_revision_id,company_profile_revision_id,data_basis,analysis_status,request_sequence,
 publication_outcome,policy_version,model_version,prompt_version,input_hash,fixed_input_json,target_item_ids_json,application_context_json)
 SELECT '{public_analysis}',opportunity_revision_id,'{public_profile}','PUBLIC_ONLY','RUNNING',1,'PENDING',policy_version,model_version,prompt_version,input_hash,fixed_input_json,target_item_ids_json,application_context_json
 FROM company_opportunity_analyses WHERE id='{analysis}';""")
auto_requests=[]
for aid,pid in [(analysis,profile),(public_analysis,public_profile)]:
    req=uid(); auto_requests.append(req)
    auto_refs={'schema_version':1,'companyProfile':{'revisionId':pid,'revisionEvidenceIds':[], 'performanceRecordIds':[record]},'evidence':[],'resources':[]}
    sql('SELECT '+call(req,'REGISTER',registered(req)|{'analysisId':aid,'inputChecksum':'b'*64,'sourceRefs':auto_refs}))
auto_event=uid()
check('automatic exclusion returns only published analysis count',f"sp_invalidate_analyses('{auto_event}','COMPANY_PROFILE_ITEM_DELETED','COMPANY_COLLECTED_ITEM','PERFORMANCE_RECORD:{record}'::text,'{company}','BE1','2026-11-05T02:00:00Z',NULL)=0")
check('automatic exclusion purges both basis CALLs',f"(SELECT count(*)=2 FROM analysis_llm_ledger WHERE request_id IN ('{auto_requests[0]}','{auto_requests[1]}') AND purged_at IS NOT NULL)")
check('unrelated CALL remains accessible',f"(SELECT access_blocked_at IS NULL FROM analysis_llm_ledger WHERE request_id='{request4}')")
private_request, public_request, abandoned_event = uid(), uid(), uid()
for aid, pid, req in [(analysis, profile, private_request), (public_analysis, public_profile, public_request)]:
    clean_refs = {'schema_version':1,'companyProfile':{'revisionId':pid,'revisionEvidenceIds':[]},'evidence':[],'resources':[]}
    sql('SELECT '+call(req,'REGISTER',registered(req)|{'analysisId':aid,'inputChecksum':'e'*64,'sourceRefs':clean_refs}))
queued_job, queued_item = uid(), uid()
sql(f"""INSERT INTO analysis_jobs(id,company_id,data_basis,trigger_type,application_context_json,rules_version,requested_at,
 application_context_hash,affected_notice_count)
 SELECT '{queued_job}','{company}','COMPANY_SHARED','ON_DEMAND_REQUESTED',application_context_json,'v1',now(),
 fn_be3_application_context_hash(application_context_json),1 FROM company_opportunity_analyses WHERE id='{analysis}';
 INSERT INTO analysis_job_items(id,analysis_job_id,company_id,opportunity_id,data_basis,target_profile_version,request_sequence)
 VALUES('{queued_item}','{queued_job}','{company}','{notice}','COMPANY_SHARED',1,2);""")
abandon = f"sp_invalidate_analyses('{abandoned_event}','COMPANY_ABANDONED','COMPANY','{company}'::text,'{company}','BE1','2026-11-06T03:00:00Z','COMPANY_SHARED')"
sql(f'BEGIN; SELECT {abandon}; ROLLBACK;')
check('company cleanup rollback restores access',f"(SELECT purged_at IS NULL FROM analysis_llm_ledger WHERE request_id='{private_request}')")
check('company cleanup rollback restores queued work',f"(SELECT item_status='QUEUED' FROM analysis_job_items WHERE id='{queued_item}')")
check('company cleanup succeeds without published analyses',f"{abandon}=0")
check('company cleanup purges shared CALL and preserves public CALL',f"""(SELECT count(*)=2 FROM analysis_llm_ledger
    WHERE (request_id='{private_request}' AND access_blocked_at IS NOT NULL AND purged_at IS NOT NULL)
       OR (request_id='{public_request}' AND access_blocked_at IS NULL AND purged_at IS NULL))""")
check('company cleanup records shared profile cutoff',f"(SELECT abandoned_profile_revision_no=1 FROM analysis_invalidations WHERE id='{abandoned_event}')")
check('company cleanup cancels queued work',f"""(SELECT i.item_status='CANCELLED' AND j.job_status='CANCELLED'
    FROM analysis_job_items i JOIN analysis_jobs j ON j.id=i.analysis_job_id WHERE i.id='{queued_item}')""")
check('company cleanup retry reuses the original event',f"{abandon}=0")
new_profile, new_analysis = uid(), uid()
sql(f"""INSERT INTO company_profile_revisions(id,company_id,revision_no,schema_version,profile_status,profile_hash,features_json,frozen_inputs_json,
 generation_policy_version,basis_at,finalized_at,change_reason,data_basis)
 SELECT '{new_profile}',company_id,3,schema_version,profile_status,'{'a'*64}',features_json,frozen_inputs_json,generation_policy_version,
 now(),now(),'COMPANY_ABANDONED','COMPANY_SHARED' FROM company_profile_revisions WHERE id='{profile}';
 INSERT INTO company_opportunity_analyses(id,opportunity_revision_id,company_profile_revision_id,data_basis,analysis_status,request_sequence,
 publication_outcome,policy_version,model_version,prompt_version,input_hash,fixed_input_json,target_item_ids_json,application_context_json)
 SELECT '{new_analysis}',opportunity_revision_id,'{new_profile}','COMPANY_SHARED','RUNNING',3,'PENDING',policy_version,model_version,
 prompt_version,input_hash,fixed_input_json,target_item_ids_json,application_context_json FROM company_opportunity_analyses WHERE id='{analysis}';""")
def empty_refs(revision_id):
    return js({'schema_version':1,'companyProfile':{'revisionId':revision_id,'revisionEvidenceIds':[]},'evidence':[],'resources':[]})
check('abandoned shared profile cannot be reused even without evidence',f"NOT fn_be3_llm_sources_usable('{analysis}',{empty_refs(profile)})")
check('newly finalized shared profile is past the abandonment cutoff',f"fn_be3_llm_sources_usable('{new_analysis}',{empty_refs(new_profile)})")

# Compatibility fixture only: do not add a production zero-target transition.
empty_job = uid()
sql(f"""INSERT INTO analysis_jobs(id,company_id,data_basis,trigger_type,application_context_json,rules_version,requested_at,
 application_context_hash,affected_notice_count,completed_notice_count,job_status,completed_at)
 SELECT '{empty_job}','{company}','COMPANY_SHARED','ON_DEMAND_REQUESTED',application_context_json,'v1',now(),
 fn_be3_application_context_hash(application_context_json),0,0,'SUCCEEDED',now()
 FROM company_opportunity_analyses WHERE id='{analysis}';""")
for table, producer in [('company_outbox_events','BE1'), ('notice_outbox_events','BE2')]:
    for disposition in ['CREATED','DUPLICATE']:
        event = uid()
        sql(f"""INSERT INTO {table}(id,producer,event_type,aggregate_type,aggregate_id,company_id,opportunity_id,data_basis,
            trigger_type,payload_json,occurred_at,delivery_status,delivered_at,analysis_job_id,disposition)
            VALUES('{event}','{producer}','analysis.contract.v1','COMPANY','{company}','{company}','{notice}','COMPANY_SHARED',
            'ON_DEMAND_REQUESTED','{{}}',now(),'DELIVERED',now(),'{empty_job}','{disposition}');""")
        check(f'{producer} accepts {disposition} with existing zero-target job',
            f"""(SELECT j.affected_notice_count=0 AND e.analysis_job_id='{empty_job}' AND e.disposition='{disposition}'
                FROM {table} e JOIN analysis_jobs j ON j.id=e.analysis_job_id WHERE e.id='{event}')""")
        reject(f'{producer} rejects {disposition} without job id',
            f"UPDATE {table} SET analysis_job_id=NULL WHERE id='{event}'", '23514')

# Seed already-published history through the real owner-side constraints. Production finalization is separate.
for name in ['V202611062300_03__add_be3_quality_transition_references.sql',
             'V202611071300_03__install_be3_integrity_triggers.sql',
             'V202611071301_03__create_be3_block_and_runtime_configuration.sql']:
    sql('BEGIN;\n'+(DBSQL/name).read_text(encoding='utf-8-sig').replace('${flyway:defaultSchema}','public')+'\nCOMMIT;')

parent, parent_rev = uid(), uid()
units = [(uid(), uid()), (uid(), uid())]
opportunities = [(parent, parent_rev)] + units
notice_no = 'fixture-' + parent
for opportunity_id, revision_id in opportunities:
    unit_type = 'ANNOUNCEMENT' if opportunity_id == parent else 'APPLICATION_UNIT'
    parent_id = 'NULL' if opportunity_id == parent else lit(parent_rev)
    unit_key = '' if opportunity_id == parent else opportunity_id
    sql(f"""INSERT INTO opportunity(id,source_system,source_record_key,first_seen_at,last_seen_at,record_status,
        opportunity_kind,unit_type,source_unit_key) VALUES('{opportunity_id}','G2B','{notice_no}',now(),now(),'ACTIVE',
        'PROCUREMENT','{unit_type}','{unit_key}');
        INSERT INTO opportunity_revision(id,opportunity_id,parent_opportunity_revision_id,revision_no,notice_title,schema_version,
          structure_version,input_hash,canonical_hash,canonical_payload,input_source_refs_json,quality_state_json,overall_status,
          current_transition_seq,history_completeness,revision_status,finalized_at,input_components_json)
        VALUES('{revision_id}','{opportunity_id}',{parent_id},1,'Publication fixture','v1','notice-structure/v1','fixture-{revision_id}',
          'fixture-canonical','{{}}','[]',{js(quality)},'READY',1,'COMPLETE','FINALIZED',now(),{js(components)});""")

ready_state = {'overall_status':'READY','quality_state_json':quality}
blocked_quality = quality | {'review_status':'REJECTED'}
blocked_state = {'overall_status':'BLOCKED','quality_state_json':blocked_quality}

def quality_transition(revision_id, seq, previous, following, reason):
    transition = uid()
    return transition, f"""INSERT INTO processing_run(id,opportunity_revision_id,event_type,policy_version,transition_seq,
       idempotency_key,previous_quality_json,next_quality_json,actor_type,actor_ref,occurred_at,reason_code,reason_text)
       VALUES('{transition}','{revision_id}','QUALITY_TRANSITION','notice-quality/v1',{seq},
       'fixture:{revision_id}:{seq}',{js(previous)},{js(following)},'SYSTEM','fixture',now(),'{reason}','Fixture');"""

initial = {}
for _, rev in opportunities:
    initial[rev], insert = quality_transition(rev, 1, {'initial':True}, ready_state, 'FIXTURE_READY')
    sql(insert)

# A public recommendation requires an active admin candidate under the actual 113 guard.
sql(f"""INSERT INTO company_members(id,user_id,company_id,company_role,connection_status)
    VALUES('{uid()}','{user}','{company}','ADMIN_CANDIDATE','AFFILIATION_IN_PROGRESS');""")
other_profile = uid()
sql(f"""INSERT INTO company_profile_revisions(id,company_id,revision_no,schema_version,profile_status,profile_hash,
    features_json,frozen_inputs_json,generation_policy_version,basis_at,finalized_at,change_reason,data_basis)
    SELECT '{other_profile}','{other}',1,schema_version,profile_status,profile_hash,features_json,frozen_inputs_json,
    generation_policy_version,now(),now(),'TEST','COMPANY_SHARED' FROM company_profile_revisions WHERE id='{new_profile}';""")
part = {'policy_version':'v1','allowed_for_analysis':True,'allowed_for_publication':True,'reason_code':None}
decision = js({'schema_version':1,'start':part,'final':part})
summary = js({'schema_version':1,'reasons':[],'company_strengths':[],'required_actions':[],'flags':{'needs_company_input':False,'needs_source_review':False},
              'sorting_basis':{'task_fit_score':None,'eligibility_confirmation_ratio':None,'effective_deadline_at':None}})

def seed_task_adoption(parent_revision):
    body_set, attachment_set, other_set = uid(), uid(), uid()
    body_task, attachment_task, nonrepresentative, other_task = uid(), uid(), uid(), uid()
    unadopted_set, unadopted_task = uid(), uid()
    selection, review, task_selection, bundle = uid(), uid(), uid(), uid()
    inputs = [('BODY', 'BODY', body_set, 'TASK', 2),
              ('ATTACHMENT:fixture', 'DOCUMENT', attachment_set, 'TASK', 1),
              ('COMPONENT:list_item', 'API_COMPONENT', other_set, 'EVALUATION', 1)]
    sql(f"""
        BEGIN;
        INSERT INTO notice_result_set(id,opportunity_revision_id,set_status,processor_kind,processor_version,
            result_schema_version,processing_identity_json)
        VALUES {','.join(f"('{rid}','{parent_revision}','OPEN','BE2_NORMALIZER','fixture','v1','{{}}')" for rid in (body_set,attachment_set,other_set,unadopted_set))};
        INSERT INTO notice_result_set_input(result_set_id,opportunity_revision_id,input_key,input_kind,
            content_fingerprint,requested_scope_json)
        VALUES {','.join(f"('{rid}','{parent_revision}','{key}','{kind}','fixture','{{}}')" for key,kind,rid,_,_ in inputs)};
        INSERT INTO notice_result_set_area(result_set_id,area,area_status,item_count)
        VALUES {','.join(f"('{rid}','{area}','SUCCEEDED',{count})" for _,_,rid,area,count in inputs)};
        INSERT INTO requirement(id,opportunity_revision_id,result_set_id,item_id,requirement_order,requirement_type,
            title,description,is_mandatory,canonical_path)
        VALUES ('{body_task}','{parent_revision}','{body_set}','task-1',1,'TASK','Fixture','Fixture',true,'/tasks/0'),
               ('{attachment_task}','{parent_revision}','{attachment_set}','task-2',1,'TASK','Fixture','Fixture',true,'/tasks/0'),
               ('{nonrepresentative}','{parent_revision}','{body_set}','merged',2,'TASK','Fixture','Fixture',true,'/tasks/1'),
               ('{other_task}','{parent_revision}','{other_set}','task-1',1,'TASK','Fixture','Fixture',true,'/tasks/0'),
               ('{unadopted_task}','{parent_revision}','{unadopted_set}','task-1',1,'TASK','Fixture','Fixture',true,'/tasks/0');
        UPDATE notice_result_set SET set_status='SEALED',content_hash=id::text,sealed_at=now()
        WHERE id IN ('{body_set}','{attachment_set}','{other_set}');
        INSERT INTO notice_input_selection(id,opportunity_revision_id,selection_no,selection_policy_version,
            required_document_count,undetermined_count,schema_version,content_hash,normalized_content)
        VALUES ('{selection}','{parent_revision}',1,'fixture',1,0,'v1','fixture','{{}}');
        INSERT INTO notice_input_selection_item(input_selection_id,input_key,input_kind,requiredness,expected_areas_json)
        VALUES {','.join(f"('{selection}','{key}','{kind}','REQUIRED',jsonb_build_array('{area}'))" for key,kind,_,area,_ in inputs)};
        INSERT INTO notice_review_snapshot(id,opportunity_revision_id,review_no,input_selection_id,
            aggregation_policy_version,eligibility_area_complete,schema_version,content_hash,normalized_content)
        VALUES ('{review}','{parent_revision}',1,'{selection}','fixture',false,'v1','fixture','{{}}');
        INSERT INTO notice_review_input_adoption(review_snapshot_id,input_selection_id,input_key,result_set_id)
        VALUES {','.join(f"('{review}','{selection}','{key}','{rid}')" for key,_,rid,_,_ in inputs)};
        INSERT INTO notice_review_area_adoption(review_snapshot_id,input_key,area,result_set_id)
        VALUES {','.join(f"('{review}','{key}','{area}','{rid}')" for key,_,rid,area,_ in inputs)};
        INSERT INTO notice_core_task_selection(id,opportunity_revision_id,selection_no,review_snapshot_id,
            task_selection_policy_version,core_task_count,unresolved_count,schema_version,content_hash,normalized_content)
        VALUES ('{task_selection}','{parent_revision}',1,'{review}','fixture',2,0,'v1','fixture','{{}}');
        INSERT INTO notice_core_task_selection_item(task_selection_id,requirement_id,result_set_id,disposition,core_task_key,
            merged_into_key,evidence_refs_json)
        VALUES ('{task_selection}','{body_task}','{body_set}','ADOPTED','core-1',NULL,'[]'),
               ('{task_selection}','{attachment_task}','{attachment_set}','ADOPTED','core-2',NULL,'[]'),
               ('{task_selection}','{nonrepresentative}','{body_set}','MERGED',NULL,'core-1','[]');
        INSERT INTO notice_adoption_bundle(id,opportunity_revision_id,review_snapshot_id,task_selection_id,
            task_readiness,schema_version,content_hash,normalized_content)
        VALUES ('{bundle}','{parent_revision}','{review}','{task_selection}','READY','v1','fixture','{{}}');
        INSERT INTO notice_adoption_pointer_history(opportunity_revision_id,pointer_seq,adoption_bundle_id,
            adopted_at,actor_type,actor_ref,reason_code)
        VALUES ('{parent_revision}',1,'{bundle}',now(),'SYSTEM','fixture','FIXTURE');
        INSERT INTO notice_adoption_pointer(opportunity_revision_id,adoption_bundle_id,pointer_seq)
        VALUES ('{parent_revision}','{bundle}',1);
        COMMIT;""")
    return bundle, body_task, attachment_task, nonrepresentative, other_task, unadopted_task

def publish(owner, profile_id, basis, opportunity_id, rev, verify_retry=False):
    analysis_id = uid()
    transition = initial[rev]
    sql(f"""INSERT INTO company_opportunity_analyses(id,opportunity_revision_id,company_profile_revision_id,data_basis,analysis_status,
        request_sequence,publication_outcome,policy_version,model_version,prompt_version,input_hash,fixed_input_json,target_item_ids_json,application_context_json)
      SELECT '{analysis_id}','{rev}','{profile_id}','{basis}','RUNNING',1,'PENDING',policy_version,model_version,prompt_version,
        input_hash,fixed_input_json,target_item_ids_json,application_context_json FROM company_opportunity_analyses WHERE id='{analysis}';""")
    saved_result = f"""UPDATE company_opportunity_analyses SET model_output_json='{{"fixture":"saved"}}'
        WHERE id='{analysis_id}';"""
    if verify_retry:
        bundle, requirement, attachment_task, nonrepresentative, other_requirement, unadopted_task = seed_task_adoption(parent_rev)
        result_id = uid()
        insert_result = f"""INSERT INTO requirement_results(id,analysis_id,requirement_id,relevance_status,reason_text,
            missing_information_json,input_refs_json,policy_version)
            VALUES('{result_id}','{analysis_id}','{requirement}','DIRECT','fixture','[]','[]','v1')"""
        reject('duplicate 103 rolls back the draft 101 result and the first 103 write',
               saved_result + insert_result + ';' + insert_result.replace(result_id, uid()), '23505')
        check('failed result save leaves no partial 101 or 103 output',
              f"""(SELECT model_output_json IS NULL FROM company_opportunity_analyses WHERE id='{analysis_id}')
                 AND NOT EXISTS(SELECT FROM requirement_results WHERE analysis_id='{analysis_id}')""")
        saved_result += insert_result + ';' + insert_result.replace(result_id, uid()).replace(requirement, attachment_task) + ';'
    sql('BEGIN;'+saved_result+'COMMIT;')
    if verify_retry:
        expected_check = f"pg_temp.check_stored_task_results('{analysis_id}','{bundle}','{bundle}','READY_DATA',NULL)"
        draft_sql = (Path(__file__).parent / 'check_finalization_expected_tasks.sql').read_text(encoding='utf-8')
        sql(draft_sql + f"""
            SELECT {expected_check};
            SELECT pg_temp.check_locked_publication_inputs('{analysis_id}','{transition}','{bundle}',1,'fixture','READY_DATA',NULL);
            DO $locked_inputs$ BEGIN
                BEGIN
                    PERFORM pg_temp.check_locked_publication_inputs('{analysis_id}',gen_random_uuid(),'{bundle}',1,
                        'fixture','READY_DATA',NULL);
                    RAISE EXCEPTION 'Expected an old quality transition to be rejected';
                EXCEPTION WHEN check_violation THEN
                    IF SQLERRM <> 'QUALITY_NOT_CURRENT' THEN RAISE; END IF;
                END;
                BEGIN
                    PERFORM pg_temp.check_locked_publication_inputs('{analysis_id}','{transition}','{bundle}',1,
                        'wrong-hash','READY_DATA',NULL);
                    RAISE EXCEPTION 'Expected another bundle hash to be rejected';
                EXCEPTION WHEN check_violation THEN
                    IF SQLERRM <> 'ADOPTION_NOT_CURRENT' THEN RAISE; END IF;
                END;
            END $locked_inputs$;
            DO $other_set$
            DECLARE wrong_task uuid;
            BEGIN
                FOREACH wrong_task IN ARRAY ARRAY['{other_requirement}','{unadopted_task}']::uuid[] LOOP
                    BEGIN
                        UPDATE requirement_results SET requirement_id=wrong_task WHERE id='{result_id}';
                        PERFORM {expected_check};
                        RAISE EXCEPTION 'Expected a result set outside TASK adoption to be rejected';
                    EXCEPTION WHEN check_violation THEN
                        IF SQLERRM <> 'RESULT_SET_MISMATCH' THEN RAISE; END IF;
                    END;
                END LOOP;
            END $other_set$;
            DO $nonrepresentative$ BEGIN
                BEGIN
                    UPDATE requirement_results SET requirement_id='{nonrepresentative}' WHERE id='{result_id}';
                    PERFORM {expected_check};
                    RAISE EXCEPTION 'Expected a merged task to be rejected';
                EXCEPTION WHEN check_violation THEN
                    IF SQLERRM <> 'TASK_SET_MISMATCH' THEN RAISE; END IF;
                END;
            END $nonrepresentative$;""")
        checks.append('103 draft accepts S3 representatives from both BODY and attachment TASK result sets')
        checks.append('103 draft rejects same-parent result sets not adopted for TASK')
        checks.append('103 draft rejects a merged nonrepresentative from a TASK-adopted result set')
        checks.append('finalization draft rereads actual quality and parent adoption under chain locks')
    finalize = f"""
      UPDATE company_opportunity_analyses SET analysis_status='SUCCEEDED',analysis_version=1,publication_outcome='PUBLISHED',
        current_validity='CURRENT',start_quality_transition_id='{transition}',final_quality_transition_id='{transition}',
        quality_decision_json={decision},eligibility_summary='SATISFIED',task_fit_summary='UNDETERMINED',
        recommendation_group='ENRICHMENT_REQUIRED',primary_reason='FIXTURE',result_summary_json={summary},decision_basis_at=now(),
        completed_at=now(),finalized_at=now() WHERE id='{analysis_id}';
      INSERT INTO recommendation_changes(id,new_analysis_id,change_type,change_reason,changed_at,publication_event_key,company_id,opportunity_id,data_basis)
        VALUES('{uid()}','{analysis_id}','INITIAL','fixture',now(),'fixture:{analysis_id}','{owner}','{opportunity_id}','{basis}');
      INSERT INTO current_recommendations(id,company_id,opportunity_id,data_basis,analysis_id,publication_status,published_at,
        published_request_sequence,published_quality_transition_seq)
        VALUES('{uid()}','{owner}','{opportunity_id}','{basis}','{analysis_id}','VISIBLE',now(),1,1);"""
    if verify_retry:
        reject('fixture publication failure after pointer write rolls back the whole transaction',
            finalize + " RAISE EXCEPTION 'synthetic late failure' USING ERRCODE='P0002'", 'P0002')
        check('failed fixture publication preserves the separately committed 101 result without pointer or history',
            f"""(SELECT analysis_status='RUNNING' AND model_output_json->>'fixture'='saved'
                 FROM company_opportunity_analyses WHERE id='{analysis_id}')
                AND (SELECT count(*)=2 FROM requirement_results WHERE analysis_id='{analysis_id}')
                AND NOT EXISTS(SELECT FROM current_recommendations WHERE analysis_id='{analysis_id}')
                AND NOT EXISTS(SELECT FROM recommendation_changes WHERE new_analysis_id='{analysis_id}')""")
    sql('BEGIN;'+finalize+'COMMIT;')
    if verify_retry:
        check('fixture finalization retry publishes the saved result and one history row',
            f"""(SELECT analysis_status='SUCCEEDED' AND model_output_json->>'fixture'='saved'
                 FROM company_opportunity_analyses WHERE id='{analysis_id}')
                AND (SELECT count(*)=1 FROM current_recommendations WHERE analysis_id='{analysis_id}')
                AND (SELECT count(*)=1 FROM recommendation_changes WHERE new_analysis_id='{analysis_id}')""")
    return analysis_id

published_call = uid()
payload = registered(published_call) | {'analysisId':new_analysis,
    'sourceRefs':{'schema_version':1,'companyProfile':{'revisionId':new_profile,'revisionEvidenceIds':[]},'evidence':[],'resources':[]}}
sql('SELECT '+call(published_call,'REGISTER',payload))
send(published_call,claim(published_call))
shared_ids = [publish(company,new_profile,'COMPANY_SHARED',*units[0],verify_retry=True),
              publish(company,new_profile,'COMPANY_SHARED',*units[1])]
public_id = publish(company,public_profile,'PUBLIC_ONLY',*units[0])
other_id = publish(other,other_profile,'COMPANY_SHARED',*units[0])
pointer_ids = ','.join(lit(aid) for aid in [*shared_ids,public_id,other_id])
conversation_id, message_id = uid(), uid()
sql(f"""INSERT INTO ai_conversations(id,company_id,opportunity_id,owner_user_id,conversation_status,started_at,conversation_type)
    VALUES('{conversation_id}','{company}','{units[0][0]}','{user}','CLOSED',now(),'NOTICE');
    INSERT INTO ai_messages(id,ai_conversation_id,opportunity_revision_id,company_profile_revision_id,analysis_id,
        message_sequence,message_role,message_type,body_text,generation_status)
    VALUES('{message_id}','{conversation_id}','{units[0][1]}','{new_profile}','{shared_ids[0]}',1,
        'ASSISTANT','CHAT','Publication fixture','COMPLETED');""")
message_ref = f"(SELECT analysis_id='{shared_ids[0]}' FROM ai_messages WHERE id='{message_id}')"

shared_sql = ','.join(lit(aid) for aid in shared_ids)
cleanup = f"sp_invalidate_analyses('{uid()}','COMPANY_ABANDONED','COMPANY','{company}'::text,'{company}','BE1',now(),'COMPANY_SHARED')"
cleanup_assertion = f"""(SELECT count(*)=2 FROM current_recommendations
    WHERE analysis_id IN ({shared_sql}) AND publication_status='BLOCKED')
    AND (SELECT count(*)=2 FROM company_opportunity_analyses WHERE id IN ({shared_sql}) AND current_validity='INVALIDATED')
    AND (SELECT purged_at IS NOT NULL AND request_body_bytes IS NULL FROM analysis_llm_ledger WHERE request_id='{published_call}')
    AND (SELECT count(*)=2 FROM current_recommendations WHERE analysis_id IN ('{public_id}','{other_id}') AND publication_status='VISIBLE')
    AND {message_ref}"""
sql(f"""BEGIN; SELECT {cleanup}; DO $$ BEGIN IF ({cleanup_assertion}) IS DISTINCT FROM true
    THEN RAISE EXCEPTION 'Published company cleanup isolation'; END IF; END $$; ROLLBACK;""")
checks.append('published shared pointers and ledger purged inside company cleanup; public and other company preserved')
check('published company cleanup rollback restores pointers and request body',
      f"""(SELECT count(*)=4 FROM current_recommendations WHERE analysis_id IN ({pointer_ids}) AND publication_status='VISIBLE')
      AND (SELECT purged_at IS NULL AND request_body_bytes IS NOT NULL FROM analysis_llm_ledger WHERE request_id='{published_call}')
      AND {message_ref}""")

def transition_chain(seq, previous, following, reason):
    statements = [f"SELECT fn_be3_lock_revision_chain(ARRAY[{','.join(lit(rev) for _,rev in opportunities)}]::uuid[],true);"]
    for _, rev in opportunities:
        _, insert = quality_transition(rev,seq,previous,following,reason)
        statements += [insert, f"""UPDATE opportunity_revision SET current_transition_seq={seq},
            overall_status='{following['overall_status']}',quality_state_json={js(following['quality_state_json'])} WHERE id='{rev}';"""]
    return '\n'.join(statements)

revoked_quality = {**quality, 'review_status': 'REVOKED'}
for overall in ['BLOCKED', 'READY']:
    check(f'REVOKED denies analysis and publication even with overall {overall}',
          f"(SELECT NOT allowed_for_analysis AND NOT allowed_for_publication AND reason_code='REVIEW_NOT_APPROVED' "
          f"FROM fn_quality_policy('{overall}',{js(revoked_quality)}))")
revoked_state = {'overall_status': 'BLOCKED', 'quality_state_json': revoked_quality}
revocation = transition_chain(2, ready_state, revoked_state, 'REVIEW_REVOKED')
sql(f"""BEGIN; {revocation}
DO $$ BEGIN
    IF sp_block_recommendations('{parent_rev}',2,'REVIEW_REVOKED') <> 4 THEN
        RAISE EXCEPTION 'Approval revocation must block the parent chain';
    END IF;
END $$;
ROLLBACK;""")
check('approval revocation rolls back parent and child recommendation blocking',
      f"""(SELECT count(*)=4 FROM current_recommendations
           WHERE analysis_id IN ({pointer_ids}) AND publication_status='VISIBLE')
      AND NOT EXISTS(SELECT FROM processing_run WHERE opportunity_revision_id='{parent_rev}' AND transition_seq=2)""")

down = transition_chain(2,ready_state,blocked_state,'REVIEW_REJECTED')
block = f"sp_block_recommendations('{parent_rev}',2,'REVIEW_REJECTED')"
sql(f'BEGIN; {down} SELECT {block}; ROLLBACK;')
check('quality downgrade rollback restores child publication and parent 015',
      f"""(SELECT count(*)=4 FROM current_recommendations WHERE analysis_id IN ({pointer_ids}) AND publication_status='VISIBLE')
      AND NOT EXISTS(SELECT FROM processing_run WHERE opportunity_revision_id='{parent_rev}' AND transition_seq=2)""")
sql(f'BEGIN; {down} SELECT {block}; COMMIT;')
check('parent downgrade blocks both units and both data bases',f"""(SELECT count(*)=4 FROM current_recommendations
       WHERE analysis_id IN ({pointer_ids}) AND publication_status='BLOCKED')""")
check('same quality sequence does not block a second time',f'{block}=0')
sql('BEGIN; '+transition_chain(3,blocked_state,ready_state,'REVIEW_APPROVED')+' COMMIT;')
check('READY recovery leaves previous pointers blocked',f"""(SELECT count(*)=4 FROM current_recommendations
       WHERE analysis_id IN ({pointer_ids}) AND publication_status='BLOCKED') AND {message_ref}""")
sql((Path(__file__).parent / 'check_finalization_expected_tasks.sql').read_text(encoding='utf-8'))
checks.append('finalization draft rejects missing, duplicate, foreign task, stale adoption and missing empty proof')
checks.append('finalization draft rejects stale or denied quality, advanced adoption and unavailable evidence')

block_execute = "has_function_privilege('sai42_app','sp_block_recommendations(uuid,bigint,text)','EXECUTE')"
check('quality block is closed before runtime installation', f'NOT {block_execute}')
sql("SELECT sp_configure_be3_runtime_role('sai42_app')")
check('runtime installer grants the quality block entry point', block_execute)
grants = (ROOT / 'infra/prod/after-migration-grants.sql').read_text(encoding='utf-8')
guard = "current_user <> 'sai42_migrator' OR current_database() <> 'sai42'"
if grants.count(guard) != 1:
    raise AssertionError('Expected the production grants identity guard')
# Keep the actual ACL statements, replacing only the guard for this isolated fixture.
sql(grants.replace(guard, f"current_user <> 'postgres' OR current_database() <> '{database}'"))
check('redeploy grants close the quality block entry point again', f'NOT {block_execute}')

zero_target_migration = DBSQL / 'V202611072200_03__accept_be3_confirmed_empty_company_shared.sql'
if zero_target_migration.exists():
    sql(zero_target_migration.read_text(encoding='utf-8-sig').replace('${flyway:defaultSchema}', 'public'))
    dispatch, requested_job = uid(), uid()
    def accept_empty(event, targets):
        return (f"sp_accept_reanalysis_request('{event}','BE1','{company}','COMPANY_SHARED',"
                f"'COMPANY_PROFILE_CHANGED','ADDED',NULL,NULL,NULL,1,NULL,'{{}}'::jsonb,"
                f"'v1',now(),'{{}}'::jsonb,'{requested_job}',{js(targets)})")
    request = accept_empty(dispatch, [])
    check('confirmed shared zero targets complete with a real job id',
          f"(SELECT accepted_job_id='{requested_job}' AND accepted_job_status='SUCCEEDED' "
          f"AND accepted_disposition='CREATED' FROM {request})")
    check('confirmed shared zero targets reuse the job on redelivery',
          f"(SELECT accepted_job_id='{requested_job}' AND accepted_job_status='SUCCEEDED' "
          f"AND accepted_disposition='DUPLICATE' FROM {request})")
    check('confirmed shared zero targets create no work items',
          f"NOT EXISTS(SELECT FROM analysis_job_items WHERE analysis_job_id='{requested_job}')")
    notice_dispatch, notice_job = uid(), uid()
    occurred_at = datetime.now(timezone.utc).isoformat()
    notice_payload = js({'dispatchRequestId':notice_dispatch,'companyId':None,'dataBasis':'COMPANY_SHARED',
        'trigger':'NOTICE_VERSION_CREATED','changeType':'ADDED','requestedAt':occurred_at,
        'changedResource':{'type':'NOTICE_VERSION','id':parent_rev,'version':1},
        'sourceVersions':{'companyProfileVersion':None,'noticeVersionId':parent_rev,'noticeVersionNo':1}})
    sql(f"""INSERT INTO notice_outbox_events(id,producer,event_type,aggregate_type,aggregate_id,opportunity_id,data_basis,
        trigger_type,change_type,source_notice_version_no,payload_json,occurred_at,delivery_status)
        VALUES('{notice_dispatch}','BE2','notice.version.created.v1','NOTICE_VERSION','{parent_rev}','{parent}','COMPANY_SHARED',
        'NOTICE_VERSION_CREATED','ADDED',1,{notice_payload},'{occurred_at}','QUEUED');
        UPDATE notice_outbox_events e SET delivery_status='DELIVERED',delivered_at=now(),
          analysis_job_id=a.accepted_job_id,disposition=a.accepted_disposition
        FROM sp_accept_reanalysis_request('{notice_dispatch}','BE2',NULL,'COMPANY_SHARED','NOTICE_VERSION_CREATED','ADDED',
          'NOTICE_VERSION','{parent_rev}',1,NULL,1,'{{}}'::jsonb,'v1','{occurred_at}',{notice_payload},'{notice_job}','[]') a
        WHERE e.id='{notice_dispatch}';""")
    check('139 NOTICE_VERSION_CREATED delivers the actual zero-target acceptance result',
          f"""(SELECT e.delivery_status='DELIVERED' AND e.delivered_at IS NOT NULL AND e.disposition='CREATED'
              AND e.analysis_job_id='{notice_job}' AND j.job_status='SUCCEEDED' AND j.affected_notice_count=0
              FROM notice_outbox_events e JOIN analysis_jobs j ON j.id=e.analysis_job_id WHERE e.id='{notice_dispatch}')""")
    rejected = uid()
    reject('invalid targets are not a confirmed empty expansion', f'SELECT * FROM {accept_empty(rejected, None)}', '22023')
    check('invalid expansion leaves no dispatch',
          f"NOT EXISTS(SELECT FROM analysis_job_dispatches WHERE dispatch_request_id='{rejected}')")

report={'verifiedAt':datetime.now(timezone.utc).isoformat(),'database':database,'postgres':sql('SHOW server_version').strip(),
        'sharedRef':git('rev-parse',args.shared_ref).strip(),'phase1Ref':git('rev-parse',args.phase1_ref).strip(),
        'passed':len(checks),'checks':checks}
if args.report:args.report.write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
print(json.dumps(report,ensure_ascii=False,indent=2))
