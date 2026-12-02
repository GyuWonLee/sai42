import { useCallback, useLayoutEffect, useRef, useState, type PointerEvent } from 'react'

const WIDTH_KEY = 'sai42.assistant.width.v1'
const MIN_WIDTH = 320
const maxWidth = (viewport: number) => Math.max(MIN_WIDTH, Math.min(920, viewport - 320))
const defaultWidth = (viewport: number) => Math.max(MIN_WIDTH, Math.min(420, viewport * .32))
const clampWidth = (width: number, viewport: number) => Math.round(Math.max(MIN_WIDTH, Math.min(maxWidth(viewport), width)))
const readWidth = () => {
  try {
    const width = Number(localStorage.getItem(WIDTH_KEY))
    return Number.isFinite(width) && width >= MIN_WIDTH ? width : null
  } catch { return null }
}

type Drag = {
  pointerId: number
  startX: number
  startWidth: number
  nextWidth: number
  frame: number | null
  cursor: string
  userSelect: string
  workspace: HTMLElement
}

/** Keep transient pointer movement local; the workspace and chat share one CSS width. */
export default function AssistantResizeHandle({ viewportWidth }: { viewportWidth: number }) {
  const handle = useRef<HTMLDivElement>(null)
  const drag = useRef<Drag | null>(null)
  const [preferred, setPreferred] = useState(readWidth)
  const [width, setWidth] = useState(() => clampWidth(preferred ?? defaultWidth(viewportWidth), viewportWidth))

  const applyWidth = (value: number) => {
    const next = clampWidth(value, viewportWidth)
    handle.current?.closest<HTMLElement>('.assistant-workspace')?.style.setProperty('--assistant-panel-preferred-width', `${next}px`)
    setWidth(next)
    return next
  }
  const rememberWidth = (value: number | null) => {
    setPreferred(value)
    try {
      if (value === null) localStorage.removeItem(WIDTH_KEY)
      else localStorage.setItem(WIDTH_KEY, String(value))
    } catch { /* Resizing still works when browser storage is unavailable. */ }
  }
  const releaseDrag = useCallback(() => {
    const active = drag.current
    if (!active) return null
    drag.current = null
    if (active.frame !== null) cancelAnimationFrame(active.frame)
    delete active.workspace.dataset.chatResizing
    document.body.style.cursor = active.cursor
    document.body.style.userSelect = active.userSelect
    if (handle.current?.hasPointerCapture(active.pointerId)) handle.current.releasePointerCapture(active.pointerId)
    return active
  }, [])
  const finishResize = (cancel = false) => {
    const active = releaseDrag()
    if (!active) return
    const next = applyWidth(cancel ? active.startWidth : active.nextWidth)
    if (!cancel) rememberWidth(next)
  }

  useLayoutEffect(() => {
    const workspace = handle.current?.closest<HTMLElement>('.assistant-workspace')
    const next = clampWidth(preferred ?? defaultWidth(viewportWidth), viewportWidth)
    workspace?.style.setProperty('--assistant-panel-preferred-width', `${next}px`)
    setWidth(next)
    // Pointer capture can end through a viewport change, fullscreen, or route change.
    return () => { releaseDrag() }
  }, [preferred, viewportWidth, releaseDrag])

  const startResize = (event: PointerEvent<HTMLDivElement>) => {
    if (event.button !== 0 || !event.isPrimary) return
    const workspace = event.currentTarget.closest<HTMLElement>('.assistant-workspace')
    const panel = event.currentTarget.closest<HTMLElement>('.assistant-panel')
    if (!workspace || !panel) return
    event.preventDefault()
    event.currentTarget.focus({ preventScroll: true })
    event.currentTarget.setPointerCapture(event.pointerId)
    const startWidth = panel.getBoundingClientRect().width
    drag.current = {
      pointerId: event.pointerId, startX: event.clientX, startWidth, nextWidth: startWidth, frame: null,
      cursor: document.body.style.cursor, userSelect: document.body.style.userSelect, workspace,
    }
    workspace.dataset.chatResizing = 'true'
    document.body.style.cursor = 'col-resize'
    document.body.style.userSelect = 'none'
  }

  return <div
    ref={handle}
    className="assistant-resize-handle"
    role="separator"
    tabIndex={0}
    aria-label="채팅창 너비 조절"
    aria-orientation="vertical"
    aria-controls="assistant-side-panel"
    aria-valuemin={MIN_WIDTH}
    aria-valuemax={maxWidth(viewportWidth)}
    aria-valuenow={width}
    aria-valuetext={`채팅창 너비 ${width}픽셀`}
    title="드래그하여 너비 조절 · 두 번 클릭하면 기본 너비"
    onPointerDown={startResize}
    onPointerMove={event => {
      const active = drag.current
      if (!active || active.pointerId !== event.pointerId) return
      active.nextWidth = active.startWidth + active.startX - event.clientX
      if (active.frame !== null) return
      active.frame = requestAnimationFrame(() => { active.frame = null; applyWidth(active.nextWidth) })
    }}
    onPointerUp={event => { if (drag.current?.pointerId === event.pointerId) finishResize() }}
    onPointerCancel={() => finishResize(true)}
    onLostPointerCapture={() => finishResize()}
    onDoubleClick={() => { applyWidth(defaultWidth(viewportWidth)); rememberWidth(null) }}
    onKeyDown={event => {
      if (event.key === 'Escape' && drag.current) {
        event.preventDefault()
        event.stopPropagation()
        finishResize(true)
        return
      }
      const step = event.shiftKey ? 64 : 24
      const next = event.key === 'ArrowLeft' ? width + step : event.key === 'ArrowRight' ? width - step : event.key === 'Home' ? MIN_WIDTH : event.key === 'End' ? maxWidth(viewportWidth) : null
      if (next === null) return
      event.preventDefault()
      event.stopPropagation()
      rememberWidth(applyWidth(next))
    }}
  ><span aria-hidden="true" /></div>
}
