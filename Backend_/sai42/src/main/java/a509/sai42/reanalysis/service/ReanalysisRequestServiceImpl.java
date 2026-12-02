package a509.sai42.reanalysis.service;

import org.springframework.stereotype.Service;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.reanalysis.api.*;
import a509.sai42.reanalysis.model.ReanalysisAcceptanceInput;
import a509.sai42.reanalysis.repository.ReanalysisAcceptanceRepository;

@Service
public class ReanalysisRequestServiceImpl implements ReanalysisRequestService {
    private final ReanalysisTargetResolver resolver; private final ReanalysisAcceptanceService acceptance;
    private final ReanalysisAcceptanceRepository repository; private final JsonMapper json;
    private final ObjectProvider<NoticeReadyStateSource> readiness;
    public ReanalysisRequestServiceImpl(ReanalysisTargetResolver resolver,ReanalysisAcceptanceService acceptance,
        ReanalysisAcceptanceRepository repository,JsonMapper json) {
        this(resolver,acceptance,repository,json,null);
    }
    public ReanalysisRequestServiceImpl(ReanalysisTargetResolver resolver,ReanalysisAcceptanceService acceptance,
        ReanalysisAcceptanceRepository repository,JsonMapper json,ObjectProvider<NoticeReadyStateSource> readiness) {
        this(resolver,acceptance,repository,json,readiness,null);
    }
    public ReanalysisRequestServiceImpl(ReanalysisTargetResolver resolver,ReanalysisAcceptanceService acceptance,
        ReanalysisAcceptanceRepository repository,JsonMapper json,ObjectProvider<NoticeReadyStateSource> readiness,
        ObjectProvider<NoticeCorrectionObservationService> observations) {
        this(resolver,acceptance,repository,json,readiness,observations,null);
    }
    /** @param extracted 원문 추출 모드(11-17) 입력. 그 모드면 BE2 재채택 이벤트는 분석 입력을 바꾸지 않으므로 작업 없이 닫는다 */
    @Autowired
    public ReanalysisRequestServiceImpl(ReanalysisTargetResolver resolver,ReanalysisAcceptanceService acceptance,
        ReanalysisAcceptanceRepository repository,JsonMapper json,ObjectProvider<NoticeReadyStateSource> readiness,
        ObjectProvider<NoticeCorrectionObservationService> observations,
        ObjectProvider<a509.sai42.analysis.notice.ExtractedNoticeInputs> extracted) {
        this.resolver=resolver;this.acceptance=acceptance;this.repository=repository;this.json=json;this.readiness=readiness;
        this.observations=observations;this.extracted=extracted;
    }
    private final ObjectProvider<a509.sai42.analysis.notice.ExtractedNoticeInputs> extracted;
    /** 원문 추출 모드인지(공고 추출 클라이언트가 있고 스위치가 false). */
    private boolean sourceExtraction() {
        var inputs=extracted==null?null:extracted.getIfAvailable();
        return inputs!=null && !inputs.useParsedData();
    }
    private final ObjectProvider<NoticeCorrectionObservationService> observations;
    @Override @Transactional
    public ReanalysisAcceptanceResult request(ReanalysisRequestCommand c) {
        validateBody(c);
        var replay=repository.replay(c);
        if(replay.isPresent()) return replay.get();
        if(c.trigger()==ReanalysisRequestCommand.Trigger.NOTICE_CORRECTION_DRAFTED) {
            // 정정 DRAFT는 관측만 한다: 대상 전개·작업 생성·유료 호출 없음
            var observer=observations==null?null:observations.getIfAvailable();
            if(observer==null) throw new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR);
            return observer.observe(c);
        }
        // 원문 추출 모드(11-17): BE2 재채택(다시 구조화 등)은 공고 추출 입력을 바꾸지 않는다. 유료 재분석 없이 닫는다
        if(c.trigger()==ReanalysisRequestCommand.Trigger.NOTICE_ANALYSIS_INPUT_CHANGED && sourceExtraction()) {
            return new ReanalysisAcceptanceResult(c.dispatchRequestId(),null,null,"STALE_IGNORED");
        }
        if(c.trigger().requiresCurrentAdoption() && isSuperseded(c)) {
            return new ReanalysisAcceptanceResult(c.dispatchRequestId(),null,null,"STALE_IGNORED");
        }
        if(versionEvent(c) && isNoticeVersionSuperseded(c)) {
            return new ReanalysisAcceptanceResult(c.dispatchRequestId(),null,null,"STALE_IGNORED");
        }
        var targets=resolver.resolve(c);
        return acceptance.accept(new ReanalysisAcceptanceInput(c.dispatchRequestId(),c.producer().name(),c.companyId(),c.dataBasis(),
            c.trigger().name(),c.changeType().name(),c.changedResource(),c.sourceVersions(),c.requestedAt(),c.requestPayloadJson(),targets));
    }
    private boolean isSuperseded(ReanalysisRequestCommand c) {
        var source=readiness==null?null:readiness.getIfAvailable();
        if(source==null) throw new BusinessException(CommonErrorCode.INTERNAL_SERVER_ERROR);
        var version=c.sourceVersions().noticeVersionId();
        var notice=resolver.source().notice(c.affectedNoticeIds().getFirst());
        // 미준비(재시도 대상)와 정합성 불일치(STATE_CONFLICT)를 나눈다(BE1 2차 의견 11-09)
        if(notice==null || notice.revisionId()==null || notice.versionNo()==null)
            throw notReady(ReanalysisNotReadyException.Reason.NOTICE_NOT_FINALIZED,"notice has no finalized version");
        if(!notice.noticeId().equals(c.affectedNoticeIds().getFirst()))
            throw new BusinessException(CommonErrorCode.STATE_CONFLICT);
        if("CANCELLED".equals(notice.recordStatus()) || notice.versionNo()>c.sourceVersions().noticeVersionNo()) return true;
        if(notice.versionNo()<c.sourceVersions().noticeVersionNo())
            throw notReady(ReanalysisNotReadyException.Reason.NOTICE_NOT_FINALIZED,"notice read model is behind the source version");
        if(!version.equals(notice.revisionId()) || !notice.versionNo().equals(c.sourceVersions().noticeVersionNo()))
            throw new BusinessException(CommonErrorCode.STATE_CONFLICT);
        var transition=source.currentTransition(version).orElseThrow(()->
            notReady(ReanalysisNotReadyException.Reason.NOTICE_NOT_FINALIZED,"no current readiness transition"));
        if(!version.equals(transition.noticeVersionId())) throw new BusinessException(CommonErrorCode.STATE_CONFLICT);
        if(c.ready()!=null) {
            var expected=c.ready().transition();
            if(!expected.parentNoticeVersionId().equals(transition.parentNoticeVersionId()))
                throw new BusinessException(CommonErrorCode.STATE_CONFLICT);
            if(transition.transitionSeq()>expected.seq()) return true;
            if(transition.transitionSeq()<expected.seq())
                throw notReady(ReanalysisNotReadyException.Reason.NOTICE_NOT_FINALIZED,"readiness transition is behind the event");
            if(transition.transitionSeq()!=expected.seq() || !expected.transitionId().equals(transition.transitionId()))
                throw new BusinessException(CommonErrorCode.STATE_CONFLICT);
        }
        var bundle=c.ready()==null?repository.adoptionChangedBundle(c):c.ready().bundle();
        return switch(source.checkAdoption(version,bundle.pointerSeq(),bundle.bundleId())) {
            case "POINTER_ADVANCED" -> true;
            case "MATCHES" -> !"READY".equals(transition.overallStatus());
            default -> throw new BusinessException(CommonErrorCode.STATE_CONFLICT);
        };
    }
    private static boolean versionEvent(ReanalysisRequestCommand c) {
        return c.trigger()==ReanalysisRequestCommand.Trigger.NOTICE_VERSION_CREATED || c.trigger()==ReanalysisRequestCommand.Trigger.NOTICE_CORRECTED;
    }
    /**
     * 공고 생성·정정 139의 이전 세대(11-09, 운영 46행 중 복구 불가 2행 대비): 원인 공고에 이벤트 버전보다 새 확정 버전이 있으면
     * 그 새 버전의 139가 따로 분석을 연다. 옛 버전 기준 행은 작업 없이 STALE_IGNORED로 닫는다(READY·채택 변경 이벤트와 같은 규칙).
     * 원인 공고는 원인 버전의 소속 공고(신청 단위 A안 이전 행이면 부모 공고)다. 버전 번호가 없으면 이전 세대로 단정하지 않는다. 원인 조회 오류는 호출자에 전달된다.
     */
    private boolean isNoticeVersionSuperseded(ReanalysisRequestCommand c) {
        Long eventVersion=c.sourceVersions().noticeVersionNo();
        if(eventVersion==null || c.changedResource()==null) return false;
        var source=resolver.source();
        java.util.UUID origin=source.changedNotice(c.changedResource(),c.sourceVersions());
        if(origin==null) return false;
        var notice=source.notice(origin);
        return notice!=null && notice.versionNo()!=null && notice.versionNo()>eventVersion;
    }
    private static ReanalysisNotReadyException notReady(ReanalysisNotReadyException.Reason reason,String detail) {
        return new ReanalysisNotReadyException(reason,detail);
    }
    private void validateBody(ReanalysisRequestCommand c) {
        try {
            var body=json.readTree(c.requestPayloadJson());
            var expected=json.createObjectNode();
            if(c.ready()!=null) expected.set("ready",json.readTree(json.writeValueAsString(c.ready())));
            else if(body.has("ready")) throw new IllegalArgumentException();
            expected.put("dispatchRequestId",c.dispatchRequestId().toString());
            if(c.companyId()==null) expected.putNull("companyId"); else expected.put("companyId",c.companyId().toString());
            expected.put("dataBasis",c.dataBasis().name()); expected.put("trigger",c.trigger().name()); expected.put("changeType",c.changeType().name());
            // Round-trip through JSON text, not embedded UUID/binary TokenBuffer nodes.
            expected.set("changedResource",json.readTree(json.writeValueAsString(c.changedResource())));
            expected.set("sourceVersions",json.readTree(json.writeValueAsString(c.sourceVersions())));
            if(c.affectedNoticeIds()!=null)
                expected.set("affectedNoticeIds",json.readTree(json.writeValueAsString(c.affectedNoticeIds())));
            else if(body.has("affectedNoticeIds")) throw new IllegalArgumentException();
            if(!body.isObject()) throw new IllegalArgumentException();
            for(var entry:expected.properties()) {
                var actual=body.get(entry.getKey());
                if(actual==null && entry.getValue().isNull()) continue;
                if(!matches(entry.getValue(),actual)) throw new IllegalArgumentException();
            }
            if(!java.time.Instant.parse(body.path("requestedAt").asString()).equals(c.requestedAt())) throw new IllegalArgumentException();
        } catch(RuntimeException ex) {throw new BusinessException(CommonErrorCode.INVALID_REQUEST);}
    }
    private boolean matches(tools.jackson.databind.JsonNode expected,tools.jackson.databind.JsonNode actual) {
        if(expected.isNull() && actual==null) return true;
        if(actual==null) return false;
        if(expected.isIntegralNumber() && actual.isIntegralNumber())
            return expected.bigIntegerValue().equals(actual.bigIntegerValue());
        if(expected.isObject()) {
            if(!actual.isObject()) return false;
            for(var entry:expected.properties()) if(!matches(entry.getValue(),actual.get(entry.getKey()))) return false;
            return true;
        }
        return expected.equals(actual);
    }
}
