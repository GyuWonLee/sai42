import type { AnalysisState } from '../api/noticeAnalysisApi'
import type { NoticeApiDetail } from '../api/noticeApi'

/** Read-only lookup. Multiple application units must not be silently combined. */
export function noticeAnalysisTarget(notice: Pick<NoticeApiDetail, 'noticeId' | 'currentVersionId' | 'applicationUnits'>, selectedId = '') {
  const units = notice.applicationUnits
  if (!units.length) return { noticeId: notice.noticeId, versionId: notice.currentVersionId }
  const unit = units.length === 1 ? units[0] : units.find(item => item.applicationUnitId === selectedId)
  return unit ? { noticeId: unit.applicationUnitId, versionId: unit.currentVersionId } : null
}

/** Display availability only. Never calculate scores, groups or eligibility here. */
export function noticeAnalysisState(result: AnalysisState) {
  if (result.currentValidity === 'INVALIDATED') return { kind: 'invalid', label: '분석 확인 필요' } as const
  const running = result.jobStatus === 'QUEUED' || result.jobStatus === 'PROCESSING'
  const activeLabel = result.jobStatus === 'QUEUED' ? '다시 분석 대기' : '다시 분석 중'
  if (result.currentValidity === 'CURRENT') return { kind: 'ready', label: running ? activeLabel : '분석 완료' } as const
  if (result.currentValidity === 'REVIEW_REQUIRED') return { kind: 'review', label: running ? activeLabel : '분석 재확인 필요' } as const
  if (running) return { kind: 'processing', label: result.jobStatus === 'QUEUED' ? '분석 대기 중' : '분석 중' } as const
  if (result.jobStatus === 'FAILED') return { kind: 'failed', label: '분석 확인 필요' } as const
  if (result.currentValidity === 'NO_RESULT') return { kind: 'before', label: '분석 전' } as const
  return { kind: 'unknown', label: '분석 상태 확인 필요' } as const
}
