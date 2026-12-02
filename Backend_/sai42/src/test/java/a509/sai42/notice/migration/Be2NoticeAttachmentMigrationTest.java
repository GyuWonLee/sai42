package a509.sai42.notice.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.support.IntegrationTest;

@IntegrationTest
class Be2NoticeAttachmentMigrationTest {
    @Autowired
    JdbcTemplate jdbc;

    @ParameterizedTest
    @ValueSource(strings = {"STANDARD_NOTICE", "SPECIFICATION_ATTACHMENT"})
    void 다운로드_전에도_원천_첨부를_저장하고_나중에_문서를_연결한다(String role) {
        UUID document = MigrationTestRows.insertDocument(jdbc);
        UUID revision = jdbc.queryForObject("SELECT opportunity_revision_id FROM document WHERE id = ?",
            UUID.class, document);
        UUID id = insert(revision, null, role, "item-1", "1", "https://example.com/notice");
        jdbc.update("UPDATE notice_attachment SET document_id = ? WHERE id = ?", document, id);
        assertThat(jdbc.queryForObject("SELECT document_id FROM notice_attachment WHERE id = ?",
            UUID.class, id)).isEqualTo(document);
        assertThatThrownBy(() -> jdbc.update("DELETE FROM document WHERE id = ?", document))
            .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void 같은_버전의_항목은_중복되지_않지만_다른_버전은_허용한다() {
        UUID revision = MigrationTestRows.insertRevision(jdbc);
        insert(revision, null, "STANDARD_NOTICE", "same", "1", "https://example.com/a");
        assertThatThrownBy(() -> insert(revision, null, "STANDARD_NOTICE", "same", "2", "https://example.com/b"))
            .isInstanceOf(DataIntegrityViolationException.class);
        insert(MigrationTestRows.insertRevision(jdbc), null, "STANDARD_NOTICE", "same", "1", "https://example.com/a");
    }

    @Test
    void 없는_공고_버전이나_문서는_참조하지_못한다() {
        UUID revision = MigrationTestRows.insertRevision(jdbc);
        assertThatThrownBy(() -> insert(UUID.randomUUID(), null, "STANDARD_NOTICE", "a", "1", "https://example.com/a"))
            .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("fk_notice_attachment_revision");
        assertThatThrownBy(() -> insert(revision, UUID.randomUUID(), "STANDARD_NOTICE", "b", "1", "https://example.com/a"))
            .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("fk_notice_attachment_document");
    }

    @ParameterizedTest
    @ValueSource(strings = {"UNKNOWN", "standard_notice", ""})
    void 미확정_역할을_임의로_저장하지_않는다(String role) {
        UUID revision = MigrationTestRows.insertRevision(jdbc);
        assertThatThrownBy(() -> insert(revision, null, role, "a", "1", "https://example.com/a"))
            .isInstanceOf(DataIntegrityViolationException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"source_attachment_no", "source_url", "canonical_item_id"})
    void 필수_원천_필드는_공백을_거절한다(String field) {
        UUID revision = MigrationTestRows.insertRevision(jdbc);
        assertThatThrownBy(() -> insert(revision, null, "STANDARD_NOTICE",
            field.equals("canonical_item_id") ? " " : "a",
            field.equals("source_attachment_no") ? " " : "1",
            field.equals("source_url") ? " " : "https://example.com/a"))
            .isInstanceOf(DataIntegrityViolationException.class);
    }

    private UUID insert(UUID revision, UUID document, String role, String item, String number, String url) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
            INSERT INTO notice_attachment(id, opportunity_revision_id, document_id,
                source_attachment_no, attachment_role, source_url, canonical_item_id)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """, id, revision, document, number, role, url, item);
        return id;
    }
}
