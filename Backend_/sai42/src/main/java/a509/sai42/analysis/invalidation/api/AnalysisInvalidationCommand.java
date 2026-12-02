package a509.sai42.analysis.invalidation.api;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Trusted in-process command. The originating module must authorize its mutation first. */
public record AnalysisInvalidationCommand(UUID invalidationId, Reason reason, UUID companyId,
    TargetType targetType, String targetId, Producer producer, Instant occurredAt) {
    public enum Producer { BE1, BE2 }
    public enum TargetType { COMPANY_DOCUMENT, COMPANY_PROFILE_ITEM, COMPANY_COLLECTED_ITEM, COMPANY_MEMBER, COMPANY, NOTICE }
    public enum Reason {
        COMPANY_EVIDENCE_DELETED(TargetType.COMPANY_DOCUMENT),
        COMPANY_PROFILE_ITEM_DELETED(TargetType.COMPANY_PROFILE_ITEM),
        ADMIN_AUTHORITY_REVOKED(TargetType.COMPANY_MEMBER), COMPANY_ABANDONED(TargetType.COMPANY),
        NOTICE_CANCELLED(TargetType.NOTICE);
        private final TargetType target;
        Reason(TargetType target) { this.target = target; }
    }
    public AnalysisInvalidationCommand(UUID invalidationId, Reason reason, UUID companyId,
        TargetType targetType, UUID targetId, Producer producer, Instant occurredAt) {
        this(invalidationId, reason, companyId, targetType, Objects.requireNonNull(targetId).toString(), producer, occurredAt);
    }

    public AnalysisInvalidationCommand {
        Objects.requireNonNull(invalidationId); Objects.requireNonNull(reason);
        Objects.requireNonNull(targetType); Objects.requireNonNull(targetId);
        Objects.requireNonNull(producer); Objects.requireNonNull(occurredAt);
        if (targetType == TargetType.COMPANY_COLLECTED_ITEM) {
            if (!targetId.matches("(PERFORMANCE_RECORD|PATENT|PROFILE_VALUE):[^:]+"))
                throw new IllegalArgumentException("잘못된 자동 수집 대상 키입니다.");
        } else if (!UUID.fromString(targetId).toString().equals(targetId)) {
            throw new IllegalArgumentException("표준 UUID 대상이 필요합니다.");
        }
        if (reason.target != targetType && !(reason == Reason.COMPANY_PROFILE_ITEM_DELETED
            && targetType == TargetType.COMPANY_COLLECTED_ITEM)) throw new IllegalArgumentException("사유와 대상 종류가 다릅니다.");
        if ((reason == Reason.NOTICE_CANCELLED) != (companyId == null)) {
            throw new IllegalArgumentException("공고 취소만 companyId를 생략해야 합니다.");
        }
        if ((targetType == TargetType.NOTICE) != (producer == Producer.BE2)) {
            throw new IllegalArgumentException("대상과 호출 모듈이 다릅니다.");
        }
        if (targetType == TargetType.COMPANY && !companyId.toString().equals(targetId)) {
            throw new IllegalArgumentException("기업 무효화 대상은 companyId와 일치해야 합니다.");
        }
    }
}
