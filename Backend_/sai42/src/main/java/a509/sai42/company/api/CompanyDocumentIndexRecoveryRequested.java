package a509.sai42.company.api;

import java.util.List;
import java.util.UUID;

/**
 * 대화 문서 검색(9.5)이 실패했다는 신호다. 복구가 끝났다는 뜻도, 유실되지 않는 큐도 아니다.
 * 받는 쪽(DocumentIndexRecoveryListener)이 소유·삭제·버전을 다시 확인하고 자기 트랜잭션에서 멱등 요청으로 남긴다.
 * 검색은 실패한 문서를 특정하지 못하므로, 담긴 문서는 모두 다시 파싱하라는 명령이 아니라 확인할 후보다.
 */
public record CompanyDocumentIndexRecoveryRequested(UUID companyId,List<Target> candidates,String errorCode) {
    public CompanyDocumentIndexRecoveryRequested { candidates=List.copyOf(candidates); }
    public record Target(UUID documentId,long contentVersion,String observedIndexVersion) {}
}
