import { useEffect, useState, type ReactNode } from 'react'
import { useStore } from '../../../app/store'
import { useAccess } from '../../auth/components/CompanyAccess'
import { noticeExtrasApi } from '../api/noticeExtrasApi'
import ApiProblem from '../../../shared/ui/ApiProblem'
import { canRecordNoticeRead } from '../lib/noticeReadAccess'

export function NoticeListTitle({ noticeId, versionId, disabled, unread: listedUnread, children }: { noticeId: string; versionId: string; disabled: boolean; unread?: boolean | null; children: ReactNode }) {
  const { user } = useStore()
  const { status } = useAccess()
  const allowed = !!user && !disabled && canRecordNoticeRead(status)
  const key = `${user?.id}:${user?.companyId}:${noticeId}:${versionId}`
  const [result, setResult] = useState<{ key: string; unread: boolean } | null>(null)
  useEffect(() => {
    if (!allowed || listedUnread !== undefined) return
    const controller = new AbortController()
    setResult(null)
    noticeExtrasApi.readState(noticeId, controller.signal).then(state => { if (!controller.signal.aborted) setResult({ key, unread: state.unread }) }).catch(() => undefined)
    return () => controller.abort()
  }, [noticeId, allowed, key, listedUnread])
  // null is unknown, not read. Only an omitted field needs the legacy per-notice request.
  const unread = !allowed ? undefined : listedUnread !== undefined ? listedUnread : result?.key === key ? result.unread : undefined
  const state = unread === true ? 'unread' : unread === false ? 'read' : undefined
  const label = state === 'unread' ? '안 읽음' : state === 'read' ? '읽음' : undefined
  return <span className="notice-list-title" data-read-state={state}>
    {label && <span className="sr-only">{label}, </span>}{children}
  </span>
}

export function NoticeReadRecorder({ noticeId, versionId, disabled }: { noticeId: string; versionId: string; disabled: boolean }) {
  const { user } = useStore()
  const { status } = useAccess()
  const allowed = !!user && !disabled && canRecordNoticeRead(status)
  const key = `${user?.id}:${user?.companyId}:${noticeId}:${versionId}`
  const [failure, setFailure] = useState<{ key: string; error: Error } | null>(null)
  const [attempt, retry] = useState(0)
  useEffect(() => {
    if (!allowed) return
    const controller = new AbortController()
    setFailure(null)
    noticeExtrasApi.viewed(noticeId, versionId, controller.signal).catch(error => { if (!controller.signal.aborted) setFailure({ key, error }) })
    return () => controller.abort()
  }, [noticeId, versionId, allowed, key, attempt])
  return allowed && failure?.key === key ? <ApiProblem fallbackMessage="읽음 상태를 반영하지 못했습니다. 다시 시도해 주세요." error={failure.error} retry={() => retry(v => v + 1)} /> : null
}
