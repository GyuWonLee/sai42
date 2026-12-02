import { Dropdown } from '../../../shared/ui/Dropdown'
import { Bookmark, RefreshCw } from 'lucide-react'
import NoticeActionBar from './NoticeActionBar'
import { useEffect, useRef, useState } from 'react'
import { Link, useNavigate } from '../../../shared/motion/NavigationMotion'
import { useStore } from '../../../app/store'
import { ApiError } from '../../../shared/api/httpClient'
import { problemPresentation } from '../../../shared/api/problemPresentation'
import ApiProblem from '../../../shared/ui/ApiProblem'
import { showToast } from '../../../shared/ui/Toast'
import { savedNoticeApi, type NoticeUserState } from '../api/savedNoticeApi'
import { preparationApi } from '../../preparation/api/preparationApi'
import { useServerPreparation } from '../../preparation/model/ServerPreparationProvider'
import { PREPARATION_STATUS_LABEL } from '../../preparation/lib/serverPreparation'
import type { NoticeApiDetail } from '../api/noticeApi'

export default function ServerNoticeActions({ noticeId, notice, compact = false, disabled = false, listedSaved }: { noticeId: string; notice?: NoticeApiDetail; compact?: boolean; disabled?: boolean; listedSaved?: boolean | null }) {
  const { user, hidden, hide } = useStore()
  const { companyId, enabled, revision, changed, saved, loaded, error: workspaceError, reload } = useServerPreparation()
  const navigate = useNavigate()
  const [remoteState, setState] = useState<NoticeUserState | null>(null)
  const [listedRevision] = useState(revision)
  const savedItem = saved.find(item => item.currentCompany && item.noticeId === noticeId)
  // Use the list snapshot even when an earlier workspace request has completed.
  // After a local save/release, use the refreshed workspace instead of the now-stale list flag.
  // Explicit null means no company context and must not become an unsaved state.
  const compactSaved = listedSaved === null ? null : typeof listedSaved === 'boolean' && revision === listedRevision ? listedSaved : loaded ? !!savedItem : listedSaved
  const state: NoticeUserState | null = compact ? typeof compactSaved === 'boolean' ? { noticeId, saved: compactSaved, savedNoticeId: savedItem?.savedNoticeId ?? null, savedAt: savedItem?.savedAt ?? null, canSave: enabled, preparations: savedItem?.preparations ?? [] } : null : remoteState
  const [error, setError] = useState<Error | null>(null)
  const [busy, setBusy] = useState(false)
  const lock = useRef(false)
  const mounted = useRef(true)
  useEffect(() => { mounted.current = true; return () => { mounted.current = false } }, [])
  const [attempt, retry] = useState(0)
  const [choices, setChoices] = useState<string[]>([])
  const [selected, setSelected] = useState('')
  // 저장 · 숨기기 · 준비는 로그인한 회원 누구나(시연이면 같은 요청이 가짜 서버로 간다)
  const live = !!user && !disabled
  // 공고가 바뀔 때만 비운다. 저장 뒤 다시 불러올 때(revision)는 앞 값을 둔 채 바꿔 끼워 단추가 깜박이지 않게(11-11)
  useEffect(() => { setState(null); setChoices([]); setSelected('') }, [noticeId])
  useEffect(() => {
    setError(null)
    if (!live || compact) return
    const controller = new AbortController()
    savedNoticeApi.state(noticeId, controller.signal).then(value => { if (!controller.signal.aborted) setState(value) }).catch(cause => { if (!controller.signal.aborted) setError(cause) })
    return () => controller.abort()
  }, [noticeId, live, compact, revision, attempt])

  async function perform(action: () => Promise<void>) {
    if (lock.current) return
    lock.current = true; setBusy(true); setError(null)
    try { await action() } catch (cause) { if (mounted.current) setError(cause instanceof Error ? cause : new Error('처리하지 못했습니다.')) }
    finally { lock.current = false; if (mounted.current) setBusy(false) }
  }
  const save = () => perform(async () => {
    if (!state) return
    // 저장은 바로 보이고 실패면 되돌린다
    const before = state
    if (!compact) setState({ ...before, saved: !before.saved })
    try {
      const response = before.saved ? await savedNoticeApi.release(noticeId, companyId) : await savedNoticeApi.save(noticeId)
      showToast(response.warnings.find(w => w.code === 'PREPARATION_REMAINS_ACTIVE')?.message || (before.saved ? '저장을 해제했습니다.' : '공고를 저장했습니다.'))
      changed()
    } catch (cause) { if (mounted.current && !compact) setState(before); throw cause }
  })
  const start = (target = noticeId) => perform(async () => {
    try {
      const started = await preparationApi.start(companyId, target)
      changed()
      if (mounted.current) navigate(`/prepare?preparation=${encodeURIComponent(started.preparationId)}`)
    } catch (cause) {
      if (mounted.current && cause instanceof ApiError && cause.status === 409 && Array.isArray(cause.details.applicationUnitIds)) {
        setChoices(cause.details.applicationUnitIds.filter((id): id is string => typeof id === 'string'))
        setSelected('')
      } else throw cause
    }
  })
  const saveDisabled = !live || !enabled || busy || !state || (!state.saved && !state.canSave)
  const shownError = error ?? (compact ? workspaceError : null)
  const errorMessage = shownError ? problemPresentation(shownError, '저장 상태를 확인하지 못했습니다. 다시 시도해 주세요.').message : ''
  // 숨김은 store의 hide 하나로(11-11): 화면 먼저 바꾸고, 서버 공고면 서버에 보내고 실패하면 되돌린다. 시연 공고(n1 등)는 이 브라우저에만
  const hideNotice = () => hide(noticeId, noticeId in hidden ? null : '')
  const extras = <>
    {(state?.preparations.length ?? 0) > 1 && state?.preparations.map(p => <Link key={p.preparationId} to={`/prepare?preparation=${encodeURIComponent(p.preparationId)}`}>{PREPARATION_STATUS_LABEL[p.status]} 열기{state.preparations.length > 1 && ` · ${notice?.applicationUnits.find(u => u.applicationUnitId === p.opportunityId)?.title || '신청 단위'}`}</Link>)}
    {choices.length > 0 && <fieldset className="be2-unit-picker"><legend>준비할 신청 단위를 선택해 주세요</legend>
      <Dropdown label="신청 단위" placeholder="선택" value={selected} options={choices.map((id, index) => { const unit = notice?.applicationUnits.find(u => u.applicationUnitId === id); return { value: id, label: `${unit?.title || unit?.sourceUnitKey || `${index + 1}번 신청 단위`}${unit?.cancelled ? ' · 취소' : ''}`, disabled: !!unit?.cancelled } })} onChange={setSelected} />
      <button type="button" disabled={!selected || busy} onClick={() => void start(selected)}>선택한 단위로 준비</button>
    </fieldset>}
  </>
  // 공고 상세(11-11): 시연과 같은 단추 줄(NoticeActionBar). 목록 줄의 작은 저장 단추(compact)만 따로
  // 진행 중인 준비가 하나면 단추가 그 준비로 바로 간다(여럿이면 아래 줄 링크로 고른다)
  const active = state?.preparations.filter(p => p.active) ?? []
  if (!compact && notice) return <NoticeActionBar saved={!!state?.saved} hidden={noticeId in hidden} prepareLabel={active.length === 1 ? '참여 준비 이어가기' : '참여 준비 시작'}
    // 처리 중(busy)에도 단추를 흐리게 하지 않는다(깜박임). 두 번 누름은 perform의 lock이 막는다
    saveDisabled={!live || !state || (!state.saved && !state.canSave)} hideDisabled={!live || !enabled} prepareDisabled={!live || !enabled || notice.status === 'CANCELLED'}
    title={!state?.canSave && !state?.saved ? '회사 연결 확인 후 저장할 수 있습니다' : undefined}
    onSave={() => void save()} onHide={hideNotice} onPrepare={() => active.length === 1 ? navigate(`/prepare?preparation=${encodeURIComponent(active[0].preparationId)}`) : void start()}>
    {extras}
    <ApiProblem error={shownError} fallbackMessage="공고 저장·준비 요청을 처리하지 못했습니다. 다시 확인해 주세요." retry={() => retry(v => v + 1)} />
  </NoticeActionBar>
  return <div className={`be2-actions${compact ? ' is-compact' : ''}`}>
    <button type="button" disabled={saveDisabled} aria-label={state?.saved ? '공고 저장 해제' : '공고 저장'} aria-pressed={state?.saved} title={!state?.canSave && !state?.saved ? '회사 연결 확인 후 저장할 수 있습니다' : state?.saved ? '저장 해제' : '공고 저장'} onClick={() => void save()}>
      <Bookmark size={18} fill={state?.saved ? 'currentColor' : 'none'} />
    </button>
    {compact && shownError ? <button type="button" aria-label={`저장 상태 다시 불러오기: ${errorMessage}`} title={errorMessage} onClick={() => { setError(null); void reload() }}><RefreshCw size={16} /></button> : <ApiProblem error={shownError} fallbackMessage="공고 저장·준비 요청을 처리하지 못했습니다. 다시 확인해 주세요." retry={() => retry(v => v + 1)} />}
  </div>
}
