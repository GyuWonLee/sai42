import { useCallback, useEffect, useId, useLayoutEffect, useRef, useState, type CSSProperties, type ReactNode, type RefObject } from 'react'
import { useReducedMotion } from 'motion/react'
import * as m from 'motion/react-m'
import { createNoticeDetailWheelGesture } from '../lib/noticeDetailNavigation'
import { isRepeatedWheelTick } from '../../../shared/motion/sceneWheelGesture'
import { noticeReadingStep, noticeScenePages, preserveNoticeReadingPage, rowReadingPages, type ReadingPage } from '../lib/noticeCardPaging'

type Tab<T extends string> = { value: T; label: string; count?: number; note?: string }
type ReadingPosition = { tab: string; page: number; label?: string; scroll: number }
type Props<T extends string> = {
  tabs: readonly Tab<T>[]; active: T; onChange: (tab: T) => void
  root: RefObject<HTMLDivElement | null>; overviewHeader: ReactNode; panels: Partial<Record<T, ReactNode>>
  revealId?: string | null
  structuredSections?: readonly T[]
  blockGestures?: () => boolean
  readingRows?: (content: HTMLElement, height: number) => ReadingPage[]
  balanceLastPage?: boolean
  rememberReadingPage?: boolean
  pageLabel?: string
  panelHeader?: (tab: T) => ReactNode
  slidePages?: boolean
  visibleTabs?: readonly T[]
  rowListLabel?: string
}
const DURATION = .68
const PAGE_SLIDE_MS = 420
const EASE = [.3, 0, .2, 1] as const
const EMPTY_PAGE: ReadingPage = { top: 0, bottom: 0 }
/** 장 이름: 「참여 자격」, 합친 장은 「참여 자격 · 과업과 실적」 */
const pageName = (page: ReadingPage, fallback: string) => page.label ?? fallback
/** 지금 보이는 긴 장(tall)의 스크롤 칸. 끝에 닿기 전까지는 휠 · 손가락이 그 안을 스크롤한다 */
const tallViewport = (stage: HTMLElement | null) => stage?.querySelector<HTMLElement>('[role="tabpanel"][data-active] .notice-page-viewport[data-tall]') ?? null
const edgeOf = (box: HTMLElement) => ({ top: box.scrollTop <= 1, bottom: box.scrollTop + box.clientHeight >= box.scrollHeight - 1 })

