import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

/** 3단계 설정 후보. 소유자 인증정보는 기존 이관 컨테이너 안에 둔다.
 * 운영자가 LOGIN 역할 3개를 미리 생성하고 BE3 워커·복구 실행을 OFF로 유지해야 한다.
 * 설정기 3개와 전체 2단계 ACL 검사를 한 트랜잭션으로 실행하며, 하나라도 실패하면 롤백한다.
 */
class Be3Configure {
    static final String LIMITS = "{\"EXTRACTION\":{\"requestMaxBytes\":2097152,\"responseMaxBytes\":524288},"
        + "\"EVIDENCE_SELECTION\":{\"requestMaxBytes\":1048576,\"responseMaxBytes\":262144},"
        + "\"CLASSIFICATION\":{\"requestMaxBytes\":1048576,\"responseMaxBytes\":262144},"
        + "\"PLAN\":{\"requestMaxBytes\":524288,\"responseMaxBytes\":262144},"
        + "\"SCORING\":{\"requestMaxBytes\":1048576,\"responseMaxBytes\":262144},"
        + "\"TASK_MATCH\":{\"requestMaxBytes\":1000000,\"responseMaxBytes\":1048576}}";

    public static void main(String[] args) {
        try {
            configure();
            System.out.println("BE3_PHASE3_CONFIGURED_STAGE2_CHECK_PASSED");
        } catch (Exception error) {
            // JDBC URL·인증정보·SQL 본문·드라이버 예외 메시지는 출력하지 않는다.
            System.err.println("BE3_PHASE3_FAILED" + (error instanceof SQLException sql ? " SQLSTATE="+sql.getSQLState() : ""));
            System.exit(1);
        }
    }

    static void configure() throws Exception {
        String url = System.getenv("PG_JDBC_URL");
        String password = System.getenv("FLYWAY_PASSWORD");
        if (url == null || password == null || url.isBlank() || password.isBlank())
            throw new IllegalStateException("Missing migration configuration");
        
        DriverManager.setLoginTimeout(15);
        try (Connection connection = DriverManager.getConnection(url, "sai42_migrator", password)) {
            connection.setAutoCommit(false);
            try {
                try (var statement = connection.createStatement()) {
                    statement.setQueryTimeout(30);
                    statement.execute("SET LOCAL lock_timeout='3s'");
                    checkAll(statement, "be3-role-attribute-check.sql");
                    checkAll(statement, "be3-phase2-check.sql");
                    statement.execute("SELECT public.sp_configure_be3_runtime_role('sai42_app'::name)");
                    try (var setter = connection.prepareStatement("SELECT public.sp_configure_be3_llm_runtime_roles("
                        + "'sai42_be3_llm_worker'::name,'sai42_be3_llm_recovery'::name,'sai42_be3_llm_cost_approval'::name,?::jsonb)")) {
                        setter.setQueryTimeout(30);
                        setter.setString(1, LIMITS);
                        setter.execute();
                    }
                    statement.execute("SELECT public.sp_configure_be3_item_recovery_role('sai42_be3_llm_recovery'::name)");
                    checkAll(statement, "be3-stage2-check.sql");
                    checkAll(statement, "be1-protection-check.sql");
                    checkAll(statement, "be2-protection-check.sql");
                    checkAll(statement, "be2-boundary-check.sql");
                }
                connection.commit();
            } catch (Exception error) {
                connection.rollback();
                throw error;
            }
        }
    }

    static void checkAll(java.sql.Statement statement, String file) throws Exception {
        int failures = 0;
        try (var result = statement.executeQuery(Files.readString(Path.of("/ops/" + file)))) {
            var metadata = result.getMetaData();
            while (result.next()) {
                failures++;
                StringBuilder row = new StringBuilder(file);
                for (int i=1; i<=metadata.getColumnCount(); i++)
                    row.append(" | ").append(metadata.getColumnLabel(i)).append("=").append(result.getString(i));
                // 고정된 메타데이터 조회 SQL만 사용하며, 실패한 역할·객체·권한 행을 모두 보존한다.
                System.err.println(row);
            }
        }
        if (failures != 0) throw new IllegalStateException("Privilege check failed: " + file);
    }
}
