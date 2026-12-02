import { useEffect, useId, useLayoutEffect, useRef, useState, type PointerEvent as ReactPointerEvent, type ReactNode } from 'react'
import { createPortal } from 'react-dom'
import { X } from 'lucide-react'
import { useSourceDialogOpen } from './NoticeEvidence'

// Removing a popup can expose another trigger beneath its close button. Wait for
// actual pointer movement before interpreting that synthetic enter as interest.
let dismissedPointer: { x: number; y: number } | null = null
const acceptsHover = (event: ReactPointerEvent<HTMLButtonElement>) => {
  if (event.pointerType === 'touch') return false
  if (dismissedPointer && Math.abs(event.clientX - dismissedPointer.x) < 3 && Math.abs(event.clientY - dismissedPointer.y) < 3) return false
  dismissedPointer = null
  return true
}

/** Evidence can require an explicit click or allow a hover preview. */
export default function NoticeReviewPopover({ label, trigger, children, className = '', activation = 'hover' }: {
  label: string; trigger: ReactNode; children: ReactNode; className?: string; activation?: 'hover' | 'click'
}) {
  const [open, setOpen] = useState(false)
  const button = useRef<HTMLButtonElement>(null)
  const panel = useRef<HTMLDivElement>(null)
  const timer = useRef<ReturnType<typeof setTimeout> | undefined>(undefined)
  const pinned = useRef(false)
  const sourceOpen = useSourceDialogOpen()
  const sourceActive = useRef(sourceOpen)
  const dismissed = useRef(false)
  const id = useId()
  const title = useId()
  const clear = () => clearTimeout(timer.current)
  const contains = (node: Node | null) => !!node && (!!button.current?.contains(node) || !!panel.current?.contains(node))
  const show = () => { clear(); document.dispatchEvent(new CustomEvent('notice-review-open', { detail: id })); setOpen(true) }
  const close = (restore = false) => {
    clear()
    pinned.current = false
    // Returning focus must not reopen the preview we just dismissed.
    dismissed.current = true
    if (restore) button.current?.focus({ preventScroll: true })
    setOpen(false)
  }
  const leave = () => {
    clear()
    if (activation === 'click') return
    timer.current = setTimeout(() => {
      if (!pinned.current && !sourceActive.current && !contains(document.activeElement)) setOpen(false)
    }, 180)
  }
  useLayoutEffect(() => { sourceActive.current = sourceOpen }, [sourceOpen])
  useEffect(() => () => clearTimeout(timer.current), [])
  useLayoutEffect(() => {
    if (!open || !button.current || !panel.current) return
    const position = () => {
      const popup = panel.current, anchor = button.current
      if (!popup || !anchor) return
      const rect = anchor.getBoundingClientRect()
      const height = popup.offsetHeight
      const below = innerHeight - rect.bottom - 20
      const above = rect.top - 20
      const top = below >= height ? rect.bottom + 8 : above >= height ? rect.top - height - 8 : Math.max(12, Math.min(rect.bottom + 8, innerHeight - height - 12))
      popup.style.top = `${top}px`
      popup.style.left = `${Math.max(12, Math.min(rect.left, innerWidth - popup.offsetWidth - 12))}px`
    }
    position()
    window.addEventListener('resize', position)
    window.addEventListener('scroll', position, { capture: true, passive: true })
    return () => {
      window.removeEventListener('resize', position)
      window.removeEventListener('scroll', position, true)
    }
  }, [open])
  useEffect(() => {
    if (!open) return
    const outside = (event: PointerEvent) => {
      if (!sourceActive.current && !contains(event.target as Node)) close()
    }
    const escape = (event: KeyboardEvent) => {
      if (event.key === 'Escape' && !sourceActive.current) {
        event.preventDefault()
        close(contains(document.activeElement))
      }
    }
    const otherPreview = (event: Event) => {
      if ((event as CustomEvent<string>).detail !== id && !sourceActive.current) close()
    }
    document.addEventListener('pointerdown', outside)
    document.addEventListener('keydown', escape)
    document.addEventListener('notice-review-open', otherPreview)
    return () => {
      document.removeEventListener('pointerdown', outside)
      document.removeEventListener('keydown', escape)
      document.removeEventListener('notice-review-open', otherPreview)
    }
  }, [open, id])
  return <>
    <button ref={button} type="button" className={`notice-review-trigger ${className}`}
      aria-label={`${label} · 조건과 근거 보기`} aria-expanded={open} aria-haspopup="dialog" aria-controls={open ? id : undefined}
      onPointerEnter={event => { if (activation === 'hover' && acceptsHover(event)) { dismissed.current = false; show() } }}
      onPointerMove={event => { if (activation === 'hover' && dismissedPointer && acceptsHover(event)) { dismissed.current = false; show() } }}
      onPointerLeave={leave}
      onFocus={() => { if (activation === 'hover' && !dismissed.current) show() }}
      onBlur={event => { dismissed.current = false; if (!contains(event.relatedTarget)) leave() }}
      onClick={() => { if ((activation === 'click' && open) || pinned.current) close(); else { pinned.current = true; show() } }}
      onKeyDown={event => {
        if (event.key === 'ArrowDown' || (open && event.key === 'Tab' && !event.shiftKey)) {
          event.preventDefault()
          show()
          requestAnimationFrame(() => panel.current?.querySelector<HTMLButtonElement>('button, a')?.focus())
        }
      }}>{trigger}</button>
    {open && createPortal(<div ref={panel} id={id} className="notice-review-popover notice-detail-overlay" role="dialog" aria-labelledby={title}
      onPointerEnter={clear} onPointerLeave={leave} onFocusCapture={clear}
      onBlurCapture={event => { if (!contains(event.relatedTarget)) leave() }}
      onKeyDown={event => {
        if (event.key === 'Tab' && event.shiftKey && document.activeElement === panel.current?.querySelector('button, a')) {
          event.preventDefault(); button.current?.focus({ preventScroll: true })
        }
      }}>
      <header><h4 id={title}>{label}</h4><button type="button" aria-label="조건과 근거 닫기" onClick={event => {
        if (event.detail > 0) dismissedPointer = { x: event.clientX, y: event.clientY }
        close(true)
      }}><X size={18} /></button></header>
      <div className="notice-review-popover-body">{children}</div>
    </div>, document.body)}
  </>
}
