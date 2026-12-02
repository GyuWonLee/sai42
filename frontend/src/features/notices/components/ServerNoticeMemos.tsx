import { useCallback, useEffect, useRef, useState } from 'react'
import { useStore } from '../../../app/store'
import { companyIdOf } from '../../../shared/api/companyScope'
import { ApiError } from '../../../shared/api/httpClient'
import ApiProblem from '../../../shared/ui/ApiProblem'
import { useAccess } from '../../auth/components/CompanyAccess'
import { noticeExtrasApi, type NoticeMemo } from '../api/noticeExtrasApi'
import { formatNoticeDate } from '../api/noticeApi'
import NoticeMemoBoard from './NoticeMemoBoard'

/** 서버 공고 팀 메모: 화면은 시연과 같은 NoticeMemoBoard, 데이터 · 저장만 메모 API(11-11) */
/** onCount(11-16): 받은 메모 수를 목록의 '팀 메모' 옆 숫자로 */
export default function ServerNoticeMemos({ noticeId, onCount }: { noticeId: string; onCount?: (count: number) => void }) {
  const { user } = useStore()
  const { locked, note } = useAccess()
  const companyId = companyIdOf(user) ?? ''
  const enabled = !!companyId && !locked
  const [items, setItems] = useState<NoticeMemo[]>([])
  const [busy, setBusy] = useState(false)
  const [loaded, setLoaded] = useState(false)
  const [error, setError] = useState<Error | null>(null)
  const [conflict, setConflict] = useState(false)
  const lock = useRef(false)
  const mounted = useRef(true)
  useEffect(() => { mounted.current = true; return () => { mounted.current = false } }, [])
  const load = useCallback(async (signal?: AbortSignal) => {
    if (!enabled || !mounted.current) return
    try { const data = await noticeExtrasApi.memos(companyId, noticeId, signal); if (mounted.current && !signal?.aborted) { setItems(data); setLoaded(true) } }
    catch (cause) { if (mounted.current && !signal?.aborted) setError(cause as Error) }
  }, [companyId, noticeId, enabled])
  useEffect(() => { const controller = new AbortController(); void load(controller.signal); return () => controller.abort() }, [load])
  async function run(action: () => Promise<unknown>) {
    if (lock.current) return false
    lock.current = true; setBusy(true); setError(null); setConflict(false)
    try { await action(); if (mounted.current) await load(); return true }
    catch (cause) { if (mounted.current) { setError(cause as Error); if (cause instanceof ApiError && cause.status === 412) { setConflict(true); await load() } } return false }
    finally { lock.current = false; if (mounted.current) setBusy(false) }
  }
  useEffect(() => { if (loaded) onCount?.(items.length) }, [loaded, items.length, onCount])
  const byId = (id: string) => items.find(memo => memo.memoId === id)
  return <NoticeMemoBoard
    rows={items.map(memo => ({ id: memo.memoId, who: memo.authorName, at: formatNoticeDate(memo.updatedAt), time: Date.parse(memo.createdAt), text: memo.body, canChange: enabled && (memo.mine || user?.role === '관리자') }))}
    disabled={!enabled} busy={busy}
    placeholder={!enabled ? (locked ? note : '회사에 연결된 회원과 관리자가 팀 메모를 사용할 수 있습니다.') : undefined}
    notice={enabled && !loaded && !error ? <p role="status" className="workflow-empty">메모를 불러오는 중</p> : undefined}
    status={<>
      <ApiProblem fallbackMessage="메모를 처리하지 못했습니다. 최신 내용을 확인해 주세요." error={error} retry={() => { setError(null); void load() }} />
      {conflict && <p className="be2-muted">다른 변경이 있어 작성 중인 내용은 유지했습니다. 아래 최신 메모를 확인한 뒤 다시 저장해 주세요.</p>}
    </>}
    onAdd={text => run(() => noticeExtrasApi.addMemo(companyId, noticeId, text))}
    onEdit={(id, text) => { const memo = byId(id); return memo ? run(() => noticeExtrasApi.updateMemo(companyId, noticeId, memo, text)) : false }}
    onRemove={id => { const memo = byId(id); if (memo) void run(() => noticeExtrasApi.deleteMemo(companyId, noticeId, memo)) }}
  />
}
