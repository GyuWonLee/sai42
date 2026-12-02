import { useCallback, useId, useLayoutEffect, useRef, useState, type ReactNode } from 'react'
import { ChevronLeft, ChevronRight } from 'lucide-react'
import { useReducedMotion } from 'motion/react'
import * as m from 'motion/react-m'
import { useScheduleGesture } from './useScheduleGesture'
import { preparationPageForRow, preparationReadingPages, type PreparationReadingPage } from '../lib/preparationPaging'

const DURATION = .78
const EASE = [.3, 0, .2, 1] as const

/** The date axis and composer stay in place while complete notice rows turn pages. */
export default function PreparationSchedulePager({ rows, header, footer }: {
  rows: { id: string; content: ReactNode }[]; header?: ReactNode; footer?: ReactNode
}) {
  const id = useId()
  const flow = useRef<HTMLDivElement>(null)
  const nav = useRef<HTMLDivElement>(null)
  const reduced = !!useReducedMotion()
  const [layout, setLayout] = useState<{ page: number; pages: PreparationReadingPage[] }>({ page: 0, pages: [] })
  const current = useRef(layout)
  const lockedUntil = useRef(0)
  const viewport = useScheduleGesture<HTMLDivElement>('x', by => {
    if (performance.now() >= lockedUntil.current) select(current.current.page + by)
  }, layout.pages.length > 1)
  const rowKey = rows.map(row => row.id).join('|')
  useLayoutEffect(() => { current.current = layout }, [layout])

  useLayoutEffect(() => {
    const box = viewport.current, content = flow.current
    if (!box || !content) return
    let frame = 0, disposed = false
    const measure = () => {
      frame = 0
      if (!box.clientHeight) return
      const heights = Array.from(content.children, row => row.getBoundingClientRect().height)
      box.style.setProperty('--schedule-row-height', `${Math.ceil(Math.max(0, ...heights))}px`)
      const next = preparationReadingPages(heights, box.clientHeight)
      setLayout(before => {
        if (JSON.stringify(before.pages) === JSON.stringify(next)) return before
        const firstRow = before.pages[before.page]?.start ?? 0
        return { pages: next, page: preparationPageForRow(next, firstRow) }
      })
    }
    const schedule = () => { if (!disposed && !frame) frame = requestAnimationFrame(measure) }
    const resize = new ResizeObserver(schedule)
    resize.observe(box); resize.observe(content)
    Array.from(content.children).forEach(row => resize.observe(row))
    measure()
    document.fonts.ready.then(schedule)
    return () => { disposed = true; resize.disconnect(); cancelAnimationFrame(frame) }
  }, [rowKey])

  const select = useCallback((page: number, keyboard = false) => {
    const now = current.current
    const next = Math.max(0, Math.min(page, now.pages.length - 1))
    if (next === now.page) return
    lockedUntil.current = performance.now() + (reduced ? 0 : DURATION * 1000)
    if (viewport.current?.contains(document.activeElement)) viewport.current.focus({ preventScroll: true })
    setLayout(before => ({ ...before, page: next }))
    if (keyboard) requestAnimationFrame(() => nav.current?.querySelector<HTMLElement>(`[data-page="${next}"]`)?.focus({ preventScroll: true }))
  }, [reduced])

  const reading = layout.pages[layout.page]
  const count = layout.pages.length
  const firstTab = Math.max(0, Math.min(layout.page - 2, count - 5))
  const visibleTabs = Array.from({ length: Math.min(5, count) }, (_, offset) => firstTab + offset)
  const transition = { duration: reduced ? 0 : DURATION, ease: EASE }
  return <div className="sch-board">
    {header}
    <div ref={viewport} id={id} className="sch-page-viewport" role={count > 1 ? 'tabpanel' : 'region'} aria-label={`공고 일정 ${layout.page + 1}페이지`} aria-labelledby={count > 1 ? `${id}-tab-${layout.page}` : undefined} tabIndex={-1}
      onKeyDown={event => {
        if (event.defaultPrevented || event.altKey || event.ctrlKey || event.metaKey || (event.target as Element).closest('input, textarea, select')) return
        if (event.key === 'PageDown' || event.key === 'PageUp') {
          event.preventDefault(); select(layout.page + (event.key === 'PageDown' ? 1 : -1))
        }
      }}>
      <m.div className="sch-page-slice" initial={false}
        animate={{ clipPath: reading ? `inset(0 0 calc(100% - ${reading.bottom - reading.top}px) 0)` : 'inset(0)' }} transition={transition}>
        <m.div ref={flow} className="sch-page-flow" initial={false} animate={{ y: -(reading?.top ?? 0) }} transition={transition}>
          {rows.map((row, index) => {
            const hidden = !!reading && (index < reading.start || index >= reading.end)
            return <div key={row.id} className="sch-page-row" inert={hidden} aria-hidden={hidden || undefined}>{row.content}</div>
          })}
        </m.div>
      </m.div>
    </div>
    <div className="sch-footer">
      {footer}
      {count > 1 && <nav ref={nav} className="sch-page-tabs" aria-label="공고 일정 페이지">
        <button type="button" aria-label="이전 일정 페이지" disabled={layout.page === 0} onClick={() => select(layout.page - 1)}><ChevronLeft size={16} aria-hidden /></button>
        <div role="tablist" aria-label="일정 페이지 선택">
        {visibleTabs.map(page => <button type="button" key={page} role="tab" id={`${id}-tab-${page}`} data-page={page} aria-controls={id} aria-selected={layout.page === page} aria-label={`${page + 1}페이지`} tabIndex={layout.page === page ? 0 : -1}
          onClick={() => select(page)} onKeyDown={event => {
            const next = event.key === 'ArrowRight' ? page + 1 : event.key === 'ArrowLeft' ? page - 1 : event.key === 'Home' ? 0 : event.key === 'End' ? count - 1 : -1
            if (next < 0) return
            event.preventDefault(); select(next, true)
          }}>{page + 1}</button>)}
        </div>
        <button type="button" aria-label="다음 일정 페이지" disabled={layout.page === count - 1} onClick={() => select(layout.page + 1)}><ChevronRight size={16} aria-hidden /></button>
      </nav>}
    </div>
    <p className="sr-only" role="status">{count > 1 ? `${count}페이지 중 ${layout.page + 1}페이지, 공고 ${reading!.start + 1}–${reading!.end}` : ''}</p>
  </div>
}
