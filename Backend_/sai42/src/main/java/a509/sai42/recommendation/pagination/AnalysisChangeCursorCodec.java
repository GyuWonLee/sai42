package a509.sai42.recommendation.pagination;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import org.springframework.stereotype.Component;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;

/** Scope is bound to the cursor; authorization is still performed on every request. */
@Component
public class AnalysisChangeCursorCodec {
    public record Position(Instant occurredAt, String eventId) {}
    public String encode(UUID company, UUID notice, Position position) {
        String value = "1|" + company + "|" + notice + "|COMPANY_SHARED|"
            + position.occurredAt() + "|" + position.eventId();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }
    public Position decode(String cursor, UUID company, UUID notice) {
        if (cursor == null) return null;
        try {
            if (cursor.isBlank() || cursor.length() > 1024) throw new IllegalArgumentException();
            String[] parts = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split("\\|", -1);
            if (parts.length != 6 || !parts[0].equals("1") || !parts[1].equals(company.toString())
                || !parts[2].equals(notice.toString()) || !parts[3].equals("COMPANY_SHARED")) {
                throw new IllegalArgumentException();
            }
            if (!parts[5].matches("(?:publication|failure):[0-9a-f-]{36}|invalidation:[0-9a-f-]{36}:[0-9a-f-]{36}")) {
                throw new IllegalArgumentException();
            }
            String[] ids = parts[5].split(":");
            for (int i = 1; i < ids.length; i++) {
                if (!UUID.fromString(ids[i]).toString().equals(ids[i])) throw new IllegalArgumentException();
            }
            return new Position(Instant.parse(parts[4]), parts[5]);
        } catch (IllegalArgumentException | java.time.DateTimeException ex) {
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        }
    }
}
