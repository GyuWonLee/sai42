package a509.sai42.reanalysis.api;

import java.util.List;
import java.util.UUID;
import a509.sai42.common.domain.DataBasis;

/** BE3 consumer port awaiting BE2's public adapter. No permissive/default implementation is installed. */
public interface ReanalysisNoticeSource {
    /** BE3 consumer input, not a finalized BE2 public DTO. Never infer the scope from IDs or trigger. */
    Selection targets(UUID companyId,DataBasis basis,TargetQuery query);
    enum QueryScope { INTEREST_SCOPE, EXPLICIT_NOTICES }
    record TargetQuery(QueryScope scope, List<UUID> noticeIds, java.util.Map<String,Object> interestCriteria) {
        public TargetQuery {
            java.util.Objects.requireNonNull(scope);
            noticeIds=List.copyOf(noticeIds); interestCriteria=java.util.Map.copyOf(interestCriteria);
            if(scope==QueryScope.INTEREST_SCOPE && (interestCriteria.isEmpty() || !noticeIds.isEmpty())
                || scope==QueryScope.EXPLICIT_NOTICES && !interestCriteria.isEmpty())
                throw new IllegalArgumentException("Scope and conditions disagree");
        }
    }
    /**
     * BE2 조회 어댑터 제외 사유 코드(2026-11-05 BE2 제안, DB-08). 일곱 코드는 모두 "정상 제외"다.
     * OUT_OF_SERVICE_SCOPE는 11-09 BE2 (139 명시 대상의 124 서비스 범위 밖, NTC-002 추천 대상 아님)로 더했다.
     * 조회 장애·분류 미준비는 제외가 아니라 접수 오류이므로 이 목록에 없고, 어댑터는 그 경우 예외를 던진다.
     * 목록 밖 코드도 형식만 맞으면 받되(어댑터 확장 허용) 정상 제외로 분류하지 않는다.
     */
    final class ExclusionReason {
        public static final String NOT_FOUND="NOT_FOUND";               // 공고·신청 단위 없음
        public static final String NOT_FINALIZED="NOT_FINALIZED";       // 공개(FINALIZED) 버전 없음
        public static final String NOTICE_CANCELLED="NOTICE_CANCELLED"; // 공고 취소
        public static final String UNIT_CANCELLED="UNIT_CANCELLED";     // 신청 단위 취소
        public static final String SUPERSEDED="SUPERSEDED";             // 이벤트 버전보다 새 FINALIZED 버전 존재
        public static final String QUALITY_BLOCKED="QUALITY_BLOCKED";   // 품질 BLOCKED
        public static final String OUT_OF_SERVICE_SCOPE="OUT_OF_SERVICE_SCOPE"; // 124 서비스 범위 밖(명시 대상)
        public static final java.util.Set<String> AGREED=java.util.Set.of(NOT_FOUND,NOT_FINALIZED,NOTICE_CANCELLED,UNIT_CANCELLED,SUPERSEDED,QUALITY_BLOCKED,
            OUT_OF_SERVICE_SCOPE);
        public static boolean isAgreed(String reason) { return reason!=null && AGREED.contains(reason); }
        private ExclusionReason() {}
    }
    /** reason is a machine code supplied by the adapter, never raw exception or document text. */
    record Exclusion(UUID noticeId, String reason) {
        public Exclusion {
            java.util.Objects.requireNonNull(noticeId);
            if(reason==null || !reason.matches("[A-Z][A-Z0-9_]{0,63}"))
                throw new IllegalArgumentException("Exclusion requires a safe reason code");
        }
        /** 합의된 정상 제외 코드인지. 아니면 어댑터 확장 코드라 로그에서 구분한다. */
        public boolean agreed() { return ExclusionReason.isAgreed(reason); }
    }
    record Selection(List<TargetNotice> selected, List<Exclusion> excluded) {
        public Selection { selected=List.copyOf(selected); excluded=List.copyOf(excluded); }
    }
    /** Validate cause-version ownership, including past legitimate cause versions, via the BE2 adapter. */
    UUID changedNotice(ReanalysisRequestCommand.ChangedResource resource, ReanalysisRequestCommand.SourceVersions versions);
    /**
     * 신청 단위 A안(2026-11-05 확정): 분석 대상은 APPLICATION_UNIT 002이며 한 공고 버전에 단위가 여럿일 수 있다
     * (`CLS:{bidClsfcNo}` 단위별 또는 `DEFAULT`). 어댑터는 원인 버전(단위 003이면 그 단위, 부모 ANNOUNCEMENT 003이면
     * 그 버전에 달린 단위 전체 — 기존 139 누적분 소비용)을 단위 002 ID 목록으로 돌려준다. 비어 있으면 원인 식별 실패다.
     * 기본 구현은 단일 {@link #changedNotice}를 감싼다(단위 매핑 전 어댑터 호환).
     */
    default List<UUID> changedNotices(ReanalysisRequestCommand.ChangedResource resource, ReanalysisRequestCommand.SourceVersions versions) {
        UUID cause=changedNotice(resource,versions);
        return cause==null?List.of():List.of(cause);
    }
    /** On-demand may be outside current interests. Missing notice throws RESOURCE_NOT_FOUND. */
    TargetNotice notice(UUID noticeId);
    record TargetNotice(UUID noticeId,UUID revisionId,Long versionNo,String recordStatus) {
        public TargetNotice(UUID noticeId,UUID revisionId,long versionNo,String recordStatus) {
            this(noticeId,revisionId,Long.valueOf(versionNo),recordStatus);
        }
        public TargetNotice {
            java.util.Objects.requireNonNull(noticeId);
            if((revisionId==null)!=(versionNo==null) || versionNo!=null && versionNo<=0
                || recordStatus==null || !java.util.Set.of("ACTIVE","CANCELLED").contains(recordStatus))
                throw new IllegalArgumentException("Invalid notice snapshot");
        }
    }
}
