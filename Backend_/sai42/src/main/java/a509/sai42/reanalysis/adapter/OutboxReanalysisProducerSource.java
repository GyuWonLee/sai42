package a509.sai42.reanalysis.adapter;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import a509.sai42.reanalysis.api.ReanalysisRequestCommand.Producer;

/**
 * 재분석 요청의 생산자를 outbox 행에서 찾는다(11-14, 접수 Gateway를 켜면 앱이 뜨지 않던 빈 누락 수정).
 * {@code dispatchRequestId}는 outbox 행 ID(10.3·10.4)이므로, 그 행이 BE1 138({@code company_outbox_events})에 있으면 BE1,
 * BE2 139({@code notice_outbox_events})에 있으면 BE2다. 본문 값으로 추정하지 않는다. 행의 {@code producer} 칸도 같은 값이어야 하며,
 * 어느 쪽에도 없거나 양쪽에 있거나 칸이 맞지 않으면 접수하지 않는다(일반 실패, 미준비 아님).
 */
@Component
public class OutboxReanalysisProducerSource implements ReanalysisProducerSource {
    private final NamedParameterJdbcTemplate jdbc;
    public OutboxReanalysisProducerSource(NamedParameterJdbcTemplate jdbc) { this.jdbc=jdbc; }
    @Override
    public Producer producer(UUID dispatchRequestId) {
        if(dispatchRequestId==null) throw new IllegalArgumentException("dispatchRequestId required");
        List<Map<String,Object>> found=jdbc.queryForList("""
            SELECT 'BE1' AS source, producer::text AS producer FROM company_outbox_events WHERE id=:id
            UNION ALL
            SELECT 'BE2', producer::text FROM notice_outbox_events WHERE id=:id
            """,Map.of("id",dispatchRequestId));
        if(found.size()!=1) throw new IllegalStateException("Dispatch provenance is unknown or ambiguous: rows="+found.size());
        String source=(String)found.getFirst().get("source");
        if(!source.equals(found.getFirst().get("producer")))
            throw new IllegalStateException("Outbox producer does not match its table: "+source);
        return Producer.valueOf(source);
    }
}
