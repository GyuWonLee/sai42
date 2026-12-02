package a509.sai42.common.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

class ReadyOutboxContractTest {
    private final JsonMapper json = new JsonMapper();
    private final UUID versionId = UUID.randomUUID();
    private final UUID transitionId = UUID.randomUUID();

    @Test
    void legacyRequestOmitsReadyAndReadyRequestRoundTrips() {
        var legacy = new ReanalysisRequest(UUID.randomUUID(), null, "PUBLIC_ONLY", "NOTICE_VERSION_CREATED",
            "ADDED", new ReanalysisRequest.ChangedResource("NOTICE_VERSION", versionId.toString(), 1L),
            new ReanalysisRequest.SourceVersions(null, versionId, 1L), List.of(UUID.randomUUID()), Instant.EPOCH);
        assertThat(json.readTree(json.writeValueAsString(legacy)).has("ready")).isFalse();

        var request = request(ready(), versionId);
        var encoded = json.writeValueAsString(request);
        assertThat(json.readTree(encoded).path("ready").path("transition").path("seq").asLong()).isEqualTo(4);
        assertThat(json.readValue(encoded, ReanalysisRequest.class)).isEqualTo(request);
    }

    @Test
    void readyRequiresConsistentIdentifiersAndACompletePayload() {
        assertThatThrownBy(() -> request(null, versionId)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> request(ready(), UUID.randomUUID())).isInstanceOf(IllegalArgumentException.class);
        var ready = ready();
        assertThatThrownBy(() -> new ReanalysisRequest.Ready(UUID.randomUUID(), ready.transition(), ready.bundle()))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void onlyStaleAndObservedDeliveriesCanOmitTheJobId() {
        assertThat(new OutboxDelivery(null, "STALE_IGNORED").analysisJobId()).isNull();
        assertThat(new OutboxDelivery(null, "OBSERVED").analysisJobId()).isNull();
        assertThatThrownBy(() -> new OutboxDelivery(null, "CREATED")).isInstanceOf(NullPointerException.class);
    }

    private ReanalysisRequest request(ReanalysisRequest.Ready ready, UUID sourceVersionId) {
        return new ReanalysisRequest(UUID.randomUUID(), null, "PUBLIC_ONLY", "NOTICE_VERSION_READY",
            "MODIFIED", new ReanalysisRequest.ChangedResource("NOTICE_VERSION", versionId.toString(), 1L),
            new ReanalysisRequest.SourceVersions(null, sourceVersionId, 1L), List.of(UUID.randomUUID()),
            Instant.EPOCH, ready);
    }

    private ReanalysisRequest.Ready ready() {
        return new ReanalysisRequest.Ready(transitionId,
            new ReanalysisRequest.Transition(transitionId, 4, UUID.randomUUID()),
            new ReanalysisRequest.Bundle(UUID.randomUUID(), 2));
    }
}
