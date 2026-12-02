package a509.sai42.conversation;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Set;
import java.util.regex.Pattern;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;

final class ChatPolicy {
    static final String MODEL = "gpt-6-luna";
    static final Set<String> SCREENS = Set.of("COMPANY_PROFILE", "DOCUMENTS", "NOTICE_LIST", "RECOMMENDATIONS");
    static final Pattern SECRET = Pattern.compile("(?i)(bearer\\s+\\S+|sk-[\\w-]{8,}|(?:password|api[_-]?key|secret|token|비밀번호|비밀키|인증키|주민등록번호)\\s*[:=]\\s*\\S+|\\b\\d{6}-[1-4]\\d{6}\\b|X-Amz-(?:Signature|Credential)=|AWSAccessKeyId=)");
    static String content(String value, int max) {
        if (value == null || value.isBlank() || value.length() > max || SECRET.matcher(value).find())
            throw new BusinessException(CommonErrorCode.VALIDATION_ERROR);
        return value;
    }
    static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception e) { throw new IllegalStateException("SHA-256 unavailable"); }
    }
}
