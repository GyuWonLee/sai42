package a509.sai42.reanalysis.service;

import java.util.HashSet;

import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.reanalysis.api.ReanalysisAcceptanceResult;
import a509.sai42.reanalysis.api.ReanalysisNotReadyException;
import a509.sai42.reanalysis.model.ReanalysisAcceptanceInput;
import a509.sai42.reanalysis.repository.ReanalysisAcceptanceRepository;

@Service
public class ReanalysisAcceptanceService {
    private final ApplicationContextGateway contexts; private final ReanalysisAcceptanceRepository repository;
    private final MembershipQueryService memberships;
    public ReanalysisAcceptanceService(ApplicationContextGateway contexts,ReanalysisAcceptanceRepository repository,
        MembershipQueryService memberships) {
        this.contexts=contexts;this.repository=repository;this.memberships=memberships;
    }
    @Transactional
    public ReanalysisAcceptanceResult accept(ReanalysisAcceptanceInput input) {
        try {
            var result = repository.accept(input, contexts.prepare(), IdGenerator.newId());
            if (!input.targets().isEmpty() && input.basis() == DataBasis.COMPANY_SHARED
                && ("CREATED".equals(result.disposition()) || "MERGED".equals(result.disposition()))) {
                // The acceptance procedure has already locked the target companies in contract order.
                var eligible = new HashSet<>(memberships.findAnalysisTargetCompanyIds(input.basis()));
                if (input.targets().stream().anyMatch(target -> !eligible.contains(target.companyId()))) {
                    throw new BusinessException(a509.sai42.reanalysis.api.ReanalysisErrorCode.COMPANY_NOT_ELIGIBLE);
                }
            }
            return result;
        }
        catch(DataAccessException ex) {
            for(Throwable cause=ex;cause!=null;cause=cause.getCause()) {
                if(cause instanceof java.sql.SQLException sql && "23514".equals(sql.getSQLState())) {
                    // 펼친 대상 스냅숏이 원인 버전보다 낡음 = 원천이 아직 확정·반영 전(재시도 대상). 오류 문장이 아니라
                    // V202611091000_03의 전용 HINT로만 구분한다(BE2). HINT 없는 23514는 정합성 불일치다
                    var notReady=notReady(hint(sql));
                    if(notReady!=null) throw notReady;
                    throw new BusinessException(CommonErrorCode.STATE_CONFLICT);
                }
            }
            throw ex;
        }
    }
    static final String PROFILE_BEHIND_HINT="BE3_TARGET_PROFILE_BEHIND";
    static final String NOTICE_BEHIND_HINT="BE3_TARGET_NOTICE_BEHIND";
    /** 전용 HINT → 미준비. 다른 HINT·HINT 없음은 null(일반 STATE_CONFLICT). */
    static ReanalysisNotReadyException notReady(String hint) {
        if(PROFILE_BEHIND_HINT.equals(hint))
            return new ReanalysisNotReadyException(ReanalysisNotReadyException.Reason.PROFILE_NOT_FINALIZED,"target profile version is behind the source");
        if(NOTICE_BEHIND_HINT.equals(hint))
            return new ReanalysisNotReadyException(ReanalysisNotReadyException.Reason.NOTICE_NOT_FINALIZED,"target notice version is behind the source");
        return null;
    }
    /**
     * PostgreSQL 드라이버는 runtimeOnly라 {@code PSQLException}을 직접 참조하지 않고 공개 메서드
     * {@code getServerErrorMessage().getHint()}를 읽는다. 다른 드라이버·메서드 없음은 HINT 없음(일반 STATE_CONFLICT)이다.
     */
    static String hint(java.sql.SQLException sql) {
        try {
            Object message=sql.getClass().getMethod("getServerErrorMessage").invoke(sql);
            if(message==null) return null;
            Object hint=message.getClass().getMethod("getHint").invoke(message);
            return hint instanceof String s?s:null;
        } catch(ReflectiveOperationException | RuntimeException ex) {
            return null;
        }
    }
}
