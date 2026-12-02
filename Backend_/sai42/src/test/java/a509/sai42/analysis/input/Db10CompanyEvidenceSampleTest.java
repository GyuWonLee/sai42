package a509.sai42.analysis.input;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.company.api.*;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class Db10CompanyEvidenceSampleTest {
    private static final Pattern ALIAS = Pattern.compile("\"((?:company|revision|evidence|record|item|id)-[0-9]+)\"");
    private final JsonMapper json = new JsonMapper();

    private JsonNode sample(String id) throws Exception {
        try (var in = getClass().getResourceAsStream("/analysis/db10/company-evidence-samples.json")) {
            var node = json.readTree(in).get(id);
            String namespace = Integer.parseInt(id) <= 9 ? "normal" : id;
            return json.readTree(ALIAS.matcher(node.toString()).replaceAll(match -> Matcher.quoteReplacement(
                "\"" + UUID.nameUUIDFromBytes((namespace + ":" + match.group(1)).getBytes(StandardCharsets.UTF_8)) + "\"")));
        }
    }

    @Test void decodesBothBasesAndSeparatesBlockedAndMissingFromUsableEvidence() throws Exception {
        var service = mock(CompanyProfileQueryService.class);
        var assembler = new CompanyAnalysisInputAssembler(service);
        for (var ids : List.of(List.of("01","02"), List.of("03","04"))) {
            var profile = json.treeToValue(sample(ids.getFirst()).get("response"), CompanyProfileSnapshot.class);
            var performance = json.treeToValue(sample(ids.getLast()).get("response"), PerformanceSnapshot.class);
            var company = profile.companyId();
            var basis = profile.dataBasis();
            var revision = profile.revisionId();
            when(service.findProfile(company,basis,revision)).thenReturn(java.util.Optional.of(profile));
            when(service.findPerformanceSnapshot(company,basis,revision)).thenReturn(java.util.Optional.of(performance));
            when(service.findEvidenceAvailability(eq(company),eq(basis),eq(revision),anyList()))
                .thenAnswer(call -> call.<List<UUID>>getArgument(3).stream()
                    .map(id -> new EvidenceAvailability(id,EvidenceAvailability.Status.AVAILABLE,
                        EvidenceAvailability.SourceStatus.AVAILABLE,null)).toList());
            // 근거 고정 본문(BE1 11-08): 표본 근거마다 공공 원천 본문, 받은 canonicalText 그대로 sha256
            when(service.findRevisionEvidence(eq(company),eq(basis),eq(revision),anyList()))
                .thenAnswer(call -> call.<List<UUID>>getArgument(3).stream().map(id -> {
                    String text = "companyName\n{}\n\"fixture\"";
                    return new a509.sai42.company.api.RevisionEvidence(id, a509.sai42.company.api.RevisionEvidence.Status.FOUND,
                        new a509.sai42.company.api.RevisionEvidence.Content("OTHER", "fixture", "companyName", java.util.Map.of(), "fixture",
                            text, FixedRevisionEvidence.sha256(text), new a509.sai42.company.api.RevisionEvidence.Source(
                                a509.sai42.company.api.RevisionEvidence.Kind.PUBLIC_SOURCE, "FSC_CORP_OUTLINE", java.time.Instant.EPOCH,
                                null, null, null, null, null)));
                }).toList());
            var assembled = assembler.assemble(company,basis,revision,profile.profileVersion());
            assertEquals(profile, assembled.profile());
            assertEquals(assembled.usableEvidenceIds(), assembled.evidenceTexts().keySet());
        }
        for (String id : List.of("05","06","07","08","09")) {
            var envelope = sample(id);
            var call = envelope.get("call");
            var company = UUID.fromString(call.get("companyId").asString());
            var revision = UUID.fromString(call.get("revisionId").asString());
            var basis = DataBasis.valueOf(call.get("dataBasis").asString());
            var responses = json.treeToValue(envelope.get("response"), EvidenceAvailability[].class);
            var ids = java.util.Arrays.stream(responses).map(EvidenceAvailability::revisionEvidenceId).toList();
            doReturn(List.of(responses)).when(service)
                .findEvidenceAvailability(company,basis,revision,ids.stream().sorted().toList());
            assertEquals(java.util.Arrays.stream(responses).filter(EvidenceAvailability::usable)
                .map(EvidenceAvailability::revisionEvidenceId).collect(java.util.stream.Collectors.toSet()),
                assembler.usableEvidence(company,basis,revision,Set.copyOf(ids)));
            doThrow(new QueryTimeoutException("fixture timeout")).when(service)
                .findEvidenceAvailability(company,basis,revision,ids.stream().sorted().toList());
            assertThrows(QueryTimeoutException.class, () -> assembler.usableEvidence(company,basis,revision,Set.copyOf(ids)));
        }
    }

    @Test void selectsTheFrozenEmployeeRepresentativeIncludingZero() throws Exception {
        String[] ids = {"16","17","18","19"};
        Long[] expected = {0L,38L,null,68L};
        for (int i=0; i<ids.length; i++) {
            var profile = json.treeToValue(sample(ids[i]).get("response"), CompanyProfileSnapshot.class);
            var performance = new PerformanceSnapshot(profile.companyId(),profile.dataBasis(),profile.revisionId(),
                profile.profileVersion(),profile.basisAt(),List.of(),List.of());
            var evidence = profile.items().stream().flatMap(item -> item.evidenceIds().stream())
                .collect(java.util.stream.Collectors.toSet());
            assertEquals(expected[i],new PersonnelCountSelector().select(
                new CompanyAnalysisInputAssembler.Input(profile,performance,evidence)).count());
        }
    }
}
