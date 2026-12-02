import { ChevronDown } from 'lucide-react'
import { useEffect, useId, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import { layerRoot } from './layerRoot'
import { AnimatePresence } from 'motion/react'
import * as m from 'motion/react-m'

/**
 * 고르기 메뉴: 브라우저 기본 select 대신 쓴다. 누르면 바로 아래에 메뉴가 펼쳐지고,
 * 고른 항목은 굵게(11-13 사용자 시안 A: 하늘빛 바탕 · 체크 없이). 바깥을 누르거나 Esc를 누르면 닫힌다.
 */
// 11-13 닫힌 칸은 어디서나 회색 테두리 칸(모서리 5px, 열거나 올리면 진하게). 높이만 다름: compact 36px · mini 32px(줄 안 작은 칸) · inline 34px · field 48px
// mini: 줄 안에 붙는 작은 고르기(예: 공고 버전 · 시각). 값이 비어 있으면 placeholder를 옅게
// 모서리(11-12 사용자 요청): 단추 5px(--radius-lg, 다른 단추와 같게) · 펼친 메뉴 6px · 메뉴 항목 4px
// inline(11-06): 회사 정보 입력칸 줄(.company-one) 안에 붙는 고르기. 옆 입력칸과 같은 높이 34px · 모서리 6px · 15px 글씨, 비었으면 placeholder를 옅게
// disabled: 단추 전체를 끈다 · option.disabled: 그 항목만 고를 수 없다(옅게, 눌러도 닫히지 않음) · placeholder: 값이 비었을 때 보이는 글자(모든 모양)
export function Dropdown<T extends string>({ value, options, onChange, label, variant = 'compact', id, placeholder, autoFocus, disabled = false }: { value: T; options: { value: T; label: string; desc?: string; disabled?: boolean }[]; onChange: (v: T) => void; label: string; variant?: 'compact' | 'field' | 'mini' | 'inline'; id?: string; placeholder?: string; autoFocus?: boolean; disabled?: boolean }) {
  const [open, setOpen] = useState(false)
  const [active, setActive] = useState(0)
  // 막 열었을 때는 고른 줄에 바탕을 깔지 않는다(시안 A: 굵게만). 방향키 · 마우스로 옮긴 뒤부터 바탕
  const [moved, setMoved] = useState(false)
  // 11-13 브라우저 dialog 모달(참여 준비 창 등)은 맨 위층에 떠서, body에 붙인 메뉴가 창 뒤로 숨고 눌리지도 않는다.
  // 그 안에서 열면 메뉴를 창 안에 붙이고 popover로 맨 위층에 띄운다(창의 transform · overflow에 잘리지 않게)
  const [host, setHost] = useState<HTMLElement | null>(null)
  const [position, setPosition] = useState({ left: 12, top: 0, width: 256, maxHeight: 320 })
  const trigger = useRef<HTMLButtonElement>(null)
  const menu = useRef<HTMLUListElement>(null)
  const listId = useId()
  const selected = Math.max(0, options.findIndex(o => o.value === value))
  const current = options.find((o) => o.value === value) ?? options[0]
  const close = () => { setOpen(false); trigger.current?.focus({ preventScroll: true }) }
  const choose = (index: number) => { if (options[index]?.disabled) return; onChange(options[index].value); close() }
  const reveal = () => {
    const root = layerRoot(trigger.current)
    setHost(root === document.body ? null : root)
    setActive(selected)
    setMoved(false)
    setOpen(true)
  }
  const empty = !value && !!placeholder
  useEffect(() => { if (autoFocus) trigger.current?.focus({ preventScroll: true }) }, []) // eslint-disable-line react-hooks/exhaustive-deps
  useEffect(() => {
    if (!open) return
    const place = () => {
      const rect = trigger.current?.getBoundingClientRect()
      if (!rect) return
      const width = Math.min(Math.max(256, rect.width), window.innerWidth - 24)
      const below = window.innerHeight - rect.bottom - 16
      const above = rect.top - 16
      const up = below < 200 && above > below
      const maxHeight = Math.min(320, Math.max(96, up ? above : below))
      setPosition({ width, maxHeight, left: Math.max(12, Math.min(rect.left, window.innerWidth - width - 12)), top: up ? Math.max(12, rect.top - Math.min(menu.current?.scrollHeight ?? maxHeight, maxHeight) - 6) : rect.bottom + 6 })
    }
    const outside = (e: Event) => {
      if (!trigger.current?.contains(e.target as Node) && !menu.current?.contains(e.target as Node)) setOpen(false)
    }
    place()
    const observer = new ResizeObserver(place)
    if (trigger.current) observer.observe(trigger.current)
    document.addEventListener('pointerdown', outside)
    document.addEventListener('focusin', outside)
    window.addEventListener('resize', place)
    window.addEventListener('scroll', place, true)
    return () => {
      observer.disconnect()
      document.removeEventListener('pointerdown', outside)
      document.removeEventListener('focusin', outside)
      window.removeEventListener('resize', place)
      window.removeEventListener('scroll', place, true)
    }
  }, [open])
  useEffect(() => {
    if (open && host && !menu.current?.matches(':popover-open')) menu.current?.showPopover?.()
  }, [open, host])
  useEffect(() => {
    if (open) menu.current?.children[active]?.scrollIntoView({ block: 'nearest' })
  }, [active, open])
  return (
    <div className={`themed-dropdown min-w-0 ${variant === 'field' ? 'w-full' : ''}`}>
      <button ref={trigger} id={id} type="button" role="combobox" aria-haspopup="listbox" aria-controls={listId} aria-activedescendant={open ? `${listId}-${active}` : undefined} aria-expanded={open} aria-label={`${label}: ${empty ? placeholder : current?.label ?? ''}`} disabled={disabled}
        onClick={() => open ? close() : reveal()}
        onKeyDown={event => {
          if (event.key === 'Escape' && open) { event.preventDefault(); event.stopPropagation(); close(); return }
          if (event.key === 'Tab') { setOpen(false); return }
          if ((event.key === 'Enter' || event.key === ' ') && open) { event.preventDefault(); choose(active); return }
          if (['ArrowDown', 'ArrowUp', 'Home', 'End'].includes(event.key)) {
            event.preventDefault()
            if (!open) { reveal(); return }
            setMoved(true)
            setActive(index => event.key === 'Home' ? 0 : event.key === 'End' ? options.length - 1 : (index + (event.key === 'ArrowDown' ? 1 : -1) + options.length) % options.length)
          }
        }}
        className={`inline-flex max-w-full items-center justify-between rounded-lg border bg-white transition-colors ${variant === 'inline' ? 'h-[34px] min-w-[200px] gap-2 px-2.5 text-[15px]' : variant === 'field' ? 'h-12 w-full min-w-0 gap-2 px-3 text-[14px]' : variant === 'mini' ? 'h-8 min-w-0 gap-1.5 px-2.5 text-[13px]' : 'h-9 min-w-0 gap-2 px-3 text-[14px]'} ${empty ? 'font-normal text-faint' : `text-ink ${variant === 'inline' ? '' : 'font-semibold'}`} ${disabled ? 'cursor-not-allowed opacity-50 border-line-strong' : open ? 'border-ink' : 'border-line-strong hover:border-ink'}`}>
        <span className="truncate">{empty ? placeholder : current?.label}</span><ChevronDown className={`${variant === 'mini' ? 'size-3.5' : 'size-4'} shrink-0 text-muted transition-transform duration-200 ${open ? 'rotate-180' : ''}`} />
      </button>
      {/* 서버 렌더링(테스트)에는 document가 없다. 그때는 닫힌 칸만 그린다 */}
      {typeof document !== 'undefined' && createPortal(<AnimatePresence>{open && <m.ul ref={menu} id={listId} role="listbox" aria-label={label} popover={host ? 'manual' : undefined} initial={{ opacity: 0, y: -4 }} animate={{ opacity: 1, y: 0 }} exit={{ opacity: 0, y: -4 }} transition={{ duration: .16 }} style={position} className="themed-select-menu fixed inset-auto z-[var(--z-modal)] m-0 overflow-y-auto overscroll-contain rounded-xl border border-line bg-white p-1.5 shadow-[0_12px_32px_-12px_rgba(58,58,58,0.22)]">
        {options.map((option, index) => <li key={option.value} id={`${listId}-${index}`} role="option" aria-selected={option.value === value} aria-disabled={option.disabled || undefined} onMouseEnter={() => { setActive(index); setMoved(true) }} onMouseDown={event => event.preventDefault()} onClick={() => choose(index)} className={`flex min-h-9 items-start rounded-md px-3 py-2 text-left ${option.disabled ? 'cursor-not-allowed opacity-45' : `cursor-pointer ${index === active && moved ? 'bg-mist' : 'hover:bg-mist'}`}`}>
          <span className="min-w-0 flex-1"><span className={`block break-words text-[14px] text-ink ${option.value === value ? 'font-bold' : 'font-normal'}`}>{option.label}</span>{option.desc && <span className="mt-1 block text-[13px] leading-relaxed text-muted">{option.desc}</span>}</span>
        </li>)}
      </m.ul>}</AnimatePresence>, host ?? document.body)}
    </div>
  )
}
