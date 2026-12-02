package a509.sai42.conversation;

import java.util.*;

public interface ChatProvider {
    Map<String,Object> answer(String content, String type, List<Map<String,Object>> evidence, List<Map<String,Object>> history);
    default Map<String,Object> answer(String content,String type,List<Map<String,Object>> evidence,List<Map<String,Object>> history,List<Map<String,Object>> tools) {
        return answer(content,type,evidence,history);
    }
    default Map<String,Object> answerTrial(String content,String type,List<Map<String,Object>> evidence,List<Map<String,Object>> history,List<Map<String,Object>> tools,long tokenBudget) {
        throw new IllegalStateException("PUBLIC_TRIAL_PROVIDER_NOT_SUPPORTED");
    }
}
