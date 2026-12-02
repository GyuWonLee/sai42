import { useEffect, useId, useRef, type ReactNode } from 'react'
import { X } from 'lucide-react'
import { usePresence, useReducedMotion } from 'motion/react'

// compact(11-02): 짧은 알림 창. 좁은 너비 · 머리 아래 선 없음 · 작은 제목(판정 바뀜 알림이 씀)
export default function Modal({ title, onClose, children, compact = false }: { title: string; onClose: () => void; children: ReactNode; compact?: boolean }) {
  const ref = useRef<HTMLDialogElement>(null), heading = useId()
  const [present, safeToRemove] = usePresence()
  const reduced = useReducedMotion()
  useEffect(() => {
    const dialog = ref.current!, previous = document.activeElement as HTMLElement | null
    const overflow = document.body.style.overflow
    document.body.style.overflow = 'hidden'
    dialog.showModal()
    return () => { dialog.close(); document.body.style.overflow = overflow; if (previous?.isConnected) previous.focus({ preventScroll: true }) }
  }, [])
  useEffect(() => {
    if (present) return
    const timer = window.setTimeout(() => safeToRemove?.(), reduced ? 0 : 190)
    return () => window.clearTimeout(timer)
  }, [present, safeToRemove, reduced])
  return <dialog ref={ref} aria-labelledby={heading} data-closing={!present} inert={!present} onPointerDown={event => {
    if (event.target !== event.currentTarget) return
    const box = event.currentTarget.getBoundingClientRect()
    if (event.clientX < box.left || event.clientX > box.right || event.clientY < box.top || event.clientY > box.bottom) onClose()
  }} onAnimationEnd={event => { if (event.target === ref.current && !present) safeToRemove?.() }} onCancel={event => { event.preventDefault(); onClose() }} className={`workspace-modal m-auto w-[calc(100%-32px)] ${compact ? 'max-w-md' : 'max-w-2xl'} border border-line bg-white p-0 text-ink shadow-2xl backdrop:bg-night/35`}>
    <header className={compact ? 'flex items-center justify-between gap-4 px-5 pb-1 pt-4' : 'flex items-center justify-between gap-4 border-b border-line px-5 py-4'}><h2 id={heading} className={compact ? 'text-[18px] font-bold' : 'text-xl font-bold'}>{title}</h2><button type="button" onClick={onClose} aria-label="닫기" className="grid size-10 shrink-0 place-items-center rounded-xl hover:bg-mist"><X className="size-5" /></button></header>
    {children}
  </dialog>
}
