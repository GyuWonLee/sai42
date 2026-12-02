package a509.sai42.analysis.input;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.*;

import a509.sai42.common.domain.DataBasis;
import a509.sai42.company.api.ProfileItem;

/**
 * Consumes BE1's frozen employeeCount representative; never re-ranks its source candidates.
 * BE1 v6 owns first-occurrence dates and same-day SELF_REPORTED/NPS/G2B tie-breaking.
 * A representative being RESOLVED does not make a member statement publicly verified.
 */
public final class PersonnelCountSelector {
    public static final String VERSION = "personnel-count-v2";
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    public enum Source { NPS_WORKPLACE, G2B_VENDOR, USER_SUPPLEMENT, NONE }
    public record Selection(Source source, Long count, String countBasis, YearMonth basisMonth,
                            LocalDate effectiveDate, String reason, String policyVersion,
                            String sourceType, String verificationStatus, String countScope, List<UUID> evidenceIds) {
        public Selection {
            Objects.requireNonNull(source); Objects.requireNonNull(reason); Objects.requireNonNull(policyVersion);
            evidenceIds = List.copyOf(evidenceIds);
            if ((source == Source.NONE) != (count == null) || count != null && count < 0)
                throw new IllegalArgumentException("Invalid personnel count selection");
        }
        public boolean usable() { return source != Source.NONE; }
    }

    public Selection select(CompanyAnalysisInputAssembler.Input input) {
        var representatives = input.profile().items("employeeCount").stream()
            .filter(item -> item.scope().isEmpty()).toList();
        if (representatives.size() != 1)
            return unavailable(representatives.isEmpty() ? "PERSONNEL_COUNT_UNAVAILABLE" : "PERSONNEL_REPRESENTATIVE_AMBIGUOUS");
        var item = representatives.getFirst();
        var day = input.profile().basisAt().atZone(KST).toLocalDate();
        if (item.resolutionStatus() != ProfileItem.ResolutionStatus.RESOLVED
            || item.effectiveDate() == null || item.effectiveDate().isAfter(day)
            || item.evidenceIds().isEmpty() || !input.usableEvidenceIds().containsAll(item.evidenceIds())
            || !(item.value() instanceof Map<?, ?> value))
            return unavailable("PERSONNEL_REPRESENTATIVE_UNAVAILABLE");
        Long count = count(value.get("count"));
        if (count == null) return unavailable("PERSONNEL_COUNT_INVALID");
        Source source;
        String scope;
        String basis = Objects.toString(value.get("basis"), "");
        switch (basis) {
            case "NPS_SUBSCRIBER" -> {
                if (!"NPS_WORKPLACE".equals(item.sourceType()) || !publiclyVerified(item))
                    return unavailable("PERSONNEL_SOURCE_INVALID");
                source = Source.NPS_WORKPLACE;
                scope = "ONE_APPROVED_WORKPLACE";
            }
            case "G2B_REGISTERED" -> {
                if (!"G2B_VENDOR".equals(item.sourceType()) || !publiclyVerified(item))
                    return unavailable("PERSONNEL_SOURCE_INVALID");
                source = Source.G2B_VENDOR;
                scope = "G2B_REGISTRATION_SCOPE";
            }
            case "SELF_REPORTED" -> {
                if (input.profile().dataBasis() != DataBasis.COMPANY_SHARED
                    || !Set.of("USER_SUPPLEMENT", "USER_INPUT").contains(item.sourceType())
                    || !Set.of("UNVERIFIED", "MEMBER_CONFIRMED").contains(item.verificationStatus()))
                    return unavailable("PERSONNEL_SOURCE_INVALID");
                source = Source.USER_SUPPLEMENT;
                scope = "MEMBER_DECLARED_SCOPE";
            }
            default -> { return unavailable("PERSONNEL_SOURCE_INVALID"); }
        }
        // effectiveDate is the current number's first occurrence, not the latest NPS observation month.
        // Raw monthly npsSubscriberCount must never override or resurrect the chosen representative.
        return new Selection(source, count, basis, null, item.effectiveDate(), "FROZEN_EMPLOYEE_COUNT_SELECTED", VERSION,
            item.sourceType(), item.verificationStatus(), scope, item.evidenceIds());
    }

    private static boolean publiclyVerified(ProfileItem item) {
        return "PUBLIC_SOURCE_CONFIRMED".equals(item.verificationStatus());
    }
    private static Selection unavailable(String reason) {
        return new Selection(Source.NONE, null, null, null, null, reason, VERSION, null, null, null, List.of());
    }
    private static Long count(Object value) {
        if (!(value instanceof Number number)) return null;
        try { long result = new BigDecimal(number.toString()).longValueExact(); return result >= 0 ? result : null; }
        catch (RuntimeException ex) { return null; }
    }
}
