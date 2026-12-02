package a509.sai42.conversation;

import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import a509.sai42.company.api.*;
import a509.sai42.company.document.DocumentQueryService;
import a509.sai42.company.profile.supplement.ProfileItemService;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.exception.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.company.outbox.CompanyOutboxWriter;
import a509.sai42.common.outbox.ReanalysisRequest.ChangedResource;
import java.time.Instant;

/** Deterministic dictionary-bound request. Natural language never becomes a profile fact. */
@Service
public class ChatInformationService {
    private final JdbcClient db;
    private final MembershipQueryService members;
    private final CompanyProfileQueryService profiles;
    private final ProfileItemService items;
    private final DocumentQueryService documents;
    private final JsonMapper json;
    private final ChatDocumentStatus documentStatus;
    private final CompanyOutboxWriter outbox;
    public ChatInformationService(JdbcClient db,MembershipQueryService members,CompanyProfileQueryService profiles,
            ProfileItemService items,DocumentQueryService documents,JsonMapper json,ChatDocumentStatus documentStatus,CompanyOutboxWriter outbox) {
        this.db=db;this.members=members;this.profiles=profiles;this.items=items;this.documents=documents;this.json=json;
        this.documentStatus=documentStatus;
        this.outbox=outbox;
    }
    private UUID company(UUID user,UUID conversation) {
        db.sql("SELECT id FROM users WHERE id=:id FOR UPDATE").param("id",user).query(UUID.class).optional();
        UUID company=db.sql("SELECT company_id FROM ai_conversations WHERE id=:id AND owner_user_id=:user AND content_purged_at IS NULL")
            .param("id",conversation).param("user",user).query(UUID.class).optional().orElseThrow(()->new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
        db.sql("SELECT id FROM companies WHERE id=:id FOR UPDATE").param("id",company).query(UUID.class).optional();
        if(db.sql("SELECT id FROM ai_conversations WHERE id=:id AND content_purged_at IS NULL FOR UPDATE").param("id",conversation).query(UUID.class).optional().isEmpty())throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);
        if(publicRoom(user,conversation))throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);
        try {members.requireConnectedMember(user,company);}catch(BusinessException denied){throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);}
        return company;
    }
    @Transactional
    public List<Map<String,Object>> ensure(UUID user,UUID conversation,UUID assistant,String question) {
        if(publicRoom(user,conversation))return List.of();
        UUID company=company(user,conversation);
        if(!question.matches("(?s).*(부족|정보|참여|자격).*"))return List.of();
        boolean hasSize=profiles.findLatestProfile(company,DataBasis.COMPANY_SHARED).map(p->p.items().stream().anyMatch(i->i.field().equals(ProfileFields.COMPANY_SIZE))).orElse(false);
        if(hasSize)return List.of();
        db.sql("SELECT id FROM ai_conversations WHERE id=:id FOR UPDATE").param("id",conversation).query(UUID.class).single();
        if(!db.sql("SELECT id FROM information_requests WHERE ai_message_id=:id").param("id",assistant).query(UUID.class).list().isEmpty())return list(user,conversation).stream().filter(r->"OPEN".equals(r.get("status"))).toList();
        var previous=db.sql("SELECT r.id FROM information_requests r JOIN ai_messages m ON m.id=r.ai_message_id WHERE m.ai_conversation_id=:id AND r.field_code='companySize' AND r.request_status<>'CLOSED'")
            .param("id",conversation).query(UUID.class).list();
        if(previous.isEmpty()) db.sql("INSERT INTO information_requests(id,ai_message_id,field_code,title,reason_text,allowed_evidence_json,target_refs_json,request_status,requested_at) VALUES(:id,:message,'companySize','기업 규모 확인','기업 규모가 아직 확인되지 않았습니다. 참여 자격 판정과는 별개로 기업 정보를 보완할 수 있습니다.',CAST(:allowed AS jsonb),CAST(:scope AS jsonb),'OPEN',CURRENT_TIMESTAMP)")
            .param("id",UUID.randomUUID()).param("message",assistant).param("allowed","{\"allowedResponses\":[\"DIRECT_INPUT\",\"DOCUMENT\",\"NOT_AVAILABLE\",\"LATER\"]}")
            .param("scope","[{\"target\":\"COMPANY\",\"field\":\"companySize\",\"scope\":{}}]").update();
        return list(user,conversation).stream().filter(r->"OPEN".equals(r.get("status"))).toList();
    }
    private boolean publicRoom(UUID user,UUID conversation) {
        var room=db.sql("SELECT company_id,chat_data_basis FROM ai_conversations WHERE id=:id AND owner_user_id=:user AND content_purged_at IS NULL")
            .param("id",conversation).param("user",user).query().listOfRows().stream().findFirst().orElseThrow(()->new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
        try {ChatAccess.require(members,user,room);}catch(BusinessException denied){throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);}
        return ChatAccess.trial(room);
    }
    @Transactional
    public List<Map<String,Object>> list(UUID user,UUID conversation) {
        if(publicRoom(user,conversation))return List.of();
        company(user,conversation);
        return db.sql("SELECT r.id AS \"requestId\",r.field_code AS field,r.reason_text AS reason,r.request_status AS status FROM information_requests r JOIN ai_messages m ON m.id=r.ai_message_id WHERE m.ai_conversation_id=:id ORDER BY r.created_at")
            .param("id",conversation).query().listOfRows().stream().map(row->{
                var r=new LinkedHashMap<>(row);r.put("allowedResponses",List.of("DIRECT_INPUT","DOCUMENT","NOT_AVAILABLE","LATER"));r.put("scope",Map.of("target","COMPANY","field",row.get("field")));return (Map<String,Object>)r;}).toList();
    }
    public record Response(String responseType,String notAvailableReason,JsonNode value,UUID documentId,Boolean confirmed,JsonNode statementScope) {}
    @Transactional
    public Map<String,Object> documentStatus(UUID user,UUID conversation,UUID request,UUID document) {
        UUID company=company(user,conversation);
        long linked=db.sql("SELECT COUNT(*) FROM information_request_responses r JOIN information_requests q ON q.id=r.information_request_id JOIN ai_messages m ON m.id=q.ai_message_id WHERE q.id=:request AND m.ai_conversation_id=:conversation AND r.company_document_id=:document")
            .param("request",request).param("conversation",conversation).param("document",document).query(Long.class).single();
        if(linked==0)throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);
        return documentStatus.get(user,company,document);
    }
    @Transactional
    public Map<String,Object> respond(UUID user,UUID conversation,UUID request,Response body) {
        UUID company=company(user,conversation);
        var row=db.sql("SELECT r.* FROM information_requests r JOIN ai_messages m ON m.id=r.ai_message_id WHERE r.id=:request AND m.ai_conversation_id=:conversation FOR UPDATE OF r")
            .param("request",request).param("conversation",conversation).query().listOfRows().stream().findFirst().orElseThrow(()->new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
        // A resolved/deferred request cannot apply a second profile write on network retry.
        if(!"OPEN".equals(row.get("request_status"))) {
            String expected=body.responseType();
            if("NOT_AVAILABLE".equals(expected))expected=switch(Objects.toString(body.notAvailableReason(),"")){case "CONFIRMED_NOT_HELD"->"NOT_HELD";case "EVIDENCE_UNAVAILABLE"->"EVIDENCE_UNAVAILABLE";case "UNKNOWN"->"UNKNOWN";default->"INVALID";};
            var previous=db.sql("SELECT response_type,candidate_value_json::text AS candidate,company_document_id FROM information_request_responses WHERE information_request_id=:id ORDER BY responded_at DESC,id DESC LIMIT 1").param("id",request).query().listOfRows();
            if(previous.isEmpty() || !Objects.equals(expected,previous.getFirst().get("response_type")))throw new BusinessException(CommonErrorCode.STATE_CONFLICT);
            var stored=previous.getFirst();
            if("DIRECT_INPUT".equals(expected) && !Objects.equals(body.value(),json.readTree((String)stored.get("candidate"))))throw new BusinessException(CommonErrorCode.IDEMPOTENCY_KEY_REUSED);
            if(Set.of("NOT_HELD","EVIDENCE_UNAVAILABLE").contains(expected) && !Objects.equals(body.statementScope(),json.readTree((String)stored.get("candidate")).path("statementScope")))throw new BusinessException(CommonErrorCode.IDEMPOTENCY_KEY_REUSED);
            if("DOCUMENT".equals(expected) && !Objects.equals(body.documentId(),stored.get("company_document_id")))throw new BusinessException(CommonErrorCode.IDEMPOTENCY_KEY_REUSED);
            return Map.of("requestId",request,"status",row.get("request_status"),"replayed",true);
        }
        String type=body.responseType(),application="NOT_APPLICABLE",confirmation="PENDING",requestStatus="OPEN";
        UUID supplement=null,document=null,dispatch=null;
        JsonNode storedValue=body.value();
        boolean statement=false;
        if(type==null)throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        switch(type) {
            case "DIRECT_INPUT" -> {
                if(!Boolean.TRUE.equals(body.confirmed()) || body.value()==null)throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
                var saved=items.create(null,user,company,new ProfileItemService.CreateCommand((String)row.get("field_code"),null,json.readTree("{}"),body.value(),false,null));
                // Existing service validates field+scope, resolves conflicts, finalizes and writes outbox.
                supplement=db.sql("SELECT id FROM user_supplements WHERE company_id=:company AND item_id=:item ORDER BY item_version DESC LIMIT 1")
                    .param("company",company).param("item",saved.itemId()).query(UUID.class).single();
                application="APPLIED";confirmation="CONFIRMED";requestStatus="ANSWERED";
            }
            case "DOCUMENT" -> {
                if(body.documentId()==null)throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
                documents.get(user,company,body.documentId());document=body.documentId();application="PENDING";
                // Upload is not parsing/extraction/confirmation/profile completion.
            }
            case "NOT_AVAILABLE" -> {
                if(!Set.of("CONFIRMED_NOT_HELD","EVIDENCE_UNAVAILABLE","UNKNOWN").contains(Objects.toString(body.notAvailableReason(),"")))throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
                type=switch(body.notAvailableReason()){case "CONFIRMED_NOT_HELD"->"NOT_HELD";case "EVIDENCE_UNAVAILABLE"->"EVIDENCE_UNAVAILABLE";default->"UNKNOWN";};
                if(!type.equals("UNKNOWN")) {
                    if(body.statementScope()==null || !row.get("field_code").equals(body.statementScope().path("field").asString()) || !"COMPANY".equals(body.statementScope().path("target").asString()))
                        throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
                    if(!Boolean.TRUE.equals(body.confirmed()))throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
                    // Existing ERD119 stores the scoped statement; never overwrite a positive profile value.
                    if(!body.statementScope().isObject() || body.statementScope().properties().stream().anyMatch(e->!Set.of("field","target","periodStart","periodEnd").contains(e.getKey())))throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
                    try {
                        var start=body.statementScope().path("periodStart");var end=body.statementScope().path("periodEnd");
                        java.time.LocalDate from=start.isMissingNode()||start.isNull()?null:java.time.LocalDate.parse(start.asString());
                        java.time.LocalDate until=end.isMissingNode()||end.isNull()?null:java.time.LocalDate.parse(end.asString());
                        if(from!=null&&until!=null&&from.isAfter(until))throw new IllegalArgumentException();
                    }catch(RuntimeException invalid){throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);}
                    storedValue=json.valueToTree(Map.of("statementScope",body.statementScope(),"availability",type,"valueKind","USER_CONFIRMED_STATEMENT"));
                    application="APPLIED";confirmation="CONFIRMED";requestStatus="ANSWERED";statement=true;
                }
            }
            case "LATER" -> requestStatus="DEFERRED";
            default -> throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        }
        // Coalesce repeated identical pending choices; no provider or profile side effect here.
        var existing=db.sql("SELECT id FROM information_request_responses WHERE information_request_id=:id AND response_type=:type AND application_status=:application AND (company_document_id=:doc OR (company_document_id IS NULL AND CAST(:doc AS uuid) IS NULL)) LIMIT 1")
            .param("id",request).param("type",type).param("application",application).param("doc",document,java.sql.Types.OTHER).query(UUID.class).optional();
        UUID responseId=existing.orElseGet(UUID::randomUUID);
        if(existing.isEmpty()) {
            db.sql("INSERT INTO information_request_responses(id,information_request_id,respondent_user_id,user_supplement_id,company_document_id,response_type,candidate_value_json,confirmation_status,application_status,responded_at,reason_text) VALUES(:id,:request,:user,:supplement,:document,:type,CAST(:value AS jsonb),:confirmation,:application,CURRENT_TIMESTAMP,:reason)")
                .param("id",responseId).param("request",request).param("user",user).param("supplement",supplement,java.sql.Types.OTHER).param("document",document,java.sql.Types.OTHER).param("type",type)
                .param("value",storedValue==null?null:json.writeValueAsString(storedValue),java.sql.Types.VARCHAR).param("confirmation",confirmation).param("application",application).param("reason",body.notAvailableReason(),java.sql.Types.VARCHAR).update();
            if(statement) {
                var version=profiles.findLatestProfileVersion(company,DataBasis.COMPANY_SHARED);
                dispatch=outbox.record(new CompanyOutboxWriter.Event("company.info-response.recorded.v1",company,DataBasis.COMPANY_SHARED,"COMPANY_INFO_RESPONSE_RECORDED","MODIFIED",new ChangedResource("INFORMATION_REQUEST_RESPONSE",responseId.toString(),1L),user,version.isPresent()?version.getAsLong():null,Instant.now()));
            }
        }
        db.sql("UPDATE information_requests SET request_status=:status,resolved_at=CASE WHEN :status='ANSWERED' THEN CURRENT_TIMESTAMP ELSE NULL END WHERE id=:id")
            .param("status",requestStatus).param("id",request).update();
        var result=new LinkedHashMap<String,Object>();result.put("requestId",request);result.put("status",requestStatus);result.put("applicationStatus",application);result.put("confirmationStatus",confirmation);
        result.put("profileApplied",!statement&&"DIRECT_INPUT".equals(type));result.put("statementRecorded",statement);result.put("dispatchRequestId",dispatch);
        result.put("nextAction",type.equals("DOCUMENT")?"DOCUMENT_PROCESSING_AND_CONFIRMATION":"NONE");return result;
    }
}
