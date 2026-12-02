import { useEffect, useLayoutEffect, useRef, useState, type ReactNode } from 'react'
import { createPortal } from 'react-dom'
import { useLocation } from 'react-router'

export default function AssistantHoverDock({ open, locked, children }: {
  open: boolean
  locked: boolean
  children: ReactNode
}) {
  const { pathname, search } = useLocation()
  const [anchor, setAnchor] = useState<HTMLElement | null>(null)
  const root = useRef<HTMLDivElement>(null)

  useLayoutEffect(() => {
    const locate = () => {
      // 11-16: 어느 화면이든 같은 자리(본문 아래 공통 자리 하나). 화면마다 따로 두던 자리는 없앴다
      const next = document.getElementById('workspace-assistant-anchor')
      setAnchor(previous => previous === next ? previous : next)
    }
    locate()
    const observer = new MutationObserver(locate)
    observer.observe(document.querySelector('.route-content') ?? document.body, { childList: true, subtree: true })
    return () => observer.disconnect()
  }, [pathname, search])

  useEffect(() => {
    const onKey = (event: KeyboardEvent) => {
      if (event.key !== '/' || event.metaKey || event.ctrlKey || event.altKey || locked) return
      if ((event.target as HTMLElement | null)?.closest('input, textarea, [contenteditable="true"], select') || document.querySelector('dialog[open]')) return
      const input = open
        ? document.querySelector<HTMLTextAreaElement>('#assistant-side-panel textarea:not(:disabled)')
        : root.current?.querySelector<HTMLTextAreaElement>('textarea:not(:disabled)')
      if (!input?.getClientRects().length) return
      event.preventDefault()
      input.focus()
    }
    document.addEventListener('keydown', onKey)
    return () => document.removeEventListener('keydown', onKey)
  }, [locked, open])

  const surface = <div ref={root} tabIndex={-1} role="region" aria-label="사이42 질문 입력"
    className={['assistant-surface', anchor && 'is-anchored'].filter(Boolean).join(' ')}
    hidden={open} inert={open || undefined}
    onKeyDown={event => {
      if (event.defaultPrevented || event.key !== 'Escape') return
      event.preventDefault()
      root.current?.focus({ preventScroll: true })
    }}>
    {children}
  </div>
  return anchor ? createPortal(surface, anchor) : null
}
