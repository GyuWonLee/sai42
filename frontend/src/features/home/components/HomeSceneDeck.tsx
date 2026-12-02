import { animate, AnimatePresence, useIsPresent, useMotionValue, usePresence, useReducedMotion, useTransform, type MotionStyle, type MotionValue } from 'motion/react'
import * as m from 'motion/react-m'
import { ArrowUp, ArrowDown } from 'lucide-react'
import { useEffect, useLayoutEffect, useRef, useState, type ReactNode, type RefObject } from 'react'
import { createHomeWheelGesture } from '../lib/homeWheelGesture'
import '../styles/home-scene-deck.css'

// width: 탭 칸 너비 배율('추천 공고' 네 글자 = 1). 커졌다 작아지는 탭이라 글자 수만큼 칸을 넓혀야 옆 탭과 겹치지 않는다(11-09 '전체 맞춤 공고')
const SCENES = [
  { id: 'recommended', label: '추천 공고', width: 1 },
  { id: 'all', label: '전체 맞춤 공고', width: 1.53 },
  { id: 'interests', label: '관심 분야', width: 1 },
] as const
export type HomeScene = typeof SCENES[number]['id']
const SLIDE_DURATION = .62
const SLIDE_EASE = [.4, 0, .2, 1] as const
const sceneTurn = (from: number, to: number) => to - from
const scenePosition = (offset: number, index: number) => offset + index

function useSceneOffset(index: number, reduced: boolean) {
  const offset = useMotionValue(-index)
  const distance = useMotionValue(1)
  const turn = useRef({ index, offset: -index })
  useLayoutEffect(() => {
    distance.set(Math.max(1, Math.abs(index - turn.current.index)))
    const next = turn.current.offset - sceneTurn(turn.current.index, index)
    turn.current = { index, offset: next }
    if (reduced) { offset.set(next); return }
    // One animation drives both the menu and the outgoing/incoming card panels.
    const slide = animate(offset, next, { duration: SLIDE_DURATION, ease: SLIDE_EASE })
    return () => slide.stop()
  }, [index, offset, distance, reduced])
  return { offset, distance }
}
type Axis = 'x' | 'y'
const slideVariants = (axis: Axis, reduced: boolean) => ({
  enter: (by: number) => ({ x: axis === 'x' && !reduced ? `${by * 100}%` : 0, y: axis === 'y' && !reduced ? `${by * 100}%` : 0 }),
  visible: { x: 0, y: 0 },
  leave: (by: number) => ({ x: axis === 'x' && !reduced ? `${by * -100}%` : 0, y: axis === 'y' && !reduced ? `${by * -100}%` : 0 }),
})

export function homeSceneFrom(params: URLSearchParams): HomeScene {
  const requested = params.get('view')
  if (requested === 'all' || requested === 'interests') return requested
  if (requested === 'recommended') return requested
  return ['filter', 'page', 'unread', 'task', 'info', 'budget', 'due'].some(key => params.has(key)) ? 'all' : 'recommended'
}

type Props = {
  scene: HomeScene; onChange: (scene: HomeScene) => void; toolbar?: ReactNode; filters?: ReactNode
  page: number; pageCount: number; total: number; start: number; end: number; onPageChange: (page: number) => void
  contentKey: string; children: ReactNode
  /** 11-10: 이 값이 바뀌면(분야 · 조건으로 좁히기) 카드를 위아래로 밀지 않고 바로 바꿔 끼움. 쪽 넘김만 움직임 */
  resetKey?: string
}

