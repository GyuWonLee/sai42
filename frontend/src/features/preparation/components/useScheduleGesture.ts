import { useEffect, useEffectEvent, useRef } from 'react'
import { createSceneWheelGesture } from '../../../shared/motion/sceneWheelGesture'

export function useScheduleGesture<T extends HTMLElement>(axis: 'x' | 'y', onTurn: (by: number) => void, enabled = true) {
  const surface = useRef<T>(null)
  const turn = useEffectEvent(onTurn)

  useEffect(() => {
    const box = surface.current
    if (!box || !enabled) return
    const gesture = createSceneWheelGesture(240, { requireRelease: true, threshold: 48 })
    const blocked = (target: EventTarget | null) => target instanceof Element && (
      !!target.closest('input, textarea, select, [contenteditable="true"], [role="combobox"]') ||
      !!document.querySelector('dialog[open], [role="dialog"], [role="listbox"]')
    )
    const distance = (x: number, y: number) => {
      if (axis === 'x') return Math.abs(x) > Math.abs(y) ? x : 0
      return Math.abs(y) >= Math.abs(x) ? y : 0
    }
    const wheel = (event: WheelEvent) => {
      if (event.defaultPrevented || event.ctrlKey || event.metaKey || blocked(event.target)) return
      const delta = distance(event.deltaX, event.deltaY)
      if (!delta || (axis === 'y' && event.shiftKey)) return
      event.preventDefault()
      const scale = event.deltaMode === 1 ? 16 : event.deltaMode === 2 ? box.clientHeight : 1
      const intent = gesture({ x: 0, y: delta * scale }, performance.now())
      if (intent) turn(intent.by)
    }
    let origin: Touch | null = null
    const start = (event: TouchEvent) => {
      origin = event.touches.length === 1 && !blocked(event.target) ? event.touches[0] : null
    }
    const swipe = (point: Touch) => origin ? distance(origin.clientX - point.clientX, origin.clientY - point.clientY) : 0
    const move = (event: TouchEvent) => {
      if (event.touches.length !== 1) origin = null
      else if (event.cancelable && Math.abs(swipe(event.touches[0])) > 8) event.preventDefault()
    }
    const end = (event: TouchEvent) => {
      const delta = event.changedTouches.length ? swipe(event.changedTouches[0]) : 0
      origin = null
      if (Math.abs(delta) >= 60 && !blocked(event.target)) turn(Math.sign(delta))
    }
    const cancel = () => { origin = null }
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
  }, [axis, enabled])
  return surface
}
