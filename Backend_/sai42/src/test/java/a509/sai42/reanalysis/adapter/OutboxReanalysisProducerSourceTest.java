package a509.sai42.reanalysis.adapter;

import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import static org.junit.jupiter.api.Assertions.*;
import a509.sai42.reanalysis.api.ReanalysisRequestCommand.Producer;

/** 11-14: 생산자는 dispatchRequestId(outbox 행 ID)가 있는 테이블로 정한다. 본문에서 추정하지 않는다. */
@Testcontainers
class OutboxReanalysisProducerSourceTest {
    @Container static final PostgreSQLContainer DB=new PostgreSQLContainer("postgres:16-alpine");
    JdbcTemplate jdbc; OutboxReanalysisProducerSource source;
    @BeforeEach void setup() {
        var ds=new DriverManagerDataSource(DB.getJdbcUrl(),DB.getUsername(),DB.getPassword());
        jdbc=new JdbcTemplate(ds); source=new OutboxReanalysisProducerSource(new NamedParameterJdbcTemplate(ds));
        jdbc.execute("DROP TABLE IF EXISTS company_outbox_events, notice_outbox_events");
        jdbc.execute("CREATE TABLE company_outbox_events(id uuid PRIMARY KEY, producer text NOT NULL)");
        jdbc.execute("CREATE TABLE notice_outbox_events(id uuid PRIMARY KEY, producer text NOT NULL)");
    }
    @Test void rowTableDecidesTheProducer() {
        UUID company=UUID.randomUUID(),notice=UUID.randomUUID();
        jdbc.update("INSERT INTO company_outbox_events VALUES(?,'BE1')",company);
        jdbc.update("INSERT INTO notice_outbox_events VALUES(?,'BE2')",notice);
        assertEquals(Producer.BE1,source.producer(company));
        assertEquals(Producer.BE2,source.producer(notice));
    }
    @Test void unknownAmbiguousOrMismatchedProvenanceIsRejected() {
        assertThrows(IllegalStateException.class,()->source.producer(UUID.randomUUID()));
        UUID both=UUID.randomUUID();
        jdbc.update("INSERT INTO company_outbox_events VALUES(?,'BE1')",both);
        jdbc.update("INSERT INTO notice_outbox_events VALUES(?,'BE2')",both);
        assertThrows(IllegalStateException.class,()->source.producer(both));
        UUID mismatched=UUID.randomUUID();
        jdbc.update("INSERT INTO company_outbox_events VALUES(?,'BE2')",mismatched);
        assertThrows(IllegalStateException.class,()->source.producer(mismatched));
        assertThrows(IllegalArgumentException.class,()->source.producer(null));
    }
}
