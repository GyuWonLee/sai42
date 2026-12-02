package a509.sai42.analysis.llm.api;

import java.util.Objects;

public record ThreeStageAssessmentManifest(AssessmentExecutionManifest.ProviderStage extraction,
                                          AssessmentExecutionManifest assessment, String personnelPolicyVersion) {
    public ThreeStageAssessmentManifest { Objects.requireNonNull(extraction);Objects.requireNonNull(assessment);Objects.requireNonNull(personnelPolicyVersion); }
    public String checksum() { return CanonicalHashing.sha256(this); }
}
