import { useEffect, useRef, useState } from 'react'
import { useSearchParams } from 'react-router'
import { useAssistantPage } from '../../chat/components/Assistant'
import PreparationFrame from '../components/PreparationFrame'
import ApiProblem from '../../../shared/ui/ApiProblem'
import PrepSchedule from '../components/PreparationSchedule'
import PreparationNoticeDialog from '../components/PreparationNoticeDialog'
import AssignedItems from '../components/AssignedItems'
import ServerPreparationDialog from '../components/ServerPreparationDialog'
import { useServerPreparation } from '../model/ServerPreparationProvider'
import { createScheduleClock } from '../lib/serverPreparation'
import { today } from '../../notices/lib/noticeFormat'
import { serverSchedule } from '../lib/serverSchedule'
import type { ScheduleScope } from '../lib/preparationSchedule'
import { savedNoticeApi, type SavedNotice } from '../../notices/api/savedNoticeApi'
import { showToast } from '../../../shared/ui/Toast'

export default function ServerPreparationPage() {
  const workspace = useServerPreparation()
  const [params, setParams] = useSearchParams()
  const [now, setNow] = useState(today)
  useEffect(() => { const timer = window.setInterval(() => setNow(today()), 60_000); return () => window.clearInterval(timer) }, [])
  useAssistantPage({ key: 'prepare-server', label: '참여 준비', suggestions: [] })
  const clock = createScheduleClock(now)
  const items = serverSchedule(workspace.preparations, workspace.saved)
  const preparationId = params.get('preparation')
  const noticeId = params.get('notice')
  const savedId = params.get('saved')
  const selectedSaved = workspace.saved.find(item => item.savedNoticeId === savedId)
  const close = () => setParams(current => { const next = new URLSearchParams(current); next.delete('preparation'); next.delete('notice'); next.delete('saved'); return next }, { replace: true, preventScrollReset: true })
  const select = (id: string) => setParams(current => {
    const next = new URLSearchParams(current)
    next.delete('notice'); next.delete('preparation'); next.delete('saved')
    if (id.startsWith('preparation:')) next.set('preparation', id.slice('preparation:'.length))
    else { const row = items.find(item => item.id === id); if (row) { next.set('notice', row.notice.id); next.set('saved', id.slice('saved:'.length)) } }
    return next
  }, { replace: true, preventScrollReset: true })
  const initialScope: ScheduleScope = params.get('tab') === 'scrap' ? 'saved' : params.get('tab') === 'stopped' ? 'stopped' : params.get('tab') === 'done' ? 'completed' : 'all'
  const inaccessible = workspace.saved.filter(s => !s.accessible || !s.notice)
  return <PreparationFrame dialog={<>
    {workspace.enabled && preparationId && <ServerPreparationDialog key={preparationId} preparationId={preparationId} onClose={close} />}
    {!preparationId && noticeId && <PreparationNoticeDialog key={`${noticeId}:${savedId}`} noticeId={noticeId} actions onClose={close} extraActions={selectedSaved && !selectedSaved.currentCompany && <section className="be2-panel"><p className="be2-muted">이전 소속에서 저장한 공고입니다. 아래 저장·준비 시작은 현재 소속 기준으로 적용됩니다.</p><ReleaseSavedNotice saved={selectedSaved} onReleased={close} /></section>} />}
  </>}>
      <>
        <ApiProblem fallbackMessage="준비 현황을 확인하지 못했습니다. 다시 불러온 뒤 시도해 주세요." error={workspace.error} retry={() => void workspace.reload()} />
        {workspace.loading && <p role="status" className="be2-muted">준비 현황을 불러오는 중</p>}
        {workspace.loaded && <AssignedItems onOpen={(id) => select(`preparation:${id}`)} />}
        {workspace.loaded && <PrepSchedule items={items} selectedId={preparationId ? `preparation:${preparationId}` : savedId ? `saved:${savedId}` : items.find(item => item.notice.id === noticeId)?.id} initialScope={initialScope} onSelect={select} clock={clock}
          additionalRows={inaccessible.map(saved => ({ id: `inaccessible:${saved.savedNoticeId}`, content: <div className="sch-unavailable-row"><div><strong>{saved.notice?.title || '공개 정보 확인 불가'}</strong><small>{saved.currentCompany ? '현재 소속에서 저장' : '이전 소속에서 저장'} · 공고 정보 확인 필요</small></div><ReleaseSavedNotice saved={saved} /></div> }))} />}
      </>
  </PreparationFrame>
}

function ReleaseSavedNotice({ saved, onReleased }: { saved: SavedNotice; onReleased?: () => void }) {
  const { changed } = useServerPreparation()
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<Error | null>(null)
  const lock = useRef(false)
  const mounted = useRef(true)
  useEffect(() => { mounted.current = true; return () => { mounted.current = false } }, [])
  async function release() {
    if (lock.current) return
    lock.current = true; setBusy(true); setError(null)
    try {
      const result = await savedNoticeApi.release(saved.noticeId, saved.companyId)
      changed()
      if (mounted.current) { showToast(result.warnings.find(w => w.code === 'PREPARATION_REMAINS_ACTIVE')?.message || '저장을 해제했습니다.'); onReleased?.() }
    } catch (cause) { if (mounted.current) setError(cause as Error) }
    finally { lock.current = false; if (mounted.current) setBusy(false) }
  }
  return <><button type="button" disabled={busy} onClick={() => void release()}>{saved.currentCompany ? '저장 해제' : '이전 소속 저장 해제'}</button><ApiProblem fallbackMessage="준비 현황을 확인하지 못했습니다. 다시 불러온 뒤 시도해 주세요." error={error} /></>
}
