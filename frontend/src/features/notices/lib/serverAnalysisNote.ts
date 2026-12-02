import type { Notice } from '../data/notices'
import type { Analysis, AnalysisKind } from '../model/noticeAnalysis'
import type { useNoticeAnalysis } from '../hooks/useNoticeAnalysis'

/*
 * 서버 공고의 분석 상태(8.2 + 요청한 작업 8.5)를 예시 공고와 같은 안내(AnalysisNote)로 바꾼다(11-11).
 * 같은 상태 이름 · 문장 · 단추(분석하기 · 다시 시도 · 정보 보완)를 쓴다. 서버에는 '분석 불가(원문 보기)'가 없어 만들지 않는다
 */
export function serverAnalysisNote(model: ReturnType<typeof useNoticeAnalysis>): Analysis | null {
  const a = model.analysis
  if (!model.available || !a) return null
  const job = a.jobStatus
  const active = job === 'QUEUED' || job === 'PROCESSING'
  const validity = a.currentValidity
  const kind: AnalysisKind =
    validity === 'INVALIDATED' ? (active ? 'running' : 'invalid')
    : job === 'FAILED' && validity !== 'CURRENT' ? 'failed'
    : validity === 'REVIEW_REQUIRED' || (validity === 'CURRENT' && active) ? 'rerunning'
    : validity === 'NO_RESULT' ? (active ? 'running' : 'none')
    : 'current'
  return {
    kind, validity,
    job: job === 'CANCELLED' ? 'NOT_REQUESTED' : job,
    step: job === 'PROCESSING' ? 1 : 0,
    // 서버 화면은 Notice가 없다. AnalysisNote는 'blocked'(원문 보기)에서만 이 값을 읽고, 서버는 그 상태를 만들지 않는다
    shown: undefined as unknown as Notice,
    stale: kind === 'rerunning' || (kind === 'failed' && validity === 'REVIEW_REQUIRED'),
    hasResult: validity === 'CURRENT' || validity === 'REVIEW_REQUIRED',
    // 8.2의 reason은 코드 값(예: OUTSIDE_CURRENT_INTEREST_SCOPE)이라 문장으로 쓰지 않는다. 무효는 '정보 보완' 안내로
    reason: undefined,
    cause: a.pendingNoticeCorrection ? 'NOTICE' : 'COMPANY',
    canRequest: model.canRequest,
    submitting: model.submitting,
    retryable: a.analysisRequestable ?? null,
    note: model.lockedNote,
    request: model.request,
  }
}
