package a509.sai42.notice.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.support.IntegrationTest;

@IntegrationTest
class Be2SourceOrganizationMigrationTest {
    @Autowired
    JdbcTemplate jdbc;

    @ParameterizedTest
    @ValueSource(strings = {"order_plan_organization", "pre_spec_organization"})
    void 관측_중복은_거절하고_기관_역할은_구분한다(String table) {
        UUID parent = parent(table);
        UUID call = MigrationTestRows.insertApiCall(jdbc);
        insert(table, parent, call, "NOTICE_AGENCY", source(call));
        assertThatThrownBy(() -> insert(table, parent, call, "NOTICE_AGENCY", source(call)))
            .isInstanceOf(DataIntegrityViolationException.class);
        insert(table, parent, call, "DEMAND_AGENCY", source(call));
    }

    @ParameterizedTest
    @ValueSource(strings = {"order_plan_organization", "pre_spec_organization"})
    void 잘못된_JSON과_없는_호출은_거절한다(String table) {
        UUID parent = parent(table);
        UUID call = MigrationTestRows.insertApiCall(jdbc);
        assertThatThrownBy(() -> insert(table, parent, call, "NOTICE_AGENCY", "{}"))
            .isInstanceOf(DataIntegrityViolationException.class);
        UUID missing = UUID.randomUUID();
        assertThatThrownBy(() -> insert(table, parent, missing, "NOTICE_AGENCY", source(missing)))
            .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insert(table, parent, call, "ORDER_AGENCY", source(call)))
            .isInstanceOf(DataIntegrityViolationException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"order_plan_organization", "pre_spec_organization"})
    void 기존_호출_삭제를_막고_필요한_FK만_등록한다(String table) {
        UUID call = MigrationTestRows.insertApiCall(jdbc);
        insert(table, parent(table), call, "NOTICE_AGENCY", source(call));
        assertThatThrownBy(() -> jdbc.update("DELETE FROM api_call WHERE id = ?", call))
            .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.queryForObject("""
            SELECT count(*) FROM pg_constraint
            WHERE conrelid = ?::regclass AND contype = 'f'
            """, Integer.class, table)).isEqualTo(3);
    }

    private UUID parent(String table) {
        UUID id = UUID.randomUUID();
        if (table.equals("order_plan_organization")) {
            return MigrationTestRows.insertOrderPlan(jdbc);
        }
        if (table.equals("pre_spec_organization")) {
            jdbc.update("""
                INSERT INTO pre_spec(id, source_system, registration_no, observation_version, source_refs_json)
                VALUES (?, 'G2B', ?, 1, '[]'::jsonb)
                """, id, id.toString());
        }
        return id;
    }

    private String source(UUID call) {
        return """
            {"schema_version":1,"api_call_id":"%s","record_locator":"/response/body/items/0",
             "source_field_path":"/ntceInsttNm"}
            """.formatted(call);
    }

    private void insert(String table, UUID parent, UUID call, String role, String source) {
        String parentColumn = table.equals("order_plan_organization") ? "order_plan_id" : "pre_spec_id";
        jdbc.update("""
            INSERT INTO %s(id, %s, role, source_organization_name, observation_version,
                api_call_id, record_locator, source_field_path, source_ref_json)
            VALUES (?, ?, ?, '기관', 1, ?, '/response/body/items/0', '/ntceInsttNm', ?::jsonb)
            """.formatted(table, parentColumn), UUID.randomUUID(), parent, role, call, source);
    }
}
