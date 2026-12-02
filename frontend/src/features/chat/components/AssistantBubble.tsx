import { ChevronRight, X } from 'lucide-react'
import { financeReady } from '../../company/lib/finance'
import { useEffect, useRef, useState } from 'react'
import { useLocation } from 'react-router'
import { Link } from '../../../shared/motion/NavigationMotion'
import { Button, buttonClass } from '../../../shared/ui/Button'
import AssistantComposer from './AssistantComposer'
import { useStore } from '../../../app/store'
import { useAccess } from '../../auth/components/CompanyAccess'
import { CHAT_HINTS } from '../api/chatSource'
import type { Notice } from '../../notices/data/notices'
import { nudgeMemo, pickNudge, type Nudge } from '../lib/assistantSuggestions'
import { assistantPromptPolicy, PROMPT_IDLE_MS, PROMPT_VISIBLE_MS } from '../lib/assistantPromptPolicy'

const DONE_MS = 4500
type Bubble = { kind: 'hint' } | { kind: 'nudge'; nudge: Nudge } | { kind: 'done'; text: string } | null

/**
 * 선제 질문은 입력창과 독립된 말풍선으로, 답변 선택지는 클릭하면 보여 준다.
 * 모든 화면에서 같은 입력창을 유지하고, 전송하면 우측 대화 패널을 연다.
 * · 조작이 멈춘 뒤 한 번만 제안한다. 탭 전환·재방문·입력 중에는 반복하지 않는다.
 * · 일반 안내도 노출 한도에 포함한다. 펼치거나 읽는 동안에는 자동으로 닫지 않는다.
 * 대화 로직(질문 보내기 · 답변)은 Assistant에서 처리한다.
 */