/** Left/right selects a tab. Up/down turns one reading screen within that tab. */
export default function NoticeDetailDeck<T extends string>({ tabs, active, onChange, root, overviewHeader, panels, panelHeader, revealId, structuredSections = [], visibleTabs, rowListLabel, blockGestures, readingRows, balanceLastPage = true, rememberReadingPage = false, pageLabel = '자료', slidePages = false }: Props<T>) {
  const reduced = !!useReducedMotion()
  const tabIndicatorId = useId()
  const [pages, setPages] = useState<Record<string, ReadingPage[]>>({})
  const [positions, setPositions] = useState<Record<string, number>>({})
  // This entry survives Back and reload. Wait for asynchronously loaded sections before restoring it.
  const restoring = useRef<ReadingPosition | undefined>(
    rememberReadingPage ? window.history.state?.noticeReading : undefined,
  )
  const buttons = useRef<(HTMLButtonElement | null)[]>([])
  const stage = useRef<HTMLDivElement>(null)
  const lockedUntil = useRef(0)
  const restoreFocus = useRef(false)
  const index = Math.max(0, tabs.findIndex(tab => tab.value === active))
  // A lazily rendered tab needs its last content until its slide out finishes.
  const lastPanel = useRef({ active, index, content: panels[active] })
  const [departing, setDeparting] = useState<typeof lastPanel.current | null>(null)
  useLayoutEffect(() => {
    const previous = lastPanel.current
    lastPanel.current = { active, index, content: panels[active] }
    if (previous.active !== active) {
      setDeparting(!reduced && panels[previous.active] == null ? previous : null)
    }
  }, [active, index, panels, reduced])
  useEffect(() => {
    if (!departing) return
    const timer = window.setTimeout(() => setDeparting(null), DURATION * 1000)
    return () => window.clearTimeout(timer)
  }, [departing])
  const current = useRef({ tabs, active, onChange, index, reduced, pages, positions, panels, blockGestures })
  current.current = { tabs, active, onChange, index, reduced, pages, positions, panels, blockGestures }
  const reportPages = useCallback((tab: string, value: ReadingPage[]) => {
    const now = current.current
    if (JSON.stringify(now.pages[tab]) === JSON.stringify(value)) return
    const saved = restoring.current
    let position = now.positions[tab] === Infinity ? value.length - 1 : preserveNoticeReadingPage(now.pages[tab] ?? [], value, now.positions[tab] ?? 0)
    if (saved?.tab === tab) {
      const match = saved.label ? value.findIndex(page => page.label === saved.label) : saved.page
      if (match >= 0 && match < value.length) position = match
    }
    setPositions(before => (before[tab] ?? 0) === position ? before : { ...before, [tab]: position })
    setPages(before => ({ ...before, [tab]: value }))
  }, [])
  // 11-16: 소제목(탭)을 누르면 마지막에 보던 장이 아니라 그 탭의 맨 위 장으로
  const select = useCallback((tab: T, page = 0) => {
    const now = current.current
    const same = (now.positions[tab] ?? 0) === page
    if (now.active === tab && same) return
    restoring.current = undefined
    lockedUntil.current = performance.now() + (now.reduced ? 100 : DURATION * 1000)
    if (!same) setPositions(before => ({ ...before, [tab]: page }))
    if (now.active !== tab) now.onChange(tab)
  }, [])
  const selectPage = useCallback((tab: string, requested: number) => {
    const now = current.current
    const page = Math.max(0, Math.min(requested, (now.pages[tab]?.length ?? 1) - 1))
    if (page === (now.positions[tab] ?? 0)) return
    restoring.current = undefined
    lockedUntil.current = performance.now() + (now.reduced ? 100 : slidePages ? PAGE_SLIDE_MS : DURATION * 1000)
    setPositions(before => ({ ...before, [tab]: page }))
  }, [slidePages])
  const step = useCallback((by: number, axis: 'x' | 'y', keyboard = false) => {
    if (performance.now() < lockedUntil.current) return
    const now = current.current
    const next = noticeReadingStep(now.index, now.positions[now.active] ?? 0, now.tabs.map(tab => now.pages[tab.value]?.length ?? 1), by, axis)
    if (!next || (next.section !== now.index && now.blockGestures?.())) return
    if (axis === 'x') {
      restoreFocus.current = keyboard || !!stage.current?.contains(document.activeElement)
      select(now.tabs[next.section].value, next.page)
    } else if (next.section !== now.index) {
      // 세로로 끝까지 읽으면 이웃 탭으로: 다음 탭은 첫 장, 이전 탭은 마지막 장부터(11-10)
      const tab = now.tabs[next.section].value
      restoreFocus.current = keyboard || !!stage.current?.contains(document.activeElement)
      select(tab, by < 0 && !now.panels[tab] ? Infinity : next.page)
    } else selectPage(now.active, next.page)
  }, [select, selectPage])
  useLayoutEffect(() => { window.scrollTo({ top: 0, left: 0, behavior: 'instant' }) }, [])
  useLayoutEffect(() => {
    if (rowListLabel) {
      const tab = buttons.current[index]
      const strip = tab?.closest<HTMLElement>('[role="tablist"]')
      if (tab && strip) {
        const box = tab.getBoundingClientRect(), bounds = strip.getBoundingClientRect()
        if (box.left < bounds.left) strip.scrollLeft += box.left - bounds.left
        else if (box.right > bounds.right) strip.scrollLeft += box.right - bounds.right
      }
    }
    if (restoreFocus.current) {
      restoreFocus.current = false
      stage.current?.querySelector<HTMLElement>('[role="tabpanel"][data-active]')?.focus({ preventScroll: true })
    }
  }, [active, index, reduced, rowListLabel])
  useEffect(() => {
    const surface = root.current
    if (!surface) return
    const wheelIntent = createNoticeDetailWheelGesture(slidePages ? PAGE_SLIDE_MS : DURATION * 1000)
    let touch: { x: number; y: number; axis: 'x' | 'y' | null } | null = null
    const isScrollableNav = (target: Element) => {
      const nav = target.closest<HTMLElement>('.notice-detail-reading-layout .notice-card-nav')
      return !!(nav && nav.scrollHeight > nav.clientHeight + 1 && getComputedStyle(nav).overflowY === 'auto')
    }
    const blocked = (target: EventTarget | null) => !(target instanceof Element)
      || isScrollableNav(target)
      || !!target.closest('input, textarea, select, [contenteditable="true"], [role="dialog"], [role="listbox"], .assistant-surface, .notice-review-popover')
      || !!document.querySelector('dialog[open], [role="dialog"], .notice-review-popover')
    let lastWheelAt = -Infinity, lastWheelY = 0
    let wheelOwner: 'scroll' | 'page' | null = null
    const wheel = (event: WheelEvent) => {
      if (event.ctrlKey || event.metaKey || blocked(event.target)) return
      const scale = event.deltaMode === 1 ? 16 : event.deltaMode === 2 ? surface.clientHeight : 1
      const delta = event.shiftKey && !event.deltaX ? { x: event.deltaY * scale, y: 0 } : { x: event.deltaX * scale, y: event.deltaY * scale }
      if (rowListLabel && Math.abs(delta.x) > Math.abs(delta.y) && (event.target as Element).closest('[role="tablist"]')) return
      // 긴 장: 끝에 닿기 전까지는 그 장 안을 스크롤. 끝까지 굴러온 관성은 넘김으로 쓰지 않는다
      const viewport = tallViewport(stage.current)
      const box = viewport?.contains(event.target as Node) ? viewport : null
      const now = performance.now()
      const elapsed = now - lastWheelAt
      const fresh = Math.sign(delta.y) !== Math.sign(lastWheelY) || isRepeatedWheelTick(delta.y, lastWheelY, elapsed)
      const scrollTail = wheelOwner === 'scroll' && !fresh && elapsed < 240 && Math.abs(delta.y) <= Math.abs(lastWheelY) + 2
      if (fresh || elapsed > 180) wheelOwner = null
      lastWheelAt = now
      lastWheelY = delta.y
      if (box && Math.abs(delta.y) > Math.abs(delta.x)) {
        if (wheelOwner === 'page' || now < lockedUntil.current) { event.preventDefault(); return }
        const edge = edgeOf(box)
        const atEdge = delta.y > 0 ? edge.bottom : edge.top
        if (!atEdge || scrollTail) {
          wheelOwner = 'scroll'
          if (atEdge) event.preventDefault()
          return
        }
      }
      event.preventDefault()
      if (wheelOwner === 'scroll') wheelOwner = null
      const intent = wheelIntent(delta, now, lockedUntil.current)
      if (intent.axis && intent.step) {
        step(intent.step, intent.axis)
        if (lockedUntil.current > now) wheelOwner = 'page'
      }
    }
    let touchEdge: { top: boolean; bottom: boolean } | null = null
    const start = (event: TouchEvent) => {
      const onStrip = rowListLabel && (event.target as Element).closest('[role="tablist"]')
      touch = event.touches.length === 1 && !onStrip && !blocked(event.target) ? { x: event.touches[0].clientX, y: event.touches[0].clientY, axis: null } : null
      const box = tallViewport(stage.current)
      touchEdge = box?.contains(event.target as Node) ? edgeOf(box) : null
    }
    const move = (event: TouchEvent) => {
      if (!touch || event.touches.length !== 1) return
      const dx = touch.x - event.touches[0].clientX, dy = touch.y - event.touches[0].clientY
      if (!touch.axis && Math.max(Math.abs(dx), Math.abs(dy)) > 10) touch.axis = Math.abs(dx) > Math.abs(dy) * 1.3 ? 'x' : 'y'
      // 긴 장의 세로 밀기는 그 장 안 스크롤에 맡긴다
      if (touch.axis === 'y' && touchEdge) return
      if (touch.axis && event.cancelable) event.preventDefault()
    }
    const end = (event: TouchEvent) => {
      const from = touch; touch = null
      if (!from?.axis || !event.changedTouches[0]) return
      const delta = from.axis === 'x' ? from.x - event.changedTouches[0].clientX : from.y - event.changedTouches[0].clientY
      // 긴 장은 밀기를 시작할 때 이미 끝에 닿아 있었을 때만 다음 · 이전 장으로
      if (from.axis === 'y' && touchEdge && !(delta > 0 ? touchEdge.bottom : touchEdge.top)) return
      if (Math.abs(delta) >= 60) step(Math.sign(delta), from.axis)
    }
    const cancel = () => { touch = null }
    const key = (event: KeyboardEvent) => {
      if (event.defaultPrevented || event.altKey || event.ctrlKey || event.metaKey || blocked(event.target)) return
      if (event.target !== document.body && !surface.contains(event.target as Node)) return
      const isPanel = (event.target as Element).matches('[role="tabpanel"]')
      if (isPanel && ['ArrowRight', 'ArrowLeft'].includes(event.key)) {
        event.preventDefault(); step(event.key === 'ArrowRight' ? 1 : -1, 'x', true)
      } else if (['PageDown', 'PageUp'].includes(event.key) || isPanel && ['ArrowDown', 'ArrowUp'].includes(event.key)) {
        event.preventDefault()
        const by = ['ArrowDown', 'PageDown'].includes(event.key) ? 1 : -1
        const box = tallViewport(stage.current)
        // 긴 장은 끝까지 그 안에서 한 화면씩 내린 다음에 다음 장으로
        if (box && !(by > 0 ? edgeOf(box).bottom : edgeOf(box).top)) { box.scrollBy({ top: by * box.clientHeight * .85, behavior: current.current.reduced ? 'auto' : 'smooth' }); return }
        step(by, 'y', true)
      } else if (isPanel && ['Home', 'End'].includes(event.key)) {
        event.preventDefault()
        const now = current.current
        selectPage(now.active, event.key === 'Home' ? 0 : (now.pages[now.active]?.length ?? 1) - 1)
      }
    }
    surface.addEventListener('wheel', wheel, { passive: false, capture: true })
    surface.addEventListener('touchstart', start, { passive: true })
    surface.addEventListener('touchmove', move, { passive: false })
    surface.addEventListener('touchend', end, { passive: true })
    surface.addEventListener('touchcancel', cancel, { passive: true })
    window.addEventListener('keydown', key)
    return () => {
      surface.removeEventListener('wheel', wheel, true)
      surface.removeEventListener('touchstart', start)
      surface.removeEventListener('touchmove', move)
      surface.removeEventListener('touchend', end)
      surface.removeEventListener('touchcancel', cancel)
      window.removeEventListener('keydown', key)
    }
  }, [root, selectPage, step, rowListLabel, slidePages])

  const activePages = pages[active] ?? [EMPTY_PAGE]
  const activePage = Math.min(positions[active] ?? 0, activePages.length - 1)
  useLayoutEffect(() => {
    if (!rememberReadingPage || !pages[active]) return
    const box = stage.current?.querySelector<HTMLElement>('[data-active] .notice-page-viewport')
    if (!box) return
    const reading = pages[active][activePage]
    // Snapshot before navigation, when the viewport still contains the page the user is leaving.
    const remember = () => {
      window.history.replaceState({ ...window.history.state, noticeReading: {
        tab: active, page: activePage, label: reading.label, scroll: box.scrollTop,
      } }, '')
    }
    const leave = (event: MouseEvent) => {
      if (!event.ctrlKey && !event.metaKey && !event.shiftKey && !event.altKey && event.target instanceof Element && event.target.closest('a[href]')) remember()
    }
    document.addEventListener('click', leave, true)
    window.addEventListener('pagehide', remember)
    return () => {
      document.removeEventListener('click', leave, true)
      window.removeEventListener('pagehide', remember)
    }
  }, [rememberReadingPage, pages, active, activePage])
  const deck = <div className="notice-card-deck" style={{ '--notice-card-duration': (reduced ? 0 : DURATION) + 's' } as CSSProperties}>
    <div ref={stage} className="notice-card-stage">
      {tabs.map((tab, tabIndex) => {
        const content = panels[tab.value] ?? (departing?.active === tab.value ? departing.content :
          lastPanel.current.active === tab.value && !reduced ? lastPanel.current.content : null)
        if (content == null) return null
        return <ReadingCard key={tab.value} tab={tab} first={tabIndex === 0} active={active === tab.value} offset={tabIndex - index}
        header={panelHeader?.(tab.value)}
        entryOffset={tabIndex - lastPanel.current.index} slidePages={slidePages} restoring={restoring}
        reduced={reduced} reportPages={reportPages} pages={pages[tab.value]} requestedPage={positions[tab.value] ?? 0}
        onPage={selectPage} revealId={revealId} rowList={!!rowListLabel} readingRows={readingRows} balanceLastPage={balanceLastPage} structured={structuredSections.includes(tab.value)}>
        {tabIndex === 0 ? <>{overviewHeader}<div className="notice-card-summary">{content}</div></> : <>
          <div className="notice-card-content">{content}</div>
        </>}
      </ReadingCard>
      })}
    </div>
    <nav className="notice-card-nav" aria-label={(rowListLabel ?? '공고 상세') + ' 바로가기'}>
      <div role="tablist" aria-label={rowListLabel ?? '공고 상세'}>
        {tabs.map((tab, tabIndex) => {
          const reading = pages[tab.value] ?? [EMPTY_PAGE]
          const page = Math.min(positions[tab.value] ?? 0, reading.length - 1)
          return <div className="notice-card-nav-item" key={tab.value} hidden={visibleTabs && !visibleTabs.includes(tab.value)}>
            <button type="button" role="tab" id={'notice-tab-' + tab.value} ref={node => { buttons.current[tabIndex] = node }}
              aria-controls={'notice-panel-' + tab.value} aria-selected={active === tab.value} tabIndex={active === tab.value ? 0 : -1}
              onClick={() => select(tab.value)} onKeyDown={event => {
                const next = event.key === 'ArrowRight' ? Math.min(tabIndex + 1, tabs.length - 1)
                  : event.key === 'ArrowLeft' ? Math.max(tabIndex - 1, 0)
                    : event.key === 'Home' ? (visibleTabs ? tabs.findIndex(t => t.value === visibleTabs[0]) : 0)
                    : event.key === 'End' ? (visibleTabs ? tabs.findIndex(t => t.value === visibleTabs.at(-1)) : tabs.length - 1) : -1
                if (next < 0) return
                event.preventDefault(); select(tabs[next].value); requestAnimationFrame(() => buttons.current[next]?.focus({ preventScroll: true }))
              }}><span className="notice-card-dot" aria-hidden /><span>{tab.label}</span>{tab.note && <span className="document-tab-count">{tab.note}</span>}{tab.count !== undefined && <span className="document-tab-count">{tab.count}</span>}
              {panelHeader && active === tab.value && <m.span aria-hidden className="notice-list-tab-indicator" layoutId={tabIndicatorId} transition={{ duration: reduced ? 0 : DURATION, ease: EASE }} />}
            </button>
            {/* 점 대신 장 이름(11-10): 지금 몇 번째 장인지와 그 장에 무엇이 있는지 */}
            {!rowListLabel && active === tab.value && reading.length > 1 && <div className="notice-reading-pages is-named is-pages" aria-label={tab.label + ' 장 목록'}>
              {reading.map((item, i) => <button key={i} type="button"
                aria-current={page === i ? 'page' : undefined} onClick={() => selectPage(tab.value, i)}>{pageName(item, tab.label)}</button>)}
            </div>}
            {/* 11-12: 넓은 화면(세로 목차)에서는 모든 탭의 소제목을 늘 보인다. 누르면 그 탭 · 그 소제목이 든 장으로 */}
            {!rowListLabel && (() => {
              const names = reading.flatMap((item, i) => pageName(item, tab.label).split(' · ').map(name => ({ name, i })))
              if (!names.length || (names.length === 1 && names[0].name === tab.label)) return null
              return <div className="notice-reading-pages is-named is-sections" aria-label={tab.label + ' 소제목'}>
                {names.map(({ name, i }) => <button key={name + i} type="button"
                  aria-current={active === tab.value && page === i ? 'page' : undefined}
                  onClick={() => { if (active === tab.value) selectPage(tab.value, i); else select(tab.value, i) }}>{name}</button>)}
              </div>
            })()}
          </div>
        })}
      </div>
    </nav>
    {rowListLabel && activePages.length > 1 && <div className="document-page-steps" aria-label={pageLabel + ' 쪽 이동'}>
        <button type="button" disabled={!activePage} onClick={() => selectPage(active, activePage - 1)} aria-label={'이전 ' + pageLabel + ' 쪽'}>↑</button>
        <span>{activePage + 1} / {activePages.length}</span>
        <button type="button" disabled={activePage === activePages.length - 1} onClick={() => selectPage(active, activePage + 1)} aria-label={'다음 ' + pageLabel + ' 쪽'}>{activePages[activePage + 1]?.label && <span>다음 · {activePages[activePage + 1].label} </span>}↓</button>
      </div>}
    <p className="sr-only" role="status" aria-live="polite">{tabs[index].label}{activePages[activePage]?.label && activePages[activePage].label !== tabs[index].label && ' · ' + activePages[activePage].label}{activePages.length > 1 && ' · ' + (activePage + 1) + '/' + activePages.length + ' 화면'}</p>
  </div>
  return rowListLabel ? deck : <div className="notice-detail-reading-layout">
    {deck}
  </div>
}

