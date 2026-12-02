package a509.sai42.recommendation.pagination;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.stereotype.Component;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.exception.*;
import a509.sai42.recommendation.service.RecommendationRankingPolicy.Key;
@Component
public class RecommendationCursorCodec {
    public record Scope(UUID companyId,DataBasis basis,long interestVersion,String filterKey) {}
    public String encode(Scope scope,Key key) {
        String raw = String.join("|", "2", scope.companyId().toString(), scope.basis().name(),
            Long.toString(scope.interestVersion()), scope.filterKey(), key.officialScore()==null?"~":key.officialScore().toPlainString(),
            key.bonusScore().toPlainString(), key.noticeId().toString());
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }
    public Key decode(String cursor,Scope scope) {
        if(cursor==null) return null;
        try {
            if(cursor.isBlank() || cursor.length()>2048) throw new IllegalArgumentException();
            String[] p=new String(Base64.getUrlDecoder().decode(cursor),StandardCharsets.UTF_8).split("\\|",-1);
            if(p.length!=8 || !p[0].equals("2") || !p[1].equals(scope.companyId().toString()) || !p[2].equals(scope.basis().name())
                || !p[3].equals(Long.toString(scope.interestVersion())) || !p[4].equals(scope.filterKey())) throw new IllegalArgumentException();
            UUID id = UUID.fromString(p[7]);
            if (!id.toString().equals(p[7])) throw new IllegalArgumentException();
            return new Key("~".equals(p[5])?null:decimal(p[5]), decimal(p[6]), id);
        } catch(RuntimeException ex) { throw new BusinessException(CommonErrorCode.INVALID_REQUEST); }
    }

    private BigDecimal decimal(String value) {
        if (!value.matches("[0-9]+(?:\\.[0-9]+)?")) throw new IllegalArgumentException();
        return new BigDecimal(value);
    }
}
