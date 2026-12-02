package a509.sai42.analysis.llm.persistence;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
/** Private mandatory wire journal for all paid stages. Never implement as ordinary logging.
 * Bodies must already meet the caller's approved minimization/masking policy before transmission.
 * The request SHA hashes the UTF-8 JSON actually sent, not a later masked copy.
 */
public interface AssessmentWireStore {
    void beforeSend(UUID requestId, String exactBody, String sha256);
    /** Store BEFORE any provider envelope/content parsing, including non-2xx bodies. */
    void received(UUID requestId, int status, String body);

    /** Byte-aware stores override this to retain invalid UTF-8 envelopes as well. */
    default void receivedBytes(UUID requestId, int status, byte[] body) {
        received(requestId, status, decodeBody(body));
    }

    static String decodeBody(byte[] body) {
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString();
        } catch (CharacterCodingException ex) {
            throw new IllegalArgumentException("Provider envelope is not UTF-8", ex);
        }
    }
}
