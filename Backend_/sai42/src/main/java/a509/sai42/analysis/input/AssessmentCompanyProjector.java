package a509.sai42.analysis.input;

import java.util.*;
import a509.sai42.analysis.llm.api.CanonicalHashing;

/** Whitelisted projection after the existing frozen-input and current-evidence checks. */
public final class AssessmentCompanyProjector {
    private static final Set<String> FIELDS = Set.of("companyName", "establishedDate", "businessStatus",
        "headquartersRegion", "procurementRegistration", "sanctionStatus", "industryCodes", "supplyProducts",
        "patents", "patentCandidates");
    public record Projection(UUID companyId, UUID revisionId, long profileVersion, String profileHash,
                             PersonnelCountSelector.Selection personnel, String json, String sha256) {}
    public Projection project(CompanyAnalysisInputAssembler.Input input) {
        var profile = input.profile();
        var personnel = new PersonnelCountSelector().select(input);
        List<Object> items = new ArrayList<>();
        for (var item : profile.items()) {
            if (!FIELDS.contains(item.field())) continue;
            boolean candidate = "patentCandidates".equals(item.field()) && "CANDIDATE".equals(item.verificationStatus());
            if (!candidate && (item.evidenceIds().isEmpty() || !input.usableEvidenceIds().containsAll(item.evidenceIds()))) continue;
            // Preserve status/scope: UNVERIFIED, CONFLICT and candidates are not confirmed capabilities.
            items.add(item);
        }
        var records = input.performance().records().stream()
            .filter(record -> !record.evidenceIds().isEmpty() && input.usableEvidenceIds().containsAll(record.evidenceIds())).toList();
        Map<String, Object> json = new TreeMap<>();
        json.put("companyId", profile.companyId()); json.put("dataBasis", profile.dataBasis());
        json.put("revisionId", profile.revisionId()); json.put("profileVersion", profile.profileVersion());
        json.put("profileHash", profile.profileHash()); json.put("basisAt", profile.basisAt());
        json.put("profileFieldsVersion", profile.profileFieldsVersion());
        json.put("items", items); json.put("records", records); json.put("personnelAssessment", personnel);
        json.put("sourceCoverage", input.performance().sourceCoverage()); json.put("missingFields", profile.missingFields());
        json.put("missingInformation", profile.missingInformation());
        String text = CanonicalHashing.canonicalJson(json);
        return new Projection(profile.companyId(), profile.revisionId(), profile.profileVersion(), profile.profileHash(), personnel,
            text, a509.sai42.common.idempotency.RequestHasher.sha256(text));
    }
}
