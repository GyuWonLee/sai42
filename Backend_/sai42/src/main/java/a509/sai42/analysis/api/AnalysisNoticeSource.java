package a509.sai42.analysis.api;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * BE3 consumer port, awaiting the BE2 public adapter. This is not an implemented NoticeQueryService.
 * Implementations must use BE2's public API, never inject its repositories into BE3.
 */
public interface AnalysisNoticeSource {
    /** Missing IDs are absent from the map. One batch call, including notices without analyses. */
    Map<UUID, Notice> findNotices(Set<UUID> noticeIds);
    /** Metadata must be for the fixed revision, not the latest revision. */
    DetailMetadata detail(UUID noticeId, UUID noticeVersionId);

    /**
     * 회사 단위 필요 정보 API(§14): 넘긴 고정 공고 버전(신청 단위면 부모 공고 버전)의 <b>채택 묶음 010</b>만 준다.
     * 최대 200개. 모르는 버전의 공고는 결과에서 빠지고, 조회 실패는 예외다(빈 결과와 구분). 면허·업종·지역은 010이 아니라
     * {@code NoticeStructuredLimitSource}에서 읽는다(BE3는 112 정형 판정 행으로 묶는다). 기본 구현은 빈 결과다(BE2 어댑터 연결 전:
     * BE3는 010 조건을 모두 미분류로 둔다). BE2 구현 원천은 {@code NoticeRuleTargetService.ruleTargets(버전 목록)}이다.
     * <p>결과는 신청 단위 noticeId별 목록이다(BE2 11-12 제안). 같은 부모 공고를 쓰는 신청 단위가 둘 이상이면 같은 ruleId가 공고마다
     * 나오므로 ruleId 하나로 펼치지 않는다. 각 대상의 {@code noticeId}는 키와 같아야 한다.
     *
     * @param notices 신청 단위 noticeId → 분석에 쓴 고정 공고 버전(003)
     * @return 신청 단위 noticeId → 그 공고의 010 대상 목록(모르는 공고는 키 없음)
     */
    default Map<UUID, List<RuleTarget>> ruleTargets(Map<UUID, UUID> notices) {
        if (notices.size() > 200) throw new IllegalArgumentException("ruleTargets accepts at most 200 notices");
        return Map.of();
    }

    /**
     * 비교 대상: 010 v3 {@code comparison.targetCode}(인증 코드·규모 등급, BE1 프로필 항목 사전 코드)와 원문 대상 이름. 없으면 빈 목록이며
     * null이 아니다(v2 이하·면허·업종·지역).
     */
    record Target(String code, String name) {
        public Target {
            if (code == null || code.isBlank()) throw new IllegalArgumentException("Target code required");
        }
    }

    /**
     * @param subject 010 {@code predicate_json.comparison.subject}. 없으면 null(BE3는 키를 만들지 않고 미분류로 둔다)
     * @param ruleKind CONDITION 또는 LOGICAL
     */
    record RuleTarget(UUID ruleId, UUID noticeId, UUID parentNoticeId, String category, String subject, String requirement,
                      boolean mandatory, String ruleKind, List<Target> targets) {
        public RuleTarget {
            java.util.Objects.requireNonNull(ruleId); java.util.Objects.requireNonNull(noticeId);
            java.util.Objects.requireNonNull(parentNoticeId); java.util.Objects.requireNonNull(ruleKind);
            targets = List.copyOf(java.util.Objects.requireNonNull(targets, "targets must be an empty list, not null"));
        }
    }

    record Notice(UUID noticeId, String recordStatus) {}
    /** The owner adapter must check every linked notice evidence via BE2's current public
     * availability contract. Only all AVAILABLE permits quote/location exposure. An absent
     * check, non-AVAILABLE state or lookup failure keeps noticeEvidenceReadable false.
     * This attestation does not invalidate the analysis or erase immutable citations.
     */
    record Condition(String category, String requirement, Object noticeEvidence,
        String referenceDateType, Object suggestedAction, boolean noticeEvidenceReadable) {
        public Condition(String category,String requirement,Object noticeEvidence,String referenceDateType,Object suggestedAction) {
            this(category,requirement,noticeEvidence,referenceDateType,suggestedAction,false);
        }
    }
    record DetailMetadata(Map<UUID,Condition> conditions, List<Map<String,Object>> submissionItems,
        Object representativeReferenceDate) {
        public DetailMetadata {
            // 순서 보존(BE2 detail(): 현재 채택 R 행 먼저, BE3 11-12 1안) — 조립기가 이 순서로 조건을 보여 준다
            conditions=java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(conditions));
            submissionItems=List.copyOf(submissionItems);
        }
    }
}
