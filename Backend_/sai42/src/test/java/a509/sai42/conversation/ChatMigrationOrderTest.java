package a509.sai42.conversation;

import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.MigrationState;

/** Tests application order, not permission to rename an already deployed migration. */
class ChatMigrationOrderTest {
    static final String CHAT_FILE="V202611071300_01__add_chat_execution_ledger.sql";
    static final String CHAT_VERSION="202611071300.01";
    @TempDir Path baseline;
    @Test void pre_chat_database_upgrades_in_order_with_later_migrations() throws Exception {
        Path migrations=Path.of(getClass().getResource("/db/migration").toURI());
        try(var files=Files.list(migrations)) {
            for(Path file:files.filter(p->p.toString().endsWith(".sql") &&
                    MigrationVersion.fromVersion(p.getFileName().toString().substring(1).split("__",2)[0])
                            .compareTo(MigrationVersion.fromVersion(CHAT_VERSION))<0).toList())
                Files.copy(file,baseline.resolve(file.getFileName()));
        }
        var data=ChatTestDatabase.newSchema("chat_upgrade_");String schema=data.getUrl().split("currentSchema=")[1];
        var old=Flyway.configure().dataSource(data).schemas(schema).defaultSchema(schema).locations("filesystem:"+baseline).outOfOrder(false).load();
        assertTrue(old.migrate().migrationsExecuted>0);old.validate();
        assertTrue(MigrationVersion.fromVersion(CHAT_VERSION).compareTo(old.info().current().getVersion())>0);
        var integrated=Flyway.configure().dataSource(data).schemas(schema).defaultSchema(schema).locations("classpath:db/migration").outOfOrder(false).load();
        int pending=integrated.info().pending().length;
        assertTrue(pending>0);
        assertEquals(pending,integrated.migrate().migrationsExecuted);integrated.validate();
        assertChatApplied(integrated);assertEquals(0,integrated.migrate().migrationsExecuted);
    }
    @Test void empty_database_applies_all_including_chat_in_order() {
        var data=ChatTestDatabase.newSchema("chat_empty_");String schema=data.getUrl().split("currentSchema=")[1];
        var flyway=Flyway.configure().dataSource(data).schemas(schema).defaultSchema(schema).locations("classpath:db/migration").outOfOrder(false).load();
        assertTrue(flyway.migrate().migrationsExecuted>0);flyway.validate();assertChatApplied(flyway);
        assertEquals(0,flyway.migrate().migrationsExecuted);
    }
    private static void assertChatApplied(Flyway flyway) {
        var chat=java.util.Arrays.stream(flyway.info().applied())
                .filter(info->MigrationVersion.fromVersion(CHAT_VERSION).equals(info.getVersion())).toList();
        assertEquals(1,chat.size());
        assertEquals(CHAT_FILE,chat.get(0).getScript());
        assertEquals(MigrationState.SUCCESS,chat.get(0).getState());
    }
}
