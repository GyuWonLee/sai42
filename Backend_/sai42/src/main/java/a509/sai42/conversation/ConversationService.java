package a509.sai42.conversation;

import java.util.*;
import java.time.*;
import java.nio.charset.StandardCharsets;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.common.exception.*;
import tools.jackson.databind.json.JsonMapper;

@Service
public class ConversationService {
    private final JdbcClient db;
    private final MembershipQueryService members;
    private final ChatSources sources;
    private final ChatProvider provider;
    private final ChatTools tools;
    private final JsonMapper json;
    private final TransactionTemplate tx;
    private final long userLimit,companyLimit;
    static final long RESERVATION=25000;
    public ConversationService(JdbcClient db, MembershipQueryService members, ChatSources sources, ChatProvider provider,
            JsonMapper json, PlatformTransactionManager tm,ChatTools tools,
            @Value("${chat.budget.user-daily-units:100000}") long userLimit,
            @Value("${chat.budget.company-daily-units:500000}") long companyLimit) {
        this.db=db;this.members=members;this.sources=sources;this.provider=provider;this.json=json;
        this.tools=tools;
        this.tx=new TransactionTemplate(tm);this.userLimit=userLimit;this.companyLimit=companyLimit;
    }
    static BusinessException error(CommonErrorCode code) {return new BusinessException(code);}
    Map<String,Object> owned(UUID user, UUID id, boolean lock) {
        return owned(user,id,lock,false);
    }
    private Map<String,Object> ownedRead(UUID user,UUID id) {return owned(user,id,true,true);}
    private Map<String,Object> owned(UUID user,UUID id,boolean lock,boolean readScope) {
        if(lock) {
            String scopeLock=readScope?" FOR KEY SHARE":" FOR UPDATE";
            db.sql("SELECT id FROM users WHERE id=:id"+scopeLock).param("id",user).query(UUID.class).optional();
            var company=db.sql("SELECT company_id FROM ai_conversations WHERE id=:id AND owner_user_id=:user").param("id",id).param("user",user).query(UUID.class).optional();
            company.ifPresent(c->db.sql("SELECT id FROM companies WHERE id=:id"+scopeLock).param("id",c).query(UUID.class).optional());
        }
        var row=db.sql("SELECT * FROM ai_conversations WHERE id=:id AND owner_user_id=:user AND content_purged_at IS NULL"+(lock?" FOR UPDATE":""))
            .param("id",id).param("user",user).query().listOfRows().stream().findFirst().orElseThrow(()->error(CommonErrorCode.RESOURCE_NOT_FOUND));
        if(db.sql("SELECT id FROM users WHERE id=:id AND account_status='ACTIVE'").param("id",user).query(UUID.class).optional().isEmpty())throw error(CommonErrorCode.RESOURCE_NOT_FOUND);
        try {ChatAccess.require(members,user,row);}
        catch(BusinessException denied) {throw error(CommonErrorCode.RESOURCE_NOT_FOUND);}
        return row;
    }
    public Map<String,Object> access(UUID user,UUID company,UUID conversation) {
        if(company==null)throw error(CommonErrorCode.INVALID_REQUEST);
        return tx.execute(t->{
            db.sql("SELECT id FROM users WHERE id=:id AND account_status='ACTIVE' FOR KEY SHARE").param("id",user).query(UUID.class).optional().orElseThrow(()->error(CommonErrorCode.RESOURCE_NOT_FOUND));
            db.sql("SELECT id FROM companies WHERE id=:id FOR KEY SHARE").param("id",company).query(UUID.class).optional();
            String basis=ChatAccess.basis(members,user,company);
            if(conversation!=null) {
                var room=ownedRead(user,conversation);
                if(!company.equals(room.get("company_id")))throw error(CommonErrorCode.RESOURCE_NOT_FOUND);
                basis=(String)room.get("chat_data_basis");
            }
            if(provider instanceof PythonChatProvider python && !python.configured()) {
                var unavailable=new LinkedHashMap<String,Object>("PUBLIC_ONLY".equals(basis)?new ChatTrialBudget(db).status(user):Map.of("dataBasis",basis));
                unavailable.put("available",false);unavailable.put("blockedReason","CHAT_UNAVAILABLE");return unavailable;
            }
            if("PUBLIC_ONLY".equals(basis))return new ChatTrialBudget(db).status(user);
            return Map.of("available",true,"blockedReason","NONE","dataBasis","COMPANY_SHARED","quotaScope","MEMBER_DAILY");
        });
    }
    public Map<String,Object> create(UUID user, UUID company, String type, UUID notice) {
        if(company==null || type==null || !Set.of("GENERAL","NOTICE").contains(type) || (type.equals("NOTICE")!=(notice!=null)))
            throw error(CommonErrorCode.INVALID_REQUEST);
        String basis=ChatAccess.basis(members,user,company);
        // The notice check runs once, after the FOR SHARE lock below.
        var created=tx.execute(status->{
            // ai_conversations.opportunity_id also has an FK: take its upper lock before scopes.
            if(notice!=null) {
                if(db.sql("SELECT id FROM opportunity WHERE id=:id FOR SHARE").param("id",notice).query(UUID.class).optional().isEmpty())throw error(CommonErrorCode.RESOURCE_NOT_FOUND);
                sources.notice(user,notice);
            }
            db.sql("SELECT id FROM users WHERE id=:id FOR UPDATE").param("id",user).query(UUID.class).optional();
            db.sql("SELECT id FROM companies WHERE id=:id FOR UPDATE").param("id",company).query().listOfRows().stream().findFirst();
            if(!basis.equals(ChatAccess.basis(members,user,company)))throw error(CommonErrorCode.STATE_CONFLICT);
            if(notice!=null) {
                var existing=db.sql("SELECT id FROM ai_conversations WHERE company_id=:company AND owner_user_id=:user AND opportunity_id=:notice AND conversation_status='ACTIVE' AND chat_data_basis=:basis")
                    .param("company",company).param("user",user).param("notice",notice).param("basis",basis).query().listOfRows().stream().findFirst();
                if(existing.isPresent()) return creation(owned(user,(UUID)existing.get().get("id"),false),false);
            }
            UUID id=UUID.randomUUID();
            db.sql("INSERT INTO ai_conversations(id,company_id,owner_user_id,opportunity_id,conversation_type,conversation_status,started_at,chat_data_basis) VALUES (:id,:company,:user,:notice,:type,'ACTIVE',CURRENT_TIMESTAMP,:basis)")
                .param("id",id).param("company",company).param("user",user).param("notice",notice,java.sql.Types.OTHER).param("type",type).param("basis",basis).update();
            return creation(owned(user,id,false),true);
        });
        if(notice!=null && warmup!=null && !"PUBLIC_ONLY".equals(basis))warmup.request(user,notice);
        return created;
    }
    /** Company members only (the public trial is not warmed). Notice access is checked by the warm-up's notices.latest. */
    public void warmNotice(UUID user, UUID company, UUID notice) {
        if(company==null || notice==null)throw error(CommonErrorCode.INVALID_REQUEST);
        if(!"COMPANY_SHARED".equals(ChatAccess.basis(members,user,company)))return;
        if(warmup!=null)warmup.request(user,notice);
    }
    private ChatNoticeWarmup warmup;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void warmup(ChatNoticeWarmup warmup) {this.warmup=warmup;}
    private Map<String,Object> creation(Map<String,Object> r, boolean created) {
        var result=new LinkedHashMap<String,Object>();
        result.put("dataBasis",r.getOrDefault("chat_data_basis","COMPANY_SHARED"));result.put("conversationId",r.get("id"));result.put("conversationType",r.get("conversation_type"));result.put("noticeId",r.get("opportunity_id"));
        result.put("title",r.get("title"));result.put("startedAt",r.get("started_at"));result.put("lastMessageAt",r.get("last_message_at"));result.put("created",created);
        return result;
    }
    public Map<String,Object> list(UUID user, UUID company, String type, String cursor, int size) {
        return tx.execute(t->{
            db.sql("SELECT id FROM users WHERE id=:id FOR KEY SHARE").param("id",user).query(UUID.class).optional();
            db.sql("SELECT id FROM companies WHERE id=:id FOR KEY SHARE").param("id",company).query(UUID.class).optional();
            return listLocked(user,company,type,cursor,size);
        });
    }
    private Map<String,Object> listLocked(UUID user, UUID company, String type, String cursor, int size) {
        String basis=ChatAccess.basis(members,user,company);
        if(size<1||size>100 || type!=null&&!Set.of("GENERAL","NOTICE").contains(type)) throw error(CommonErrorCode.INVALID_REQUEST);
        OffsetDateTime at=OffsetDateTime.parse("9999-01-01T00:00:00Z"); UUID last=new UUID(-1,-1);
        if(cursor!=null&&!cursor.isBlank()) try {
            if(cursor.length()>512)throw new IllegalArgumentException();
            var parts=new String(Base64.getUrlDecoder().decode(cursor),StandardCharsets.UTF_8).split("\\|");
            at=OffsetDateTime.parse(parts[0]);last=UUID.fromString(parts[1]);
        }catch(RuntimeException invalid){throw error(CommonErrorCode.INVALID_REQUEST);}
        var rows=db.sql("SELECT * FROM ai_conversations WHERE content_purged_at IS NULL AND company_id=:company AND owner_user_id=:user AND (:basis='COMPANY_SHARED' OR chat_data_basis='PUBLIC_ONLY') AND (CAST(:type AS text) IS NULL OR conversation_type=:type) AND (COALESCE(last_message_at,started_at)<:at OR (COALESCE(last_message_at,started_at)=:at AND id<:last)) ORDER BY COALESCE(last_message_at,started_at) DESC,id DESC LIMIT :size")
            .param("company",company).param("user",user).param("type",type,java.sql.Types.VARCHAR).param("at",at).param("last",last).param("basis",basis).param("size",size+1).query().listOfRows();
        boolean more=rows.size()>size;var page=rows.subList(0,Math.min(rows.size(),size));
        var result=new LinkedHashMap<String,Object>();result.put("items",page.stream().map(r->{
            var item=creation(r,false);item.put("lastMessagePreview",preview(user,r));return item;
        }).toList());result.put("hasNext",more);
        String next=null;
        if(more) {var r=page.getLast();Object time=r.get("last_message_at")==null?r.get("started_at"):r.get("last_message_at");
            OffsetDateTime timestamp=time instanceof OffsetDateTime o?o:((java.sql.Timestamp)time).toInstant().atOffset(ZoneOffset.UTC);
            next=Base64.getUrlEncoder().withoutPadding().encodeToString((timestamp+"|"+r.get("id")).getBytes(StandardCharsets.UTF_8));}
        result.put("nextCursor",next);return result;
    }
    private String preview(UUID user,Map<String,Object> conversation) {
        var rows=db.sql("SELECT m.body_text,m.message_role,m.generation_status,e.execution_status,e.source_snapshot_json,e.result_json FROM ai_messages m LEFT JOIN ai_chat_executions e ON e.assistant_message_id=m.id WHERE m.ai_conversation_id=:id ORDER BY m.message_sequence DESC LIMIT 1")
            .param("id",conversation.get("id")).query().listOfRows();
        if(rows.isEmpty())return "";
        var row=rows.getFirst();
        if("ASSISTANT".equals(row.get("message_role"))) {
            if(!"COMPLETED".equals(row.get("generation_status")))return "답변 상태 확인 필요";
            if(!sources.stillAllowed(user,conversation,readSources((String)row.get("source_snapshot_json"))))return "근거 표시 제한";
        }
        String text=(hasLookup(readResult((String)row.get("result_json")))?"\uB2F9\uC2DC \uC870\uD68C \uAE30\uC900 \u00B7 ":"")+(String)row.get("body_text");return text.substring(0,text.offsetByCodePoints(0,Math.min(100,text.codePointCount(0,text.length()))));
    }
    @SuppressWarnings("unchecked") private List<Map<String,Object>> readSources(String value) {return value==null?List.of():json.readValue(value,List.class);}
    @SuppressWarnings("unchecked") private Map<String,Object> readResult(String value) {return value==null?Map.of():json.readValue(value,Map.class);}
    public Map<String,Object> detail(UUID user, UUID id) {
        return detail(user,id,null,100);
    }
    public Map<String,Object> detail(UUID user,UUID id,Long before,int size) {
        return tx.execute(t->{ownedRead(user,id);return detailLocked(user,id,before,size);});
    }
    private Map<String,Object> detailLocked(UUID user,UUID id,Long before,int size) {
        if(size<1||size>100||before!=null&&before<1)throw error(CommonErrorCode.INVALID_REQUEST);
        var conversation=owned(user,id,false);
        expire(id);
        var fetched=db.sql("SELECT m.*,e.result_json,e.source_snapshot_json,e.execution_status FROM ai_messages m LEFT JOIN ai_chat_executions e ON e.assistant_message_id=m.id WHERE m.ai_conversation_id=:id AND m.message_sequence<:before ORDER BY message_sequence DESC LIMIT :size")
            .param("id",id).param("before",before==null?Long.MAX_VALUE:before).param("size",size+1).query().listOfRows();
        boolean more=fetched.size()>size;var rows=fetched.subList(0,Math.min(size,fetched.size()));
        List<Map<String,Object>> messages=new ArrayList<>();
        for(var row:rows.reversed()) {
            boolean allowed=(row.get("source_snapshot_json")==null || sources.stillAllowed(user,conversation,readSources((String)row.get("source_snapshot_json"))));
            var message=new LinkedHashMap<String,Object>();message.put("messageId",row.get("id"));message.put("role",row.get("message_role"));
            message.put("content",allowed?(hasLookup(readResult((String)row.get("result_json")))?lookupProjection(readResult((String)row.get("result_json"))).get("text"):row.get("body_text")):"근거가 변경되거나 사용 권한이 없어 답변을 표시할 수 없습니다.");
            message.put("status",row.get("execution_status")==null?row.get("generation_status"):row.get("execution_status"));
            message.put("clientMessageId",row.get("client_message_id"));
            message.put("result",allowed?lookupProjection(readResult((String)row.get("result_json"))):Map.of());messages.add(message);
        }
        owned(user,id,false);var result=creation(conversation,false);result.put("messages",messages);
        result.put("hasMoreMessages",more);result.put("nextMessageCursor",more?rows.getLast().get("message_sequence"):null);return result;
    }
    public List<String> suggestions(UUID user, UUID id) {
        var c=owned(user,id,false);
        if(ChatAccess.trial(c))return List.of("공개 공고를 찾아주세요.","이 공고의 제출 조건을 알려주세요.");
        return c.get("opportunity_id")==null?List.of("기업 프로필과 부족한 정보는 어디서 확인하나요?","추천 공고와 자료 보관함은 어디서 확인하나요?"):
            List.of("이 공고의 참여 조건과 확인이 필요한 정보는 무엇인가요?","제출에 필요한 증빙 문서는 무엇인가요?");
    }
    public Map<String,Object> delivery(UUID user,UUID conversation,UUID assistant) {
        return tx.execute(t->{ownedRead(user,conversation);return deliveryLocked(user,conversation,assistant);});
    }
    private Map<String,Object> deliveryLocked(UUID user,UUID conversation,UUID assistant) {
        var c=owned(user,conversation,false);
        var rows=db.sql("SELECT result_json,source_snapshot_json FROM ai_chat_executions WHERE conversation_id=:conversation AND assistant_message_id=:assistant AND execution_status='COMPLETED'")
            .param("conversation",conversation).param("assistant",assistant).query().listOfRows();
        if(rows.isEmpty() || !sources.stillAllowed(user,c,readSources((String)rows.getFirst().get("source_snapshot_json"))))return Map.of();
        var result=readResult((String)rows.getFirst().get("result_json"));
        return lookupProjection(result);
    }
    @SuppressWarnings("unchecked")
    private boolean hasLookup(Map<String,Object> result) {
        for(String field:List.of("toolOutcomes","toolDependencies"))
            if(((List<Map<String,Object>>)result.getOrDefault(field,List.of())).stream().anyMatch(t->t.containsKey("topic")))return true;
        return false;
    }
    private Map<String,Object> lookupProjection(Map<String,Object> result) {
        result=ChatEvidencePresentation.result(result,json);
        if(!hasLookup(result))return result;
        var projection=new LinkedHashMap<>(result);
        projection.put("lookupBasis","AT_MESSAGE_TIME");
        projection.put("text","\uC870\uD68C \uACB0\uACFC\uB294 \uB2F5\uBCC0 \uC791\uC131 \uB2F9\uC2DC \uAE30\uC900\uC785\uB2C8\uB2E4.\n"+result.get("text"));
        return projection;
    }
    public String executionStatus(UUID user,UUID conversation,UUID assistant) {
        owned(user,conversation,false);
        return db.sql("SELECT execution_status FROM ai_chat_executions WHERE conversation_id=:conversation AND assistant_message_id=:assistant")
            .param("conversation",conversation).param("assistant",assistant).query(String.class).optional().orElse("UNKNOWN");
    }
    private void reserveBudget(String key, LocalDate day, long limit) {
        db.sql("INSERT INTO ai_chat_budgets(budget_key,budget_day) VALUES(:key,:day) ON CONFLICT DO NOTHING").param("key",key).param("day",day).update();
        long used=db.sql("SELECT reserved_units FROM ai_chat_budgets WHERE budget_key=:key AND budget_day=:day FOR UPDATE")
            .param("key",key).param("day",day).query(Long.class).single();
        if(limit<RESERVATION || used>limit-RESERVATION) throw new BusinessException(ChatErrorCode.CHAT_DAILY_LIMIT_EXCEEDED);
        db.sql("UPDATE ai_chat_budgets SET reserved_units=reserved_units+:units WHERE budget_key=:key AND budget_day=:day")
            .param("units",RESERVATION).param("key",key).param("day",day).update();
    }
    public record Claim(UUID execution,UUID assistant,boolean created,String status,Map<String,Object> conversation,Map<String,Object> result) {}
    public Claim claim(UUID user, UUID id, String content, UUID key) {
        ChatPolicy.content(content,4000);if(key==null)throw error(CommonErrorCode.INVALID_REQUEST);
        owned(user,id,false);
        expire(id);
        return tx.execute(status->{
            var c=owned(user,id,true);
            if(!"ACTIVE".equals(c.get("conversation_status")))throw error(CommonErrorCode.RESOURCE_NOT_FOUND);
            var existing=db.sql("SELECT * FROM ai_chat_executions WHERE conversation_id=:id AND client_message_id=:key").param("id",id).param("key",key).query().listOfRows().stream().findFirst();
            if(existing.isPresent()) {var r=existing.get();if(!ChatPolicy.hash(content).equals(r.get("request_hash")))throw error(CommonErrorCode.IDEMPOTENCY_KEY_REUSED);
                var result=readResult((String)r.get("result_json"));
                if(!sources.stillAllowed(user,c,readSources((String)r.get("source_snapshot_json"))))result=Map.of();
                return new Claim((UUID)r.get("id"),(UUID)r.get("assistant_message_id"),false,(String)r.get("execution_status"),c,lookupProjection(result));}
            if(db.sql("SELECT id FROM ai_chat_executions WHERE conversation_id=:id AND execution_status='RESERVED'").param("id",id).query().listOfRows().stream().findFirst().isPresent())throw error(CommonErrorCode.DUPLICATE_REQUEST);
            if(provider instanceof PythonChatProvider python && !python.configured())throw error(CommonErrorCode.TEMPORARILY_UNAVAILABLE);
            LocalDate day=LocalDate.now(ZoneId.of("Asia/Seoul"));
            long reservation;
            if(ChatAccess.trial(c))reservation=new ChatTrialBudget(db).reserve(user);
            else {reserveBudget("company:"+c.get("company_id"),day,companyLimit);reserveBudget("user:"+user,day,userLimit);reservation=RESERVATION;}
            long minute=db.sql("SELECT COUNT(*) FROM ai_chat_executions e JOIN ai_conversations c ON c.id=e.conversation_id WHERE c.owner_user_id=:user AND e.created_at>CURRENT_TIMESTAMP-INTERVAL '1 minute'").param("user",user).query(Long.class).single();
            if(minute>=20)throw error(CommonErrorCode.TOO_MANY_REQUESTS);
            long seq=db.sql("SELECT COALESCE(MAX(message_sequence),0) FROM ai_messages WHERE ai_conversation_id=:id").param("id",id).query(Long.class).single();
            UUID userMessage=UUID.randomUUID(),assistant=UUID.randomUUID(),execution=UUID.randomUUID();
            for(int n=0;n<2;n++) db.sql("INSERT INTO ai_messages(id,ai_conversation_id,message_sequence,message_role,message_type,body_text,generation_status,client_message_id,model_version) VALUES(:message,:conversation,:seq,:role,'CHAT',:body,:status,:key,:model)")
                .param("message",n==0?userMessage:assistant).param("conversation",id).param("seq",seq+n+1).param("role",n==0?"USER":"ASSISTANT")
                .param("body",n==0?content:"").param("status",n==0?"COMPLETED":"STREAMING").param("key",n==0?key:null,java.sql.Types.OTHER).param("model",n==0?null:ChatPolicy.MODEL,java.sql.Types.VARCHAR).update();
            db.sql("INSERT INTO ai_chat_executions(id,conversation_id,client_message_id,user_message_id,assistant_message_id,request_hash,execution_status,reservation_units,budget_day,send_state) VALUES(:execution,:id,:key,:um,:am,:hash,'RESERVED',:units,:day,'PREPARED')")
                .param("execution",execution).param("id",id).param("key",key).param("um",userMessage).param("am",assistant).param("hash",ChatPolicy.hash(content)).param("units",reservation).param("day",day).update();
            String title=content.substring(0,content.offsetByCodePoints(0,Math.min(60,content.codePointCount(0,content.length()))));
            db.sql("UPDATE ai_conversations SET last_message_at=CURRENT_TIMESTAMP,title=COALESCE(title,:title) WHERE id=:id").param("id",id).param("title",title).update();
            return new Claim(execution,assistant,true,"RESERVED",c,Map.of());
        });
    }
    private ChatNoticeRetrieval noticeRetrieval;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void noticeRetrieval(ChatNoticeRetrieval retrieval) {this.noticeRetrieval=retrieval;}
    @SuppressWarnings("unchecked")
    public Map<String,Object> generate(UUID user, UUID id, String content, Claim claim) {
        boolean admitted=Boolean.TRUE.equals(tx.execute(t->{
            owned(user,id,true);
            return db.sql("UPDATE ai_chat_executions SET send_state='PREPARING' WHERE id=:id AND conversation_id=:conversation AND execution_status='RESERVED' AND send_state='PREPARED'")
                .param("id",claim.execution()).param("conversation",id).update()==1;
        }));
        if(!admitted)return Map.of();
        boolean sent=false,returned=false;
        final ChatTiming timing=new ChatTiming();
        try {
        List<Map<String,Object>> evidence=new ArrayList<>(sources.load(user,claim.conversation()));
        timing.mark("loadMs");
        evidence.addAll(sources.searchDocuments(user,claim.conversation(),content));
        timing.mark("companySearchMs");
        // Keep input within the conservative 24k UTF-8 reservation. No unbounded history.
        List<Map<String,Object>> history=new ArrayList<>();int historyBytes=0;
        List<Map<String,Object>> historySources=new ArrayList<>();
        Map<String,Map<String,Object>> historyTools=new LinkedHashMap<>();
        boolean skippedCurrent=false;
        for(var message:((List<Map<String,Object>>)detail(user,id).get("messages")).reversed()) {
            if(claim.assistant().equals(message.get("messageId")) || !"COMPLETED".equals(message.get("status")))continue;
            String text=(String)message.get("content");
            if(!skippedCurrent && "USER".equals(message.get("role")) && content.equals(text)){skippedCurrent=true;continue;}
            if(text==null||text.length()>1000||ChatPolicy.SECRET.matcher(text).find())continue;
            if(historyBytes+text.getBytes(StandardCharsets.UTF_8).length>2000)continue;
            if(history.size()>=6)break;
            if("ASSISTANT".equals(message.get("role"))) {
                var snapshots=db.sql("SELECT source_snapshot_json,result_json FROM ai_chat_executions WHERE conversation_id=:conversation AND assistant_message_id=:message AND execution_status='COMPLETED'")
                    .param("conversation",id).param("message",message.get("messageId")).query().listOfRows();
                if(!snapshots.isEmpty()) {
                    var previous=readSources((String)snapshots.getFirst().get("source_snapshot_json"));
                    if(!sources.stillAllowed(user,claim.conversation(),previous))continue;
                    var oldResult=readResult((String)snapshots.getFirst().get("result_json"));
                    for(String field:List.of("toolOutcomes","toolDependencies"))
                        for(var tool:(List<Map<String,Object>>)oldResult.getOrDefault(field,List.of()))
                            if(tool.containsKey("topic"))historyTools.putIfAbsent((String)tool.get("topic"),tool);
                    historySources.addAll(previous);
                }
            }
            history.add(Map.of("role",message.get("role"),"text",text));historyBytes+=text.getBytes(StandardCharsets.UTF_8).length;
        }
        Collections.reverse(history);
        timing.mark("historyMs");
        boolean trial=ChatAccess.trial(claim.conversation());
        var toolResults="GENERAL".equals(claim.conversation().get("conversation_type")) ? (trial ? tools.lookupPublic(user,(UUID)claim.conversation().get("company_id"),content) : tools.lookup(user,(UUID)claim.conversation().get("company_id"),content)) : List.<Map<String,Object>>of();
        List<Map<String,Object>> selected=new ArrayList<>();int bytes=content.getBytes(StandardCharsets.UTF_8).length+historyBytes+json.writeValueAsString(toolResults).getBytes(StandardCharsets.UTF_8).length;
        for(var e:noticeRetrieval==null?ChatRetrieval.rank(content,evidence):noticeRetrieval.rank(user,claim.conversation(),content,evidence)) {int cost=json.writeValueAsString(e).getBytes(StandardCharsets.UTF_8).length;
            if(selected.size()<6 && bytes+cost<(trial?Math.min(21000,reservation(claim)-3000):21000)){selected.add(e);bytes+=cost;}}
        if(trial && bytes>=reservation(claim)-3000)throw error(CommonErrorCode.VALIDATION_ERROR);
        timing.mark("noticeSearchMs");
        var dependencies=new ArrayList<>(new LinkedHashSet<>(historySources));
        for(var source:selected)if(!dependencies.contains(source))dependencies.add(source);
        if(!sources.stillAllowed(user,claim.conversation(),dependencies))throw error(CommonErrorCode.RESOURCE_NOT_FOUND);
            boolean noticeUnavailable="NOTICE".equals(claim.conversation().get("conversation_type")) && selected.stream().noneMatch(e->"NOTICE_DOCUMENT".equals(e.get("sourceType")));
            tx.executeWithoutResult(t->{
                var current=owned(user,id,true);
                if(!"ACTIVE".equals(current.get("conversation_status")) || !sources.stillAllowed(user,current,dependencies))throw error(CommonErrorCode.RESOURCE_NOT_FOUND);
                int changed=db.sql("UPDATE ai_chat_executions SET source_snapshot_json=:sources,send_state=:send,provider_dispatched_at=CASE WHEN :send='SENT' THEN CURRENT_TIMESTAMP ELSE NULL END WHERE id=:id AND execution_status='RESERVED' AND send_state='PREPARING'")
                    .param("sources",json.writeValueAsString(dependencies)).param("send",noticeUnavailable?"NOT_SENT":"SENT").param("id",claim.execution()).update();
                if(changed!=1)throw error(CommonErrorCode.STATE_CONFLICT);
            });
            sent=!noticeUnavailable;
            timing.mark("checkMs");
            var result=new LinkedHashMap<String,Object>(noticeUnavailable ? Map.of(
                "text","공고 입력은 확정됐지만 현재 사용할 수 있는 본문 근거가 준비됐는지는 확인되지 않았습니다. 파싱·근거 저장 상태를 확인한 뒤 다시 질문해 주세요. 이는 공고 내용이 없다는 뜻이 아닙니다.",
                "evidence",List.of(),"references",List.of(),"model",ChatPolicy.MODEL,"evidenceReadiness","UNAVAILABLE","usage",Map.of("inputTokens",0,"outputTokens",0)) :
                (trial ? provider.answerTrial(content,(String)claim.conversation().get("conversation_type"),selected,history,toolResults,reservation(claim)) : provider.answer(content,(String)claim.conversation().get("conversation_type"),selected,history,toolResults)));
            timing.mark("llmMs");
            result.put("toolOutcomes",toolResults);
            result.put("toolDependencies",new ArrayList<>(historyTools.values()));
            if(hasLookup(result))result.put("lookupObservedAt",java.time.Instant.now().toString());
            returned=true;
            if(trial && !validUsage(result.get("usage"),reservation(claim)))throw error(CommonErrorCode.STATE_CONFLICT);
            // Usage is independent of answer validity and content retention. Never persist provider text here.
            if(result.get("usage") instanceof Map<?,?> usage && usage.get("inputTokens") instanceof Number input && usage.get("outputTokens") instanceof Number output) {
                long actual=Math.addExact(input.longValue(),output.longValue());
                if(input.longValue()<0 || output.longValue()<0)throw error(CommonErrorCode.STATE_CONFLICT);
                tx.executeWithoutResult(t->settle(user,claim,actual));
            }
            ChatPolicy.content((String)result.get("text"),6000);
            if(!ChatPolicy.MODEL.equals(result.get("model")))throw new IllegalArgumentException("MODEL_MISMATCH");
            String text=(String)result.get("text");if(text.contains("http://")||text.contains("https://"))throw new IllegalArgumentException("LINK_NOT_ALLOWED");
            var used=(List<Map<String,Object>>)result.getOrDefault("evidence",List.of());
            if(used.stream().anyMatch(e->!selected.contains(e)))throw new IllegalArgumentException("INVALID_EVIDENCE");
            result.put("grounded",!used.isEmpty());
            var refs=new ArrayList<>((List<Map<String,Object>>)result.getOrDefault("references",List.of()));
            if(refs.stream().anyMatch(r->!"SCREEN".equals(r.get("type"))||!(trial?Set.of("NOTICE_LIST"):ChatPolicy.SCREENS).contains(r.get("route"))))throw new IllegalArgumentException("INVALID_REFERENCE");
            refs.replaceAll(r->Map.of("type","SCREEN","route",r.get("route"),"label",r.get("route")));
            for(var tool:toolResults) if(Set.of("NOTICE_SEARCH","RECOMMENDATION_PREPARATION").contains(tool.get("tool")) && "OK".equals(tool.get("status")))
                for(var notice:(List<Map<String,Object>>)tool.get("items"))refs.add(Map.of("type","NOTICE","id",notice.get("id").toString(),"label",notice.get("title")));
            result.put("references",new ArrayList<>(new LinkedHashSet<>(refs)));
            var saved=tx.execute(status->{
                // BE3 NOTICE invalidation locks opportunity/revision chain before companies.
                // Acquire the same upper locks before owned() and before any revision FK write.
                UUID noticeRevision=claim.conversation().get("opportunity_id")==null?null:sources.noticeRevision(user,(UUID)claim.conversation().get("opportunity_id"));
                if(noticeRevision!=null) {
                    lockNoticeChain(noticeRevision);
                    if(!noticeRevision.equals(sources.noticeRevision(user,(UUID)claim.conversation().get("opportunity_id"))))throw error(CommonErrorCode.STATE_CONFLICT);
                }
                var current=owned(user,id,true);
                if(!"ACTIVE".equals(current.get("conversation_status")))throw error(CommonErrorCode.RESOURCE_NOT_FOUND);
                if(!sources.stillAllowed(user,claim.conversation(),dependencies))throw error(CommonErrorCode.RESOURCE_NOT_FOUND);
                int changed=db.sql("UPDATE ai_chat_executions SET execution_status='COMPLETED',result_json=:result,completed_at=CURRENT_TIMESTAMP WHERE id=:id AND execution_status='RESERVED'")
                    .param("result",json.writeValueAsString(result)).param("id",claim.execution()).update();
                if(changed!=1)throw error(CommonErrorCode.STATE_CONFLICT);
                UUID profileRevision=used.stream().filter(e->"COMPANY_PROFILE".equals(e.get("sourceType")) && e.get("revisionEvidenceIds") instanceof List<?> ids && !ids.isEmpty()).map(e->UUID.fromString((String)e.get("documentId"))).findFirst().orElse(null);
                db.sql("UPDATE ai_messages SET body_text=:text,generation_status='COMPLETED',generated_at=CURRENT_TIMESTAMP,references_json=CAST(:refs AS jsonb),company_profile_revision_id=:profile,opportunity_revision_id=:notice,prompt_version='chat-1',policy_version='chat-1',input_snapshot_json=CAST(:snapshot AS jsonb) WHERE id=:id")
                    .param("text",text).param("refs",json.writeValueAsString(refs)).param("id",claim.assistant())
                    .param("profile",profileRevision,java.sql.Types.OTHER).param("notice",noticeRevision,java.sql.Types.OTHER)
                    .param("snapshot",json.writeValueAsString(Map.of("model",ChatPolicy.MODEL,"sourceIds",selected.stream().map(e->e.get("evidenceId")).toList()))).update();
                int order=0;
                for(var evidenceUsed:used) {
                    if("NOTICE_DOCUMENT".equals(evidenceUsed.get("sourceType")) && evidenceUsed.containsKey("noticeEvidenceIds")) {
                        for(var part:sources.noticeCitationParts(user,claim.conversation(),evidenceUsed)) {
                            db.sql("INSERT INTO ai_message_evidence_links(ai_message_id,evidence_span_id,company_profile_revision_evidence_id,company_document_id,citation_order,quote_text,location_json) VALUES(:message,:notice,NULL,NULL,:position,:quote,CAST(:location AS jsonb))")
                                .param("message",claim.assistant()).param("notice",part.get("id")).param("position",order++)
                                .param("quote",part.get("quote_text")).param("location",part.get("location")).update();
                        }
                        continue;
                    }
                    List<String> ids="COMPANY_PROFILE".equals(evidenceUsed.get("sourceType")) ? (List<String>)evidenceUsed.getOrDefault("revisionEvidenceIds",List.of()) : List.of((String)evidenceUsed.get("evidenceId"));
                    for(String evidenceId:ids) db.sql("INSERT INTO ai_message_evidence_links(ai_message_id,evidence_span_id,company_profile_revision_evidence_id,company_document_id,citation_order,quote_text,location_json) VALUES(:message,:notice,:profile,:document,:position,:quote,CAST(:location AS jsonb))")
                        .param("message",claim.assistant()).param("notice","NOTICE_DOCUMENT".equals(evidenceUsed.get("sourceType"))?UUID.fromString(evidenceId):null,java.sql.Types.OTHER)
                        .param("profile","COMPANY_PROFILE".equals(evidenceUsed.get("sourceType"))?UUID.fromString(evidenceId):null,java.sql.Types.OTHER)
                        .param("document","COMPANY_DOCUMENT".equals(evidenceUsed.get("sourceType"))?UUID.fromString((String)evidenceUsed.get("documentId")):null,java.sql.Types.OTHER)
                        .param("position",order++).param("quote",ChatEvidencePresentation.evidence(evidenceUsed,json).get("text")).param("location",json.writeValueAsString(evidenceUsed.get("location"))).update();
                }
                return ChatEvidencePresentation.result(result,json);
            });
            timing.mark("saveMs");
            timing.log("COMPLETED");
            return saved;
        } catch(Exception failure) {
            timing.mark("failedAtMs");
            timing.log("FAILED",ChatTiming.reason(failure));
            // AI 서버가 확정적으로 거절한 호출(4xx)은 결과가 정해졌으므로 UNKNOWN이 아니라 FAILED로 닫고 예약을 돌려준다.
            boolean rejected=failure instanceof ChatProviderRejected;
            fail(claim,rejected||!sent||returned?"FAILED":"UNKNOWN",rejected);
            throw error(CommonErrorCode.EXTERNAL_API_UNAVAILABLE);
        }
    }
    private void lockNoticeChain(UUID revision) {
        // Match fn_be3_lock_revision_chain ordering without requiring another runtime EXECUTE grant.
        String chain="WITH RECURSIVE chain AS (SELECT id,parent_opportunity_revision_id FROM opportunity_revision WHERE id=:id UNION SELECT r.id,r.parent_opportunity_revision_id FROM opportunity_revision r JOIN chain c ON c.parent_opportunity_revision_id=r.id) ";
        db.sql(chain+"SELECT o.id FROM opportunity o WHERE o.id IN (SELECT r.opportunity_id FROM opportunity_revision r JOIN chain c ON c.id=r.id) ORDER BY o.id FOR SHARE OF o").param("id",revision).query(UUID.class).list();
        var locked=db.sql(chain+"SELECT r.id FROM opportunity_revision r JOIN chain c ON c.id=r.id ORDER BY r.opportunity_id,r.revision_no FOR SHARE OF r").param("id",revision).query(UUID.class).list();
        if(!locked.contains(revision))throw error(CommonErrorCode.RESOURCE_NOT_FOUND);
    }
    private long reservation(Claim claim) {
        return db.sql("SELECT reservation_units FROM ai_chat_executions WHERE id=:id").param("id",claim.execution()).query(Long.class).single();
    }
    private boolean validUsage(Object raw,long limit) {
        if(!(raw instanceof Map<?,?> usage))return false;
        Object input=usage.get("inputTokens"),output=usage.get("outputTokens");
        if(!(input instanceof Integer || input instanceof Long) || !(output instanceof Integer || output instanceof Long))return false;
        long a=((Number)input).longValue(),b=((Number)output).longValue();
        return a>=0 && b>=0 && a<=limit && b<=limit-a;
    }
    private void settle(UUID user,Claim claim,long actual) {
        // Lock conversation before execution/budgets, even when the content tombstone makes owned() unavailable.
        db.sql("SELECT id FROM ai_conversations WHERE id=:id FOR UPDATE").param("id",claim.conversation().get("id")).query(UUID.class).single();
        var charged=db.sql("SELECT charged_units FROM ai_chat_executions WHERE id=:id FOR UPDATE").param("id",claim.execution()).query().singleRow();
        if(charged.get("charged_units")!=null)return;
        long previous=db.sql("SELECT COALESCE(charged_units,reservation_units) FROM ai_chat_executions WHERE id=:id FOR UPDATE").param("id",claim.execution()).query(Long.class).single();
        if(actual<0 || ChatAccess.trial(claim.conversation()) && actual>previous)throw error(CommonErrorCode.STATE_CONFLICT);
        var day=db.sql("SELECT budget_day FROM ai_chat_executions WHERE id=:id").param("id",claim.execution()).query(java.time.LocalDate.class).single();
        db.sql("UPDATE ai_chat_executions SET charged_units=:used WHERE id=:id").param("used",actual).param("id",claim.execution()).update();
        if(ChatAccess.trial(claim.conversation())) {new ChatTrialBudget(db).release(user,previous-actual);return;}
        for(String key:List.of("company:"+claim.conversation().get("company_id"),"user:"+user))
            db.sql("UPDATE ai_chat_budgets SET reserved_units=reserved_units-:released WHERE budget_key=:key AND budget_day=:day")
                .param("released",previous-actual).param("key",key).param("day",day).update();
    }
    public void fail(Claim claim,String state) { fail(claim,state,false); }
    /** @param release 보낸 호출이라도 확정 거절이면 예약을 돌려준다(사용량 0으로 정산) */
    void fail(Claim claim,String state,boolean release) {
        tx.executeWithoutResult(t->{
            UUID conversation=db.sql("SELECT conversation_id FROM ai_chat_executions WHERE id=:id").param("id",claim.execution()).query(UUID.class).single();
            var c=db.sql("SELECT * FROM ai_conversations WHERE id=:id FOR UPDATE").param("id",conversation).query().singleRow();
            var call=db.sql("SELECT * FROM ai_chat_executions WHERE id=:id FOR UPDATE").param("id",claim.execution()).query().singleRow();
            if(!"RESERVED".equals(call.get("execution_status")))return;
            boolean unsent=Set.of("PREPARED","PREPARING","NOT_SENT").contains(call.get("send_state"));
            String next=unsent?state:("CANCELLED".equals(state)?"UNKNOWN":state);
            if(unsent || release)settle((UUID)c.get("owner_user_id"),new Claim(claim.execution(),claim.assistant(),false,next,c,Map.of()),0);
            db.sql("UPDATE ai_chat_executions SET execution_status=:state,completed_at=CURRENT_TIMESTAMP,send_state=CASE WHEN :unsent THEN 'NOT_SENT' ELSE send_state END WHERE id=:id")
                .param("state",next).param("unsent",unsent).param("id",claim.execution()).update();
            db.sql("UPDATE ai_messages SET generation_status=:state WHERE id=:id")
                .param("state","CANCELLED".equals(next)?"CANCELLED":"FAILED").param("id",claim.assistant()).update();
        });
    }
    public void cancel(UUID user,UUID id,UUID key) {
        tx.executeWithoutResult(s->{
            owned(user,id,true);
            var call=db.sql("SELECT * FROM ai_chat_executions WHERE conversation_id=:id AND client_message_id=:key").param("id",id).param("key",key).query().listOfRows().stream().findFirst()
                .orElseThrow(()->error(CommonErrorCode.RESOURCE_NOT_FOUND));
            fail(new Claim((UUID)call.get("id"),(UUID)call.get("assistant_message_id"),false,"CANCELLED",Map.of(),Map.of()),"CANCELLED");
        });
    }
    private void expire(UUID id) {
        tx.executeWithoutResult(t->{
            db.sql("SELECT id FROM ai_conversations WHERE id=:id FOR UPDATE").param("id",id).query(UUID.class).optional();
            var calls=db.sql("SELECT id,assistant_message_id FROM ai_chat_executions WHERE conversation_id=:id AND execution_status='RESERVED' AND created_at<CURRENT_TIMESTAMP-INTERVAL '2 minutes'")
                .param("id",id).query().listOfRows();
            for(var c:calls)fail(new Claim((UUID)c.get("id"),(UUID)c.get("assistant_message_id"),false,"UNKNOWN",Map.of(),Map.of()),"UNKNOWN");
        });
    }
    /** Linearize bounded in-memory admission with purge. Socket I/O occurs only after this TX commits.
     * Data admitted before purge can arrive later; an already handed-off response cannot be recalled. */
    public boolean admitDelivery(UUID user,UUID conversation,UUID assistant,ConversationDeliveryQueue queue,List<Map<String,Object>> requests) {
        try {
            if(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("delivery admission must own its transaction");
            boolean admitted=Boolean.TRUE.equals(tx.execute(t->{ownedRead(user,conversation);var result=delivery(user,conversation,assistant);if(result.isEmpty())return false;queue.admit(assistant,result,requests);return true;}));
            if(!admitted)queue.discard();
            return admitted;
        } catch(RuntimeException failure) {queue.discard();throw failure;}
    }
}
