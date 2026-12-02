package a509.sai42.conversation;

import java.util.UUID;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import a509.sai42.common.exception.*;

/** User lifetime counter, shared across companies/rooms/days. Caller owns transaction. */
final class ChatTrialBudget {
    static final long LIMIT=20000;
    private final JdbcClient db;
    ChatTrialBudget(JdbcClient db) { this.db=db; }
    Map<String,Object> status(UUID user) {
        var rows=db.sql("SELECT attempts,reserved_units FROM ai_chat_trial_budgets WHERE user_id=:user").param("user",user).query().listOfRows();
        int attempts=rows.isEmpty()?0:((Number)rows.getFirst().get("attempts")).intValue();
        long used=rows.isEmpty()?0:((Number)rows.getFirst().get("reserved_units")).longValue();
        var calls=db.sql("SELECT e.execution_status,e.charged_units FROM ai_chat_executions e JOIN ai_conversations c ON c.id=e.conversation_id WHERE c.owner_user_id=:user AND c.chat_data_basis='PUBLIC_ONLY' AND e.charged_units IS NULL").param("user",user).query().listOfRows();
        boolean busy=calls.stream().anyMatch(c->"RESERVED".equals(c.get("execution_status")));
        boolean uncertain=calls.stream().anyMatch(c->!"RESERVED".equals(c.get("execution_status")));
        String reason=busy?"CHAT_TRIAL_BUSY":uncertain?"CHAT_TRIAL_USAGE_UNCERTAIN":attempts>=5 || LIMIT-used<=1024?"CHAT_TRIAL_EXHAUSTED":"NONE";
        return Map.of("available",reason.equals("NONE"),"blockedReason",reason,"dataBasis","PUBLIC_ONLY","remainingAttempts",5-attempts,"remainingTokens",LIMIT-used,"attemptLimit",5,"tokenLimit",LIMIT,"quotaScope","USER_LIFETIME");
    }
    long reserve(UUID user) {
        db.sql("INSERT INTO ai_chat_trial_budgets(user_id) VALUES(:user) ON CONFLICT DO NOTHING").param("user",user).update();
        var row=db.sql("SELECT attempts,reserved_units FROM ai_chat_trial_budgets WHERE user_id=:user FOR UPDATE").param("user",user).query().singleRow();
        long remaining=LIMIT-((Number)row.get("reserved_units")).longValue();
        String reason=(String)status(user).get("blockedReason");
        if(!"NONE".equals(reason))throw new BusinessException(ChatErrorCode.valueOf(reason));
        db.sql("UPDATE ai_chat_trial_budgets SET attempts=attempts+1,reserved_units=reserved_units+:units WHERE user_id=:user")
            .param("units",remaining).param("user",user).update();
        return remaining;
    }
    void release(UUID user,long units) {
        int changed=db.sql("UPDATE ai_chat_trial_budgets SET reserved_units=reserved_units-:units WHERE user_id=:user AND reserved_units>=:units")
            .param("units",units).param("user",user).update();
        if(changed!=1)throw new BusinessException(CommonErrorCode.STATE_CONFLICT);
    }
}
