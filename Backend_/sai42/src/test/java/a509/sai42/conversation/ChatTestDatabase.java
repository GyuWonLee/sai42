package a509.sai42.conversation;

import java.util.UUID;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Own disposable PostgreSQL by default; explicit local override writes only fresh schemas. */
final class ChatTestDatabase {
    private static PostgreSQLContainer container;
    private static String url,user,password;
    private ChatTestDatabase() {}
    private static synchronized void initialize() {
        if(url!=null)return;
        String configured=System.getenv("CHAT_TEST_JDBC_URL");
        if(configured!=null && !configured.isBlank()) {
            if(!configured.matches("jdbc:postgresql://(127\\.0\\.0\\.1|localhost):[0-9]+/[a-zA-Z0-9_]+"))
                throw new IllegalArgumentException("CHAT_TEST_JDBC_URL must be an explicit isolated loopback database without URL options");
            url=configured;user=System.getenv().getOrDefault("CHAT_TEST_DB_USER","postgres");password=System.getenv().getOrDefault("CHAT_TEST_DB_PASSWORD","");
        } else {
            container=new PostgreSQLContainer("postgres:16-alpine");container.start();
            url=container.getJdbcUrl();user=container.getUsername();password=container.getPassword();
            Runtime.getRuntime().addShutdownHook(new Thread(()->container.stop()));
        }
    }
    static DriverManagerDataSource newSchema(String prefix) {
        initialize();String schema=prefix+UUID.randomUUID().toString().replace("-","");
        return new DriverManagerDataSource(url+(url.contains("?")?"&":"?")+"currentSchema="+schema,user,password);
    }
}