function ReadingCard({ tab, first, active, offset, entryOffset, reduced, reportPages, pages = [EMPTY_PAGE], requestedPage, onPage, revealId, children, header, structured, rowList, readingRows, balanceLastPage, slidePages, restoring }: {
  slidePages: boolean; balanceLastPage: boolean; header?: ReactNode
  restoring: RefObject<ReadingPosition | undefined>
  tab: Tab<string>; first: boolean; active: boolean; offset: number; entryOffset: number; reduced: boolean; revealId?: string | null; children: ReactNode; structured: boolean
  pages?: ReadingPage[]; requestedPage: number; onPage: (tab: string, page: number) => void; rowList: boolean; readingRows?: (content: HTMLElement, height: number) => ReadingPage[]
  reportPages: (tab: string, pages: ReadingPage[]) => void
}) {
  const viewport = useRef<HTMLDivElement>(null)
  const flow = useRef<HTMLDivElement>(null)
  const page = Math.min(requestedPage, pages.length - 1)
  const reading = pages[page] ?? EMPTY_PAGE
  const lastReading = useRef({ page, reading })
  const scrollOffset = useRef(0)
  useLayoutEffect(() => {
    const previous = lastReading.current
    lastReading.current = { page, reading }
    const box = viewport.current
    const content = flow.current
    const slice = content?.parentElement
    if (!box || !content || !slice) return
    const saved = restoring.current
    if (active && saved?.tab === tab.value && reading.bottom > 0 &&
        (saved.label ? reading.label === saved.label : page === saved.page)) {
      box.scrollTop = saved.scroll
      scrollOffset.current = box.scrollTop
      restoring.current = undefined
      return
    }
    if (page === previous.page) return
    const previousHeight = previous.reading.bottom - previous.reading.top
    const nextHeight = reading.bottom - reading.top
    const previousScroll = previous.reading.tall ? scrollOffset.current : 0
    const viewHeight = box.clientHeight
    const nextScroll = reading.tall && page < previous.page ? Math.max(0, nextHeight - viewHeight) : 0
    scrollOffset.current = nextScroll
    if (reduced || !active) { box.scrollTop = nextScroll; return }
    if (!slidePages) {
      box.scrollTop = nextScroll
      const fade = slice.animate([{ opacity: 0 }, { opacity: 1 }], { duration: 220 })
      return () => fade.cancel()
    }

    // 긴 장도 현재 보이는 줄에서 이어 넘기고, 전환이 끝나면 도착한 줄에서 스크롤을 이어 간다.
    slice.style.setProperty('--turn-height', viewHeight + 'px')
    box.scrollTop = 0
    const timing = { duration: PAGE_SLIDE_MS, easing: 'cubic-bezier(.3, 0, .2, 1)', fill: 'both' as const }
    const move = content.animate([
      { transform: `translateY(${-previous.reading.top - previousScroll}px)` },
      { transform: `translateY(${-reading.top - nextScroll}px)` },
    ], timing)
    const clip = slice.animate([
      { clipPath: `inset(0 0 ${Math.max(0, viewHeight - previousHeight)}px)` },
      { clipPath: `inset(0 0 ${Math.max(0, viewHeight - nextHeight)}px)` },
    ], timing)
    const settle = () => {
      move.cancel()
      clip.cancel()
      slice.style.removeProperty('--turn-height')
      box.scrollTop = nextScroll
      scrollOffset.current = box.scrollTop
    }
    move.onfinish = settle
    return () => {
      if (move.playState !== 'idle') settle()
    }
  }, [reading, slidePages, reduced, active, page, tab.value, restoring])

  useLayoutEffect(() => {
    const box = viewport.current, content = flow.current
    if (!box || !content) return
    let frame = 0, disposed = false
    const measure = () => {
      frame = 0
      const origin = content.getBoundingClientRect().top
      if (rowList) {
        let height = Math.max(1, box.clientHeight - 2)
        // If hiding the pager would let the entire list fit, reclaim its row before splitting.
        const pager = box.closest('[data-auto-page-controls]')?.querySelector<HTMLElement>('.document-page-steps')
        if (pager?.parentElement && content.scrollHeight > height) {
          const singlePageHeight = height + pager.offsetHeight + parseFloat(getComputedStyle(pager.parentElement).rowGap)
          if (content.scrollHeight <= singlePageHeight) height = singlePageHeight
        }
        const rows: ReadingPage[] = readingRows?.(content, height) ?? [...content.querySelectorAll('[data-document-row]')].map(row => {
          const rect = row.getBoundingClientRect()
          return { top: rect.top - origin, bottom: rect.bottom - origin }
        })
        const pages = rowReadingPages(content.scrollHeight, height, rows, balanceLastPage)
        for (const page of pages) {
          const label = rows.find(row => row.label && row.top >= page.top && row.top < page.bottom)?.label
          if (label) page.label = label
        }
        reportPages(tab.value, pages)
        return
      }
      const visible = (element: Element) => !element.closest('[hidden]') && element.getBoundingClientRect().height > 0
      const scenes = [...content.querySelectorAll<HTMLElement>('[data-reading-scene]')].filter(visible)
        .map(element => {
          const style = getComputedStyle(element)
          return { top: Math.max(0, element.getBoundingClientRect().top - origin), label: element.dataset.readingScene || tab.label, inset: (parseFloat(style.borderTopWidth) || 0) + (parseFloat(style.paddingTop) || 0) }
        })
      reportPages(tab.value, noticeScenePages(content.scrollHeight, Math.max(1, box.clientHeight - 2), [], scenes))
    }
    const schedule = () => { if (!disposed && !frame) frame = requestAnimationFrame(measure) }
    const resize = new ResizeObserver(schedule), mutation = new MutationObserver(schedule)
    resize.observe(box); resize.observe(content)
    mutation.observe(content, { childList: true, subtree: true, characterData: true, attributes: true, attributeFilter: ['hidden', 'open'] })
    measure()
    document.fonts.ready.then(schedule)
    return () => { disposed = true; resize.disconnect(); mutation.disconnect(); cancelAnimationFrame(frame) }
  }, [reportPages, tab.value, tab.label, rowList, readingRows, balanceLastPage])
  useEffect(() => {
    const content = flow.current
    if (!active || !content || pages[0]?.bottom === 0) return
    // An inline form can gain focus before its resize has been measured.
    const focused = document.activeElement
    const target = focused && content.contains(focused) ? focused : revealId ? document.getElementById(revealId) : null
    if (!target || !content.contains(target)) return
    const top = target.getBoundingClientRect().top - content.getBoundingClientRect().top
    const found = pages.findIndex(item => top >= item.top - 1 && top < item.bottom)
    if (found >= 0) onPage(tab.value, found)
  }, [active, revealId, pages, onPage, tab.value])
  return <m.article className={'notice-detail-card' + (first ? ' is-summary' : '')}
    id={'notice-panel-' + tab.value} role="tabpanel" aria-labelledby={'notice-tab-' + tab.value}
    tabIndex={active ? 0 : -1} inert={!active} aria-hidden={!active} data-active={active || undefined}
    data-page={page} data-page-count={pages.length}
    style={header ? { transform: 'translateX(' + offset * 100 + '%)' } : undefined}
    initial={!header && active && !reduced && entryOffset ? { x: (Math.sign(entryOffset) * 102) + '%' } : false}
    animate={header ? undefined : { x: reduced ? 0 : (offset * 102) + '%' }} transition={{ duration: reduced ? 0 : DURATION, ease: EASE }}>
    <div className={'notice-card-body' + (structured ? ' has-scenes' : '') + (tab.value === 'files' ? ' notice-api-files' : '')}>
      {header}
      {structured && <header className="notice-scene-heading"><h2>{pageName(reading, tab.label)}</h2></header>}
      {/* 긴 장(tall)은 이 칸 안에서 스크롤한다(11-10) */}
      <div ref={viewport} className="notice-page-viewport" data-tall={reading.tall || undefined}
        onScroll={event => { scrollOffset.current = event.currentTarget.scrollTop }}>
        <div className="notice-reading-slice" style={{ height: `var(--turn-height, ${Math.max(0, reading.bottom - reading.top)}px)` }}>
          <div ref={flow} className="notice-page-flow" style={{ transform: 'translateY(' + -reading.top + 'px)' }}
            onFocusCapture={event => {
              if (!active || !flow.current) return
              const top = event.target.getBoundingClientRect().top - flow.current.getBoundingClientRect().top
              const found = pages.findIndex(item => top >= item.top - 1 && top < item.bottom)
              if (found >= 0 && found !== page) onPage(tab.value, found)
            }}>{children}</div>
        </div>
      </div>
    </div>
  </m.article>
}
