import { useEffect, useRef, type ReactNode } from 'react'
import { createPortal } from 'react-dom'

export function NoticeListControls({ host, children }: { host: HTMLElement | null; children: ReactNode }) {
  return host ? createPortal(children, host) : null
}

type Props = {
  active: boolean
  loading: boolean; loaded: boolean; hasNext: boolean; error: Error | null
  retry: () => void; children: ReactNode
}

/** Fetch the next cursor when the last loaded row becomes visible in the reading screen. */
export default function NoticeListResults({ active, loading, loaded, hasNext, error, retry, children }: Props) {
  const list = useRef<HTMLDivElement>(null)
  useEffect(() => {
    const node = list.current
    if (!active || !node || !loaded || loading || error || !hasNext) return
    const last = Array.from(node.querySelectorAll('.notice-row')).at(-1)
    if (!last) { retry(); return }
    const viewport = node.closest('.notice-page-viewport')
    const observer = new IntersectionObserver(entries => {
      if (entries.some(entry => entry.isIntersecting)) retry()
    }, { root: viewport })
    observer.observe(last)
    return () => observer.disconnect()
  }, [active, loaded, loading, error, hasNext, retry])
  return <div ref={list} className="notice-list-rows" aria-busy={loading} data-can-load={hasNext || undefined}>{children}</div>
}