export function AssistantBubble({ page, open, onToggle, draft, onDraft, onAsk, sendNotice, accessPending, busy = false, onStop }: {
  page: { key: string; label: string; notice?: Notice }
  open: boolean
  onToggle: () => void
  draft: string
  onDraft: (value: string) => void
  onAsk: (question: string) => void
  sendNotice?: string | null
  accessPending?: boolean
  busy?: boolean
  onStop?: () => void
}) {
  const { user, notices, answers, deferred, edits, preparing, answer } = useStore()
  // 회사 정보를 묻는 말풍선(nudge)은 회사 확인 뒤에만, 대화 입력 · 기록은 관리자 후보도 쓴다
  const { locked, chatLocked } = useAccess()
  const { pathname, search } = useLocation()
  const [bubble, setBubble] = useState<Bubble>(null)
  const [answering, setAnswering] = useState(false)
  const bubbleRoot = useRef<HTMLDivElement>(null)
  const dockRoot = useRef<HTMLDivElement>(null)
  const viewer = user?.id ?? 'preview'
  const bubbleVisible = !!bubble && !open && !chatLocked && (bubble.kind === 'hint' || !locked) && !draft.trim()

  // 화면에 맞는 공고: 공고 상세는 그 공고, 참여 준비는 준비 중인 공고, 그 밖은 전체
  const scope = page.notice ? [page.notice] : page.key.startsWith('prepare') ? notices.filter((n) => preparing.includes(n.id)) : notices
  const financeSaved = financeReady(edits['finance:form'])
  const next = locked ? null : pickNudge({ notices: scope, answers, deferred, financeSaved, snoozed: nudgeMemo.snoozed })
  const starter = page.key.startsWith('prepare')
    ? { question: preparing.length ? '남은 서류부터 같이 확인할까요?' : '어떤 공고부터 준비할지 같이 살펴볼까요?', request: preparing.length ? '제출 서류를 다시 알려 주십시오' : '먼저 검토할 공고를 알려 주십시오' }
    : page.notice
      ? { question: '이 공고의 참여 조건부터 같이 확인할까요?', request: '이 공고의 참여 자격과 준비할 서류를 알려 주십시오' }
      : page.key.startsWith('company')
        ? { question: '우리 회사에서 더 확인할 정보를 살펴볼까요?', request: '회사 정보에서 더 채우면 좋은 항목을 알려 주십시오' }
        : { question: '우리 회사가 검토할 공고를 같이 찾아볼까요?', request: '우리 회사가 참여할 수 있는 공고를 알려 주십시오' }

  const hintKey = page.notice ? 'notice' : page.key.startsWith('prepare') ? 'prepare' : page.key.startsWith('company') ? 'company' : 'home'
  const latest = useRef({ next, hintKey, open, draft, pageReady: page.key !== 'app' })
  latest.current = { next, hintKey, open, draft, pageReady: page.key !== 'app' }

  // Wheel-driven cards do not dispatch scroll, so listen to intent as well as document scrolling.
  useEffect(() => {
    setBubble(null)
    setAnswering(false)
    if (chatLocked || !CHAT_HINTS) return
    let timer: number | undefined
    const decide = () => {
      const now = latest.current
      // 11-09: 회사 정보 화면에서는 말풍선 질문을 띄우지 않는다(같은 질문을 '먼저 채울 정보' 탭에서 이미 묻고, 화면이 어수선해 보여서 — 사용자 결정)
      if (now.hintKey === 'company') return
      if (!now.pageReady || now.open || now.draft.trim() || document.hidden
        || document.activeElement?.matches('input, textarea, select, [contenteditable="true"]')) return
      // If the right-hand slot cannot fit, keep the composer available without an automatic overlay.
      const surface = dockRoot.current?.closest('.assistant-surface')
      if ((surface?.getBoundingClientRect().width ?? 0) < 760) return
      const overlays = document.querySelectorAll<HTMLElement>('dialog[open], [role="dialog"], [role="listbox"], [role="menu"], .detail-filter-panel, .notice-review-popover')
      if (Array.from(overlays).some(element => !element.closest('[hidden], [inert]') && element.getClientRects().length > 0)) return
      const promptKey = now.next ? `nudge:${now.next.key}` : `hint:${now.hintKey}`
      if (now.next && !nudgeMemo.canShow()) return
      if (!assistantPromptPolicy.shown(viewer, pathname, promptKey, Date.now())) return
      if (now.next) { nudgeMemo.shown(); setBubble({ kind: 'nudge', nudge: now.next }) }
      else setBubble({ kind: 'hint' })
    }
    const schedule = () => { window.clearTimeout(timer); timer = window.setTimeout(decide, PROMPT_IDLE_MS) }
    const activity = (event: Event) => {
      if (event.target instanceof Element && event.target.closest('.assistant-bubble')) return
      setBubble(null)
      setAnswering(false)
      schedule()
    }
    const events = ['wheel', 'scroll', 'touchmove', 'pointerdown', 'keydown', 'focusin', 'focusout', 'visibilitychange'] as const
    events.forEach(event => document.addEventListener(event, activity, { capture: true, passive: true }))
    const surface = dockRoot.current?.closest('.assistant-surface')
    let width = surface?.getBoundingClientRect().width ?? 0
    const resize = new ResizeObserver(([entry]) => {
      if (Math.abs(entry.contentRect.width - width) < 1) return
      width = entry.contentRect.width
      setBubble(null); setAnswering(false); schedule()
    })
    if (surface) resize.observe(surface)
    schedule()
    return () => {
      window.clearTimeout(timer)
      resize.disconnect()
      events.forEach(event => document.removeEventListener(event, activity, true))
    }
  }, [pathname, search, page.key, viewer, chatLocked])

  // An untouched prompt expires; hover, keyboard focus, and explicit answers keep it available.
  useEffect(() => {
    if (!bubble || answering) return
    let timer: number
    const expire = () => {
      if (bubbleRoot.current?.matches(':hover, :focus-within')) { timer = window.setTimeout(expire, 1000); return }
      setBubble(null)
    }
    timer = window.setTimeout(expire, bubble.kind === 'done' ? DONE_MS : PROMPT_VISIBLE_MS)
    return () => window.clearTimeout(timer)
  }, [bubble, answering])
  useEffect(() => { if (open || draft.trim()) { setBubble(null); setAnswering(false) } }, [open, draft])

  const reply = (nudge: Extract<Nudge, { kind: 'question' }>, value: 'yes' | 'no' | 'unknown', label: string) => {
    answer(nudge.key as Parameters<typeof answer>[0], value)
    setAnswering(false)
    setBubble({ kind: 'done', text: value === 'unknown' ? '확인 필요로 남겼어요.' : `“${label}”로 반영했어요.` })
  }
  const later = (key: string) => { nudgeMemo.snooze(key); assistantPromptPolicy.dismiss(viewer, Date.now()); setBubble(null); setAnswering(false) }
  const dismiss = () => {
    if (bubble?.kind === 'nudge') later(bubble.nudge.key)
    else { assistantPromptPolicy.dismiss(viewer, Date.now()); setBubble(null); setAnswering(false) }
  }
  const prompt = bubble?.kind === 'nudge'
    ? bubble.nudge.kind === 'question' ? bubble.nudge.question.question : '매출액·신용평가 정보를 확인할까요?'
    : starter.question

  return (
    <>
      {bubble && bubbleVisible && (
        <div ref={bubbleRoot} role={bubble.kind === 'done' ? 'status' : 'group'} aria-label="사이42 제안" className="assistant-bubble" data-kind={bubble.kind} data-expanded={answering || undefined}
          onKeyDown={event => { if (event.key === 'Escape') { event.preventDefault(); event.stopPropagation(); dismiss() } }}>
          <button type="button" aria-label="말풍선 닫기" onClick={dismiss} className="assistant-bubble-close"><X className="size-3.5" aria-hidden /></button>
          {bubble.kind !== 'done' && <button type="button" className="assistant-bubble-prompt"
            title={prompt}
            aria-expanded={bubble.kind === 'nudge' ? answering : undefined} aria-controls={bubble.kind === 'nudge' ? 'assistant-suggestion-details' : undefined}
            onClick={() => { if (bubble.kind === 'nudge') setAnswering(!answering); else { onAsk(starter.request); onDraft('') } }}>
            <span>{prompt}</span><ChevronRight size={14} aria-hidden />
          </button>}
          {bubble.kind === 'done' && <p>{bubble.text}</p>}
          {answering && bubble.kind === 'nudge' && <div id="assistant-suggestion-details" className="assistant-bubble-details">
          {bubble.nudge.kind === 'question' && (() => {
            const n = bubble.nudge
            return <>
              <p className="assistant-bubble-lead">참여 조건 확인 · 관련 공고 <b>{n.gain}</b>건</p>
              <div className="assistant-bubble-actions">
                {n.question.options.map((o, i) => <Button key={o.value} variant={i === 0 ? 'fill' : 'line'} size="sm" onClick={() => reply(n, o.value, o.label)}>{n.question.yesNo ? (o.value === 'yes' ? '예' : '아니요') : o.label}</Button>)}
                <Button variant="line" size="sm" type="button" onClick={() => reply(n, 'unknown', '모름')}>모름</Button>
                <button type="button" className="is-quiet" onClick={() => later(n.key)}>나중에</button>
              </div>
            </>
          })()}
          {bubble.nudge.kind === 'finance' && <>
            <p className="assistant-bubble-lead">재무 정보 확인 · 관련 공고 <b>{bubble.nudge.gain}</b>건</p>
            <div className="assistant-bubble-actions">
              <Link to="/company?tab=finance" className={buttonClass('fill', 'sm')} onClick={() => setBubble(null)}>입력하기</Link>
              <button type="button" className="is-quiet" onClick={() => later('finance')}>나중에</button>
            </div>
          </>}
          </div>}
        </div>
      )}
      <div ref={dockRoot} id="assistant-mini-preview" className="assistant-bubble-dock" hidden={open} inert={open}>
        {!open && <AssistantComposer value={draft} onChange={onDraft} onSend={onAsk} onHistory={!chatLocked ? onToggle : undefined} disabled={chatLocked} sendNotice={sendNotice} accessPending={accessPending} busy={busy} onStop={onStop} placeholder={chatLocked ? '회사 확인 후 사용할 수 있습니다' : '사이42에게 물어보세요'} />}
      </div>
    </>
  )
}