export default function HomeSceneDeck({ scene, onChange, toolbar, filters, page, pageCount, total, start, end, onPageChange, contentKey, resetKey = '', children }: Props) {
  const reduced = useReducedMotion()
  const sceneIndex = SCENES.findIndex(item => item.id === scene)
  const { offset: sceneOffset, distance: sceneDistance } = useSceneOffset(sceneIndex, !!reduced)
  const deck = useRef<HTMLDivElement>(null)
  const stage = useRef<HTMLDivElement>(null)
  useLayoutEffect(() => {
    const body = deck.current?.closest<HTMLElement>('main.route-content')
    if (body) body.scrollTop = 0
  }, [scene, page])
  const tabs = useRef<(HTMLButtonElement | null)[]>([])
  const lockedUntil = useRef(0)
  const transitionDuration = useRef(0)
  transitionDuration.current = reduced ? 0 : SLIDE_DURATION * 1000
  const current = useRef({ scene, page, pageCount, onChange, onPageChange })
  current.current = { scene, page, pageCount, onChange, onPageChange }
  const last = useRef({ scene, page })
  const direction = useRef(1)
  if (last.current.scene !== scene || last.current.page !== page) {
    direction.current = last.current.scene === scene ? Math.sign(page - last.current.page) : sceneTurn(SCENES.findIndex(item => item.id === last.current.scene), SCENES.findIndex(item => item.id === scene))
    last.current = { scene, page }
  }

  // Cards move vertically within a collection; crossing its edge moves to the adjacent tab horizontally.
  const beginTurn = () => {
    const time = performance.now()
    if (time < lockedUntil.current) return false
    lockedUntil.current = time + transitionDuration.current
    return true
  }
  const chooseScene = (next: HomeScene) => {
    if (current.current.scene === next) return true
    if (!beginTurn()) return false
    current.current.onChange(next)
    return true
  }
  const step = (by: number) => {
    const now = current.current
    const next = now.page + by
    if (next < 1 || next > now.pageCount || !beginTurn()) return false
    now.onPageChange(next)
    return true
  }
  const shiftScene = (by: number) => {
    const index = SCENES.findIndex(item => item.id === current.current.scene)
    const next = SCENES[index + by]
    if (!next) return false
    return chooseScene(next.id)
  }
  const navigation = useRef({ step, shiftScene })
  navigation.current = { step, shiftScene }

  useEffect(() => {
    const root = deck.current
    const surface = stage.current
    if (!root || !surface) return
    const wheelIntent = createHomeWheelGesture()
    let touch: { x: number; y: number } | null = null
    const blocked = (target: Element) => !!target.closest('input, textarea, select, [contenteditable="true"], .assistant-surface, [role="dialog"], [role="listbox"]') || !!document.querySelector('dialog[open], .notice-review-popover, .detail-filter-panel')
    const turn = (axis: Axis, by: number, keyboard = false) => {
      const now = current.current
      const nextPage = now.page + by
      const changesScene = axis === 'x' || nextPage < 1 || nextPage > now.pageCount
      const restoreFocus = keyboard || root.contains(document.activeElement)
      const nextTab = SCENES.findIndex(item => item.id === now.scene) + by
      if (!navigation.current[changesScene ? 'shiftScene' : 'step'](by)) return
      if (restoreFocus) requestAnimationFrame(() => {
        const target = changesScene
          ? tabs.current[nextTab]
          : surface.querySelector<HTMLElement>('[role="tabpanel"]:not([inert])')
        target?.focus({ preventScroll: true })
      })
    }
    const wheel = (event: WheelEvent) => {
      if (!(event.target instanceof Element) || event.ctrlKey || event.metaKey || blocked(event.target)) return
      event.preventDefault()
      const scaleX = event.deltaMode === 1 ? 16 : event.deltaMode === 2 ? surface.clientWidth : 1
      const scaleY = event.deltaMode === 1 ? 16 : event.deltaMode === 2 ? surface.clientHeight : 1
      const intent = wheelIntent({ x: event.deltaX * scaleX, y: event.deltaY * scaleY }, performance.now(), lockedUntil.current)
      if (intent) turn(intent.axis, intent.by)
    }
    const start = (event: TouchEvent) => {
      if (event.touches.length !== 1 || !(event.target instanceof Element) || blocked(event.target)) { touch = null; return }
      touch = { x: event.touches[0].clientX, y: event.touches[0].clientY }
    }
    const end = (event: TouchEvent) => {
      const from = touch
      touch = null
      if (!from || !event.changedTouches[0]) return
      const dx = from.x - event.changedTouches[0].clientX, dy = from.y - event.changedTouches[0].clientY
      if (Math.abs(dx) >= 60 && Math.abs(dx) > Math.abs(dy) * 1.25) turn('x', Math.sign(dx))
      else if (Math.abs(dy) >= 60 && Math.abs(dy) > Math.abs(dx) * 1.25) turn('y', Math.sign(dy))
    }
    const cancelTouch = () => { touch = null }
    const key = (event: KeyboardEvent) => {
      if (event.defaultPrevented || !(event.target instanceof Element) || blocked(event.target) || event.altKey || event.ctrlKey || event.metaKey) return
      const panelFocused = event.target === surface.querySelector('[role="tabpanel"]:not([inert])')
      const by = event.key === 'PageDown' || (panelFocused && event.key === 'ArrowDown') ? 1 : event.key === 'PageUp' || (panelFocused && event.key === 'ArrowUp') ? -1 : 0
      if (by) { event.preventDefault(); turn('y', by, true) }
      else if (panelFocused && (event.key === 'ArrowRight' || event.key === 'ArrowLeft')) {
        event.preventDefault()
        turn('x', event.key === 'ArrowRight' ? 1 : -1, true)
      }
    }
    // Include the heading and footer gaps, not just the card rectangle.
    root.addEventListener('wheel', wheel, { passive: false, capture: true })
    surface.addEventListener('touchstart', start, { passive: true })
    surface.addEventListener('touchend', end, { passive: true })
    surface.addEventListener('touchcancel', cancelTouch, { passive: true })
    root.addEventListener('keydown', key)
    return () => {
      root.removeEventListener('wheel', wheel, true)
      surface.removeEventListener('touchstart', start)
      surface.removeEventListener('touchend', end)
      surface.removeEventListener('touchcancel', cancelTouch)
      root.removeEventListener('keydown', key)
    }
  }, [])

  // 11-12: 전체 맞춤 공고는 한 쪽뿐(2건 이하)이어도 ↑ 1/1 ↓을 계속 보여 준다(사용자). 다른 탭은 여러 쪽일 때만
  const showJump = pageCount > 1 || (scene === 'all' && total > 0)
  return <div ref={deck} className="home-scene-deck" data-view={scene}>
    <header className="home-deck-heading home-inner mx-auto max-w-6xl px-5 sm:px-8">
      <h1 className="sr-only">{SCENES[sceneIndex].label}</h1>
      <SceneNavigation sceneIndex={sceneIndex} tabs={tabs} onSelect={chooseScene} offset={sceneOffset} />
      <SceneTools key={scene} index={sceneIndex} offset={sceneOffset}>{toolbar}</SceneTools>
    </header>
    <div ref={stage} className="home-scene-stage" data-has-jump={showJump || undefined}>
      <AnimatePresence initial={false} custom={direction.current}>
        <Scene key={scene} id={scene} offset={sceneOffset} distance={sceneDistance} reduced={!!reduced} direction={direction.current} contentKey={contentKey} resetKey={resetKey} filters={filters}>{children}</Scene>
      </AnimatePresence>
      {showJump ? <nav className="home-deck-jump" aria-label="공고 목록 처음과 끝으로 이동">
        <button type="button" onClick={() => { if (beginTurn()) onPageChange(1) }} disabled={page === 1} aria-label="공고 목록 맨 위로" title="맨 위로"><ArrowUp size={22} strokeWidth={1.6} aria-hidden /></button>
        {/* 11-09 쪽 표시 A안: 화살표 사이에 지금 쪽(입력해서 바로 이동) / 전체 쪽. 위아래 공간을 더 쓰지 않는다 */}
        <PageInput page={page} pageCount={pageCount} onGo={to => { if (to !== page && beginTurn()) onPageChange(to) }} />
        <button type="button" onClick={() => { if (beginTurn()) onPageChange(pageCount) }} disabled={page === pageCount} aria-label="공고 목록 맨 아래로" title="맨 아래로"><ArrowDown size={22} strokeWidth={1.6} aria-hidden /></button>
      </nav> : null}
    </div>
    <footer className="home-deck-footer home-inner mx-auto max-w-6xl px-5 sm:px-8">
      <p className="sr-only" role="status" aria-live="polite">{SCENES[sceneIndex].label}, 전체 {total}개 중 {total ? start + 1 : 0}번째부터 {end}번째 공고</p>
    </footer>
  </div>
}

