package a509.sai42.reanalysis.api;

import java.util.List;
import java.util.UUID;

import tools.jackson.databind.JsonNode;

/** BE2 compares the current published version with the latest draft for the requested notice or application unit. */
public interface NoticeDraftChangeSource {
    Comparison compare(UUID noticeId);

    record Comparison(UUID publishedVersionId, UUID draftVersionId, List<FieldChange> fields,
                      List<DocumentChange> documents, boolean documentsComparable) {
        public Comparison {
            fields = List.copyOf(fields);
            documents = List.copyOf(documents);
        }
    }

    record FieldChange(String itemId, String label, JsonNode before, JsonNode after) {}

    enum Change { ADDED, REMOVED, REPLACED }

    record DocumentChange(Change change, String sourceDocumentKey, String role, String beforeHash, String afterHash) {}
}
