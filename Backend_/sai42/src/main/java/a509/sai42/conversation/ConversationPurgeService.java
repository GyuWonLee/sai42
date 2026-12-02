package a509.sai42.conversation;

import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.*;

/** Trusted BE1 internal policy boundary. No controller, no caller-supplied HTTP scope.
 * Caller owns policy/authentication and a transaction; failures roll the entire cleanup back.
 */
@Service
public class ConversationPurgeService {
    private final JdbcClient db;
    public ConversationPurgeService(JdbcClient db) {this.db=db;}
    public record Result(int conversations,int messages,int executions,int citations,int requests,int responses) {}
    @Transactional(propagation=Propagation.MANDATORY)
    public Result purgeUserConversations(UUID user) {
        Objects.requireNonNull(user);
        db.sql("SELECT id FROM users WHERE id=:id FOR UPDATE").param("id",user).query(UUID.class).optional();
        return purge("owner_user_id",user);
    }
    @Transactional(propagation=Propagation.MANDATORY)
    public Result purgeCompanyConversations(UUID company) {
        Objects.requireNonNull(company);
        db.sql("SELECT id FROM companies WHERE id=:id FOR UPDATE").param("id",company).query(UUID.class).optional();
        return purge("company_id",company);
    }
    private Result purge(String field,UUID scope) {
        // A user cleanup never takes company locks after conversations. Company cleanup never takes user locks.
        var rows=db.sql("SELECT * FROM ai_conversations WHERE "+field+"=:scope AND content_purged_at IS NULL ORDER BY id FOR UPDATE")
            .param("scope",scope).query().listOfRows();
        int messages=0,executions=0,citations=0,requests=0,responses=0;
        for(var c:rows) {
            UUID id=(UUID)c.get("id");
            // Serialize with claim/send/save/settlement. Legacy RESERVED is conservatively possibly sent.
            var calls=db.sql("SELECT * FROM ai_chat_executions WHERE conversation_id=:id ORDER BY id FOR UPDATE").param("id",id).query().listOfRows();
            for(var call:calls) {
                String send=(String)call.get("send_state");
                if(Set.of("PREPARED","PREPARING").contains(send) && call.get("charged_units")==null) {
                    if(ChatAccess.trial(c))new ChatTrialBudget(db).release((UUID)c.get("owner_user_id"),((Number)call.get("reservation_units")).longValue());
                    else for(String key:List.of("company:"+c.get("company_id"),"user:"+c.get("owner_user_id")))
                        db.sql("UPDATE ai_chat_budgets SET reserved_units=reserved_units-:units WHERE budget_key=:key AND budget_day=:day")
                            .param("units",call.get("reservation_units")).param("key",key).param("day",call.get("budget_day")).update();
                    db.sql("UPDATE ai_chat_executions SET charged_units=0,send_state='NOT_SENT' WHERE id=:id").param("id",call.get("id")).update();
                }
            }
            executions+=db.sql("UPDATE ai_chat_executions SET source_snapshot_json=NULL,result_json=NULL,execution_status=CASE WHEN execution_status='RESERVED' THEN CASE WHEN send_state='NOT_SENT' THEN 'CANCELLED' ELSE 'UNKNOWN' END ELSE execution_status END,completed_at=COALESCE(completed_at,CURRENT_TIMESTAMP) WHERE conversation_id=:id").param("id",id).update();
            String messageIds="SELECT id FROM ai_messages WHERE ai_conversation_id=:id";
            responses+=db.sql("DELETE FROM information_request_responses WHERE information_request_id IN (SELECT id FROM information_requests WHERE ai_message_id IN ("+messageIds+"))").param("id",id).update();
            requests+=db.sql("DELETE FROM information_requests WHERE ai_message_id IN ("+messageIds+")").param("id",id).update();
            citations+=db.sql("DELETE FROM ai_message_evidence_links WHERE ai_message_id IN ("+messageIds+")").param("id",id).update();
            messages+=db.sql("UPDATE ai_messages SET body_text='',input_snapshot_json=NULL,references_json=NULL,request_hash=NULL,analysis_id=NULL,opportunity_revision_id=NULL,company_profile_revision_id=NULL,generation_status=CASE WHEN generation_status='STREAMING' THEN 'CANCELLED' ELSE generation_status END WHERE ai_conversation_id=:id").param("id",id).update();
            db.sql("UPDATE ai_conversations SET title=NULL,conversation_status='CLOSED',content_purged_at=CURRENT_TIMESTAMP WHERE id=:id").param("id",id).update();
        }
        return new Result(rows.size(),messages,executions,citations,requests,responses);
    }
}
