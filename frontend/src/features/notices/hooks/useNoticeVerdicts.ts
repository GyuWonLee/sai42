import { useEffect, useState } from 'react'
import { useStore } from '../../../app/store'
import { useAccess } from '../../auth/components/CompanyAccess'
import { companyIdOf } from '../../../shared/api/companyScope'
import type { NoticeGateway, NoticeListItem } from '../api/noticeApi'
import { isJobDone, noticeAnalysisApi } from '../api/noticeAnalysisApi'
import { listNoticeKey, loadListAnalyses, readVerdicts, type ListAnalysis, type Verdict } from '../lib/listNoticeAnalysis'

/**
 * 읽기는 신청 단위별로 묶고, 작업 중인 단위만 다시 확인한다. 조회 자체로 분석을 접수하지 않는다.
 */
export function useNoticeVerdicts(notices: NoticeListItem[], gateway: NoticeGateway, disabled: boolean, active = true) {
  const { user } = useStore()
  const { status } = useAccess()
  const companyId = !disabled && (status === 'verified' || status === 'candidate') ? companyIdOf(user) : null
  const scope = companyId ? JSON.stringify([companyId, status, user?.id]) : ''
  const [found, setFound] = useState<{ scope: string; rows: Record<string, ListAnalysis | null> } | null>(null)
  const known = found?.scope === scope ? found.rows : {}
  const missing = notices.filter(notice => !Object.hasOwn(known, listNoticeKey(notice)))
  const missingKey = missing.map(listNoticeKey).join(',')
  const running = notices.flatMap(notice => {
    const key = listNoticeKey(notice), row = known[key]
    return row && row !== 'choose-unit' && !isJobDone(row.verdict.jobStatus) ? [[key, row.targetId]] : []
  })
  const runningKey = JSON.stringify(running)
  useEffect(() => {
    if (!active || !companyId || !missingKey) return
    const controller = new AbortController()
    const keys = new Set(missingKey.split(','))
    loadListAnalyses(notices.filter(n => keys.has(listNoticeKey(n))), gateway, noticeAnalysisApi, companyId, controller.signal).then(rows => {
      if (!controller.signal.aborted) setFound(previous => ({ scope, rows: { ...(previous?.scope === scope ? previous.rows : {}), ...rows } }))
    }).catch(() => { /* 목록은 판정 조회와 독립적으로 쓸 수 있다. */ })
    return () => controller.abort()
  }, [active, companyId, gateway, missingKey, notices, scope])
  useEffect(() => {
    if (!active || !companyId || runningKey === '[]') return
    const pairs: [string, string][] = JSON.parse(runningKey)
    const controller = new AbortController()
    let timer: number
    const poll = async () => {
      try {
        const latest = await readVerdicts(noticeAnalysisApi, companyId, [...new Set(pairs.map(([, id]) => id))], controller.signal)
        if (!controller.signal.aborted) setFound(previous => {
          if (previous?.scope !== scope) return previous
          const rows = { ...previous.rows }
          for (const [key, targetId] of pairs) {
            const verdict = latest.get(targetId)
            if (verdict) rows[key] = { targetId, verdict }
          }
          return { scope, rows }
        })
      } catch { /* 잠시 끊겨도 접수된 작업을 재전송하지 않는다. */ }
      if (!controller.signal.aborted) timer = window.setTimeout(poll, 5_000)
    }
    timer = window.setTimeout(poll, 3_000)
    return () => { window.clearTimeout(timer); controller.abort() }
  }, [active, companyId, scope, runningKey])
  const update = (key: string, targetId: string, verdict: Verdict) => {
    setFound(previous => previous?.scope === scope ? { scope, rows: { ...previous.rows, [key]: { targetId, verdict } } } : previous)
  }
  return { companyId, candidate: status === 'candidate', scope, known, update }
}