function SceneNavigation({ sceneIndex, tabs, onSelect, offset }: { sceneIndex: number; tabs: RefObject<(HTMLButtonElement | null)[]>; onSelect: (scene: HomeScene) => boolean; offset: MotionValue<number> }) {
  return <div className="home-scene-tabs" role="tablist" aria-label="맞춤 공고 보기">
    {SCENES.map((item, index) => <SlidingTab key={item.id} index={index} sceneIndex={sceneIndex} offset={offset} tabs={tabs} onSelect={onSelect} />)}
  </div>
}

function SceneTools({ index, offset, children }: { index: number; offset: MotionValue<number>; children?: ReactNode }) {
  const opacity = useTransform(offset, value => Math.max(0, 1 - Math.abs(scenePosition(value, index))))
  return <m.div className="home-deck-tools" style={{ opacity }}>{children}</m.div>
}

function SlidingTab({ index, sceneIndex, offset, tabs, onSelect }: { index: number; sceneIndex: number; offset: MotionValue<number>; tabs: RefObject<(HTMLButtonElement | null)[]>; onSelect: (scene: HomeScene) => boolean }) {
  const item = SCENES[index]
  // The labels keep their reading order while emphasis moves with the card panel.
  const position = useTransform(offset, value => scenePosition(value, index))
  const emphasis = useTransform(position, value => Math.max(0, 1 - Math.abs(value)))
  const opacity = useTransform(emphasis, value => .6 + .4 * value)
  const scale = useTransform(emphasis, value => .56 + .44 * value)
  const fontWeight = useTransform(emphasis, value => 500 + 250 * value)
  const zIndex = useTransform(emphasis, value => Math.round(value * 10))

  return <m.button ref={node => { tabs.current[index] = node }} type="button" role="tab" className="home-scene-tab"
    id={`home-tab-${item.id}`} aria-controls={`home-scene-${item.id}`} aria-selected={sceneIndex === index} tabIndex={sceneIndex === index ? 0 : -1}
    style={{ opacity, zIndex, '--tab-emphasis': emphasis, '--tab-len': item.width } as MotionStyle}
    onClick={() => onSelect(item.id)} onKeyDown={event => {
      const next = event.key === 'ArrowRight' ? Math.min(index + 1, SCENES.length - 1) : event.key === 'ArrowLeft' ? Math.max(index - 1, 0) : event.key === 'Home' ? 0 : event.key === 'End' ? SCENES.length - 1 : -1
      if (next < 0) return
      event.preventDefault()
      if (onSelect(SCENES[next].id)) tabs.current[next]?.focus({ preventScroll: true })
    }}><m.span className="home-scene-tab-label" style={{ scale, fontWeight }}>{item.label}</m.span></m.button>
}

