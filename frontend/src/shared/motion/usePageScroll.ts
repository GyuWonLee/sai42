import { useEffect, useEffectEvent, useLayoutEffect, useRef } from 'react'
import { createSceneWheelGesture } from './sceneWheelGesture'

/** Turn one page per vertical gesture after its content reaches the edge. Pages are one-based. */
export function usePageScroll(page: number, pageCount: number, select: (page: number) => void, disabled = false, blockTurn?: () => boolean, sharedGesture?: ReturnType<typeof createSceneWheelGesture>) {
  const turn = useEffectEvent(select)
  const blocked = useEffectEvent(() => blockTurn?.() ?? false)
  const viewport = useRef<HTMLDivElement>(null)
  const gesture = useRef(createSceneWheelGesture(450, { requireRelease: true }))
  const previousPage = useRef(page)
  useLayoutEffect(() => {
    const box = viewport.current
    if (box && previousPage.current !== page) {
      box.scrollTop = 0
      if (getComputedStyle(box).overflowY === 'visible' && box.getBoundingClientRect().top < 0) {
        box.scrollIntoView({ block: 'start' })
      }
    }
    previousPage.current = page
  }, [page])

  useEffect(() => {
    const box = viewport.current
    if (!box || disabled || pageCount < 2) return
    const canTurn = (by: number) => {
      if (blocked() || page + by < 1 || page + by > pageCount || document.querySelector('dialog[open], [role="dialog"], [role="listbox"]')) return false
      if (getComputedStyle(box).overflowY === 'visible') {
        const bounds = box.getBoundingClientRect()
        return by > 0 ? bounds.bottom <= window.innerHeight + 1 : bounds.top >= -1
      }
      return by > 0 ? box.scrollTop + box.clientHeight >= box.scrollHeight - 1 : box.scrollTop <= 1
    }
    const wheel = (event: WheelEvent) => {
      if (event.target instanceof Element && event.target.closest('input, select, textarea, [contenteditable=true]')) return
      if (event.ctrlKey || event.metaKey || event.shiftKey || !event.deltaY || Math.abs(event.deltaX) >= Math.abs(event.deltaY)) return
      const by = Math.sign(event.deltaY)
      const scale = event.deltaMode === 1 ? 16 : event.deltaMode === 2 ? box.clientHeight : 1
      const ready = canTurn(by)
      const now = performance.now()
      const intent = (sharedGesture ?? gesture.current)({ x: 0, y: event.deltaY * scale }, now, ready ? 0 : now + 1)
      if (!ready) return
      event.preventDefault()
      if (intent) turn(page + by)
    }
    let touch: { x: number; y: number; up: boolean; down: boolean } | null = null
    const start = (event: TouchEvent) => {
      const point = event.touches[0]
      touch = event.touches.length === 1 && !(event.target instanceof Element && event.target.closest('input, select, textarea, [contenteditable=true]')) ? { x: point.clientX, y: point.clientY, up: canTurn(-1), down: canTurn(1) } : null
    }
    const swipe = (point: Touch) => {
      if (!touch) return 0
      const dy = touch.y - point.clientY
      if (Math.abs(dy) <= Math.abs(touch.x - point.clientX) || !(dy > 0 ? touch.down : touch.up)) return 0
      return dy
    }
    const move = (event: TouchEvent) => {
      if (event.touches.length !== 1) touch = null
      else if (event.cancelable && Math.abs(swipe(event.touches[0])) > 8) event.preventDefault()
    }
    const end = (event: TouchEvent) => {
      const dy = event.changedTouches.length ? swipe(event.changedTouches[0]) : 0
      touch = null
      if (Math.abs(dy) >= 60 && canTurn(Math.sign(dy))) turn(page + Math.sign(dy))
    }
    const cancel = () => { touch = null }
    box.addEventListener('wheel', wheel, { passive: false })
    box.addEventListener('touchstart', start, { passive: true })
    box.addEventListener('touchmove', move, { passive: false })
    box.addEventListener('touchend', end)
    box.addEventListener('touchcancel', cancel)
    return () => {
      box.removeEventListener('wheel', wheel)
      box.removeEventListener('touchstart', start)
      box.removeEventListener('touchmove', move)
      box.removeEventListener('touchend', end)
      box.removeEventListener('touchcancel', cancel)
    }
  }, [disabled, page, pageCount, sharedGesture])
  return viewport
}
