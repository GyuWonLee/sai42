import { useId, useLayoutEffect, useRef, useState } from 'react'

export default function NoticeTaskText({ text, label }: { text: string; label: string }) {
  const id = useId()
  const body = useRef<HTMLSpanElement>(null)
  const [expanded, setExpanded] = useState(false)
  const [overflows, setOverflows] = useState(false)

  useLayoutEffect(() => {
    const element = body.current
    if (!element || expanded) return
    const measure = () => setOverflows(element.scrollHeight > element.clientHeight + 1)
    measure()
    const observer = new ResizeObserver(measure)
    observer.observe(element)
    document.fonts.addEventListener('loadingdone', measure)
    return () => {
      observer.disconnect()
      document.fonts.removeEventListener('loadingdone', measure)
    }
  }, [expanded, text])

  return <span className="notice-task-text">
    <span ref={body} id={id} className={`notice-task-text-body${expanded ? '' : ' is-clamped'}`}>{text}</span>
    {(expanded || overflows) && <button type="button" className="notice-task-toggle" aria-expanded={expanded} aria-controls={id}
      aria-label={`${label} ${expanded ? '접기' : '전체 보기'}`} onClick={() => setExpanded(value => !value)}>
      {expanded ? '접기' : '전체 보기'}
    </button>}
  </span>
}
