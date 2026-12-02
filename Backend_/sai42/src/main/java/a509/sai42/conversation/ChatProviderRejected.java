package a509.sai42.conversation;

/**
 * AI 서버가 답변을 확정적으로 거절했다(4xx). 응답을 받았으므로 결과가 불확실(UNKNOWN)한 호출과 구분한다.
 * 코드는 AI 서버 응답의 대문자 코드만 받고, 그 밖의 본문 내용은 담지 않는다.
 */
final class ChatProviderRejected extends IllegalStateException {
    private final int status;
    private final String code;
    ChatProviderRejected(int status,String code) {
        super("CHAT_AI_REJECTED");
        this.status=status;
        this.code=code!=null && code.matches("[A-Z][A-Z0-9_]{1,63}")?code:"UNSPECIFIED";
    }
    int status() { return status; }
    String code() { return code; }
    /** 로그용 사유: 예) AI_422_CONTENT_RESTRICTED */
    String reason() { return "AI_"+status+"_"+code; }
}
