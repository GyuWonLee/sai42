import type { NoticeApiDetail, NoticeListItem } from '../api/noticeApi'
import { isJobDone, type NoticeAnalysisDetail, type NoticeAnalysisSummary, type createNoticeAnalysisApi } from '../api/noticeAnalysisApi'
import { noticeAnalysisTarget } from './noticeAnalysisState'

type AnalysisApi = ReturnType<typeof createNoticeAnalysisApi>
type ListedNotice = Pick<NoticeListItem, 'noticeId' | 'currentVersionId' | 'status'> & Partial<Pick<NoticeApiDetail, 'applicationUnits'>>
type UnitGateway = { detail: (id: string, signal: AbortSignal) => Promise<Pick<NoticeApiDetail, 'noticeId' | 'currentVersionId' | 'status' | 'applicationUnits'>> }
export type Verdict = Pick<NoticeAnalysisSummary, 'currentValidity' | 'jobStatus' | 'recommendationGroup'> & { requestable?: boolean | null }
type SingleUnit = { targetId: string; verdict: Verdict }
export type ListAnalysis = SingleUnit | 'choose-unit'
export const listNoticeKey = (notice: ListedNotice) => [notice.noticeId, notice.currentVersionId, notice.status].join(':')

type VerdictReader = Pick<AnalysisApi, 'summaries' | 'detail'>
export const failedVerdict = (v: Pick<Verdict, 'jobStatus' | 'currentValidity'>) =>
  v.jobStatus === 'FAILED' && (v.currentValidity === 'NO_RESULT' || v.currentValidity === 'REVIEW_REQUIRED')

export async function readVerdicts(api: VerdictReader, companyId: string, ids: string[], signal: AbortSignal) {
  const verdicts = new Map<string, Verdict>()
  for (let i = 0; i < ids.length; i += 100) {
    const summaries = await api.summaries(companyId, ids.slice(i, i + 100), signal)
    for (const summary of summaries) verdicts.set(summary.noticeId, summary)
    // 8.5에는 요청 가능 여부가 없다. 실패한 행만 8.2에서 확인한다.
    const failed = summaries.filter(failedVerdict)
    for (let offset = 0; offset < failed.length; offset += 4) {
      signal.throwIfAborted()
      await Promise.all(failed.slice(offset, offset + 4).map(async ({ noticeId }) => {
        const detail = await api.detail(companyId, noticeId, signal).catch(() => null)
        if (detail) verdicts.set(noticeId, detailVerdict(detail))
      }))
    }
  }
  return verdicts
}

// 7.1 lists announcements; 8.5 is keyed by application unit. Resolve each loaded
// notice version once. A multi-unit announcement has no single company verdict.
export async function loadListAnalyses(notices: ListedNotice[], gateway: UnitGateway, api: VerdictReader, companyId: string, signal: AbortSignal) {
  const rows: Record<string, ListAnalysis | null> = {}
  const targets = new Map<string, string>()
  for (let i = 0; i < notices.length; i += 4) {
    signal.throwIfAborted()
    await Promise.all(notices.slice(i, i + 4).map(async notice => {
      const key = listNoticeKey(notice)
      rows[key] = null
      if (notice.status === 'CANCELLED') return
      // The demo (and potentially newer list responses) already supplies the units.
      const detail = Array.isArray(notice.applicationUnits) ? { ...notice, applicationUnits: notice.applicationUnits }
        : await gateway.detail(notice.noticeId, signal).catch(() => null)
      if (!detail || detail.status === 'CANCELLED' || (detail.applicationUnits.length && detail.applicationUnits.every(unit => unit.cancelled))) return
      const target = noticeAnalysisTarget(detail)
      if (target) targets.set(key, target.noticeId)
      else rows[key] = 'choose-unit'
    }))
  }
  signal.throwIfAborted()
  const verdicts = await readVerdicts(api, companyId, [...new Set(targets.values())], signal)
  for (const [key, targetId] of targets) {
    const verdict = verdicts.get(targetId)
    if (verdict) rows[key] = { targetId, verdict }
  }
  return rows
}

function detailVerdict(detail: NoticeAnalysisDetail): Verdict {
  return { currentValidity: detail.currentValidity, jobStatus: detail.jobStatus, recommendationGroup: detail.recommendation?.group ?? null, requestable: detail.analysisRequestable }
}

// 8.5 does not include analysisRequestable: check 8.2 on the user's click.
export async function requestListAnalysis(api: Pick<AnalysisApi, 'detail' | 'request'>, companyId: string, targetId: string, signal: AbortSignal, retryFailed = false): Promise<Verdict> {
  const verdict = detailVerdict(await api.detail(companyId, targetId, signal))
  signal.throwIfAborted()
  if (retryFailed ? !failedVerdict(verdict) : verdict.currentValidity !== 'NO_RESULT') return verdict
  if (!isJobDone(verdict.jobStatus) || verdict.requestable !== true) return verdict
  const accepted = await api.request(companyId, targetId, signal)
  if (!isJobDone(accepted.jobStatus)) return { ...verdict, jobStatus: accepted.jobStatus }
  return detailVerdict(await api.detail(companyId, targetId, signal))
}
