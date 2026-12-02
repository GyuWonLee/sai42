package a509.sai42.conversation;

import a509.sai42.common.exception.ErrorCode;
import org.springframework.http.HttpStatus;

public enum ChatErrorCode implements ErrorCode {
    CHAT_DAILY_LIMIT_EXCEEDED("오늘의 대화 이용 한도에 도달했습니다. 다음 날 다시 이용해 주세요."),
    CHAT_TRIAL_EXHAUSTED("공개 데이터 체험 한도에 도달했습니다."),
    CHAT_TRIAL_BUSY("다른 체험 답변을 처리 중입니다."),
    CHAT_TRIAL_USAGE_UNCERTAIN("이전 요청의 사용량 확인이 필요합니다.");
    private final String message;
    ChatErrorCode(String message) { this.message=message; }
    public HttpStatus status() { return HttpStatus.TOO_MANY_REQUESTS; }
    public String code() { return name(); }
    public String message() { return message; }
    public boolean retryable() { return this==CHAT_TRIAL_BUSY; }
}