function Scene({ id, offset, distance, reduced, direction, contentKey, resetKey, filters, children }: { id: HomeScene; offset: MotionValue<number>; distance: MotionValue<number>; reduced: boolean; direction: number; contentKey: string; resetKey: string; filters?: ReactNode; children: ReactNode }) {
  const [present, safeToRemove] = usePresence()
  const index = SCENES.findIndex(item => item.id === id)
  const x = useTransform(() => `${scenePosition(offset.get(), index) / distance.get() * 100}%`)
  useEffect(() => {
    if (present || !safeToRemove) return
    if (!offset.isAnimating()) { safeToRemove(); return }
    return offset.on('animationComplete', safeToRemove)
  }, [present, safeToRemove, offset])
  return <m.section id={present ? `home-scene-${id}` : undefined} role="tabpanel" aria-labelledby={`home-tab-${id}`} tabIndex={0}
    data-scene={id} className="home-scene-panel" aria-hidden={!present} inert={!present} style={{ x }}>
    {filters ? <div className="home-scene-filters home-inner mx-auto max-w-6xl px-5 sm:px-8"><div className="home-deck-filter-row">{filters}</div></div> : null}
    <div className="home-scene-content">
      {/* resetKey가 바뀌면 AnimatePresence를 새로 만들어 이전 카드는 바로 빠지고 새 카드는 그 자리에 바로 나옴 */}
      <AnimatePresence key={resetKey} initial={false} custom={direction}>
        <CardPage key={contentKey} reduced={reduced} direction={direction}>{children}</CardPage>
      </AnimatePresence>
    </div>
  </m.section>
}

function CardPage({ reduced, direction, children }: { reduced: boolean; direction: number; children: ReactNode }) {
  const present = useIsPresent()
  return <m.div className="home-scene-card-page" aria-hidden={!present} inert={!present} custom={direction}
    variants={slideVariants('y', reduced)} initial="enter" animate="visible" exit="leave"
    transition={{ duration: reduced ? 0 : SLIDE_DURATION, ease: SLIDE_EASE }}>
    {children}
  </m.div>
}

/**
 * 쪽 번호 입력(11-09): 지금 쪽 숫자를 눌러 고쳐 쓰고 Enter(또는 칸 밖을 누르면) 그 쪽으로 간다. Esc는 되돌림.
 * 범위 밖 숫자는 1 ~ 마지막 쪽으로 맞추고, 숫자가 아니면 원래 쪽으로 되돌린다
 */
function PageInput({ page, pageCount, onGo }: { page: number; pageCount: number; onGo: (page: number) => void }) {
  const [draft, setDraft] = useState(String(page))
  useEffect(() => { setDraft(String(page)) }, [page])
  const commit = () => {
    const to = Number.parseInt(draft, 10)
    if (!Number.isFinite(to)) { setDraft(String(page)); return }
    const clamped = Math.min(pageCount, Math.max(1, to))
    setDraft(String(clamped))
    onGo(clamped)
  }
  return <label className="home-deck-jump-page">
    <span className="sr-only">쪽 번호, 전체 {pageCount}쪽</span>
    <input type="text" inputMode="numeric" value={draft} aria-label={`쪽 번호 (전체 ${pageCount}쪽)`}
      onChange={event => setDraft(event.target.value.replace(/[^0-9]/g, '').slice(0, 3))}
      onFocus={event => event.currentTarget.select()}
      onBlur={commit}
      onKeyDown={event => {
        event.stopPropagation()
        if (event.key === 'Enter') { event.preventDefault(); commit(); event.currentTarget.blur() }
        else if (event.key === 'Escape') { setDraft(String(page)); event.currentTarget.blur() }
      }} />
    <small aria-hidden>/ {pageCount}</small>
  </label>
}
