import { useEffect, useLayoutEffect, useRef } from 'react'
import { isRepeatedWheelTick } from '../../shared/motion/sceneWheelGesture'

const decks = '.home-viewport, .notice-card-page, .document-deck-page, .prepare-calendar-page'
const controls = 'input, textarea, select, [contenteditable="true"], [role="combobox"], [role="listbox"], [role="dialog"], dialog, .detail-filter-panel, .assistant-surface'

function canScroll(box: HTMLElement, by: number) {
  return by > 0 ? box.scrollTop + box.clientHeight < box.scrollHeight - 1 : box.scrollTop > 1
}

/** Read the part of the current page below the fold before handing a gesture to its deck. */
export function usePagedBodyScroll(route: string) {
  const ref = useRef<HTMLElement>(null)
  useLayoutEffect(() => { if (ref.current) ref.current.scrollTop = 0 }, [route])

  useEffect(() => {
    const main = ref.current
    if (!main) return
    const inDeck = (target: EventTarget | null): target is Element =>
      target instanceof Element && !!target.closest(decks) && !target.closest(controls)
    const bodyCanScroll = (target: Element, by: number) => {
      if (!canScroll(main, by)) return false
      const inner = target.closest<HTMLElement>('.notice-page-viewport[data-tall], .company-tab-panel, .notice-card-nav')
      return !inner || getComputedStyle(inner).overflowY !== 'auto' || !canScroll(inner, by)
    }

    let lastScrollAt = -Infinity, lastDelta = 0
    const wheel = (event: WheelEvent) => {
      if (event.ctrlKey || event.metaKey || event.shiftKey || !inDeck(event.target) || Math.abs(event.deltaY) <= Math.abs(event.deltaX)) return
      const now = performance.now(), delta = event.deltaY
      const elapsed = now - lastScrollAt
      const tail = elapsed < 180 && Math.sign(delta) === Math.sign(lastDelta) && Math.abs(delta) <= Math.abs(lastDelta) && !isRepeatedWheelTick(delta, lastDelta, elapsed)
      if (bodyCanScroll(event.target, delta)) {
        event.stopPropagation()
      } else if (tail && !canScroll(main, delta)) {
        event.stopPropagation()
        event.preventDefault()
      } else return
      lastScrollAt = now
      lastDelta = delta
    }
    const key = (event: KeyboardEvent) => {
      if (event.altKey || event.ctrlKey || event.metaKey) return
      const target = event.target === document.body ? main.firstElementChild : event.target
      if (!inDeck(target) || !main.contains(target)) return
      const by = event.key === 'PageDown' || event.key === 'ArrowDown' ? 1 : event.key === 'PageUp' || event.key === 'ArrowUp' ? -1 : 0
      if (!by || !bodyCanScroll(target, by)) return
      event.stopPropagation()
      event.preventDefault()
      main.scrollBy({ top: by * (event.key.startsWith('Page') ? main.clientHeight * .85 : 40) })
    }
    let start: { x: number; y: number; up: boolean; down: boolean } | null = null
    let reading = false
    const begin = (event: TouchEvent) => {
      const point = event.touches[0]
      reading = false
      start = event.touches.length === 1 && inDeck(event.target)
        ? { x: point.clientX, y: point.clientY, up: bodyCanScroll(event.target, -1), down: bodyCanScroll(event.target, 1) }
        : null
    }
    const move = (event: TouchEvent) => {
      if (event.touches.length !== 1) { start = null; reading = false; return }
      if (!start) return
      const dx = start.x - event.touches[0].clientX, dy = start.y - event.touches[0].clientY
      if (Math.abs(dy) <= Math.abs(dx) || Math.abs(dy) < 6) return
      reading = dy > 0 ? start.down : start.up
      if (reading) event.stopPropagation()
      else if (event.cancelable && event.target instanceof Element && event.target.closest('.home-scene-stage')) event.preventDefault()
    }
    const end = (event: TouchEvent) => {
      if (reading) event.stopPropagation()
      start = null
      reading = false
    }
    main.addEventListener('wheel', wheel, { capture: true, passive: false })
    window.addEventListener('keydown', key, true)
    main.addEventListener('touchstart', begin, { capture: true, passive: true })
    main.addEventListener('touchmove', move, { capture: true, passive: false })
    main.addEventListener('touchend', end, true)
    return () => {
      main.removeEventListener('wheel', wheel, true)
      window.removeEventListener('keydown', key, true)
      main.removeEventListener('touchstart', begin, true)
      main.removeEventListener('touchmove', move, true)
      main.removeEventListener('touchend', end, true)
    }
  }, [])
  return ref
}
