import { Calendar, ChevronLeft, ChevronRight } from 'lucide-react'
import { useEffect, useRef, useState, type KeyboardEvent } from 'react'
import { createPortal } from 'react-dom'
import { Dropdown } from './Dropdown'

/**
 * 날짜 고르기(11-12): 브라우저 기본 달력(input type=date · datetime-local) 대신 쓴다.
 * 값 형식은 기본 입력칸과 같다. 날짜 'YYYY-MM-DD', 시각까지 'YYYY-MM-DDTHH:mm'(withTime). 비우면 ''.
 * 칸을 누르면 바로 아래에 달력이 펼쳐지고, 바깥을 누르거나 Esc를 누르면 닫힌다.
 * 방향키로 하루 · 한 주, PageUp/PageDown으로 한 달 옮긴다. 모양은 date-picker.css
 */
type Props = {
  value: string
  onChange: (value: string) => void
  /** 화면 읽기용 이름(예: '마감 시작일') */
  label: string
  withTime?: boolean
  min?: string
  max?: string
  disabled?: boolean
  /** 비울 수 없는 칸이면 '지우기'를 끈다 */
  required?: boolean
  placeholder?: string
  id?: string
  className?: string
}

const pad = (n: number) => String(n).padStart(2, '0')
const keyOf = (date: Date) => `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}`
const parse = (key: string) => { const [y, m, d] = key.split('-').map(Number); return new Date(y, m - 1, d) }
const shift = (key: string, days: number) => { const date = parse(key); date.setDate(date.getDate() + days); return keyOf(date) }
const shiftMonth = (key: string, months: number) => {
  const date = parse(key), day = date.getDate()
  date.setDate(1); date.setMonth(date.getMonth() + months)
  date.setDate(Math.min(day, new Date(date.getFullYear(), date.getMonth() + 1, 0).getDate()))
  return keyOf(date)
}
const todayKey = () => new Date().toLocaleDateString('sv-SE', { timeZone: 'Asia/Seoul' })
const WEEK = ['일', '월', '화', '수', '목', '금', '토']
const HOURS = Array.from({ length: 24 }, (_, hour) => pad(hour))
const MINUTES = ['00', '10', '20', '30', '40', '50']
// 시각 없이 날짜만 고르면 붙이는 시각. 공고 마감이 대개 오후 6시라 그에 맞춘다
const DEFAULT_TIME = '18:00'

export function DatePicker({ value, onChange, label, withTime = false, min, max, disabled = false, required = false, placeholder = '날짜 선택', id, className = '' }: Props) {
  const date = value.slice(0, 10)
  const time = withTime ? value.slice(11, 16) : ''
  const minKey = min?.slice(0, 10), maxKey = max?.slice(0, 10)
  const [open, setOpen] = useState(false)
  const [focusKey, setFocusKey] = useState(date || todayKey())
  const [position, setPosition] = useState({ left: 12, top: 0 })
  // 11-13 브라우저 dialog 모달(참여 준비 창 등) 안에서는 달력을 창 안에 붙이고 popover로 맨 위층에 띄운다(body에 붙이면 창 뒤로 숨고 눌리지 않음). Dropdown과 같은 방식
  const [host, setHost] = useState<HTMLElement | null>(null)
  const trigger = useRef<HTMLButtonElement>(null)
  const panel = useRef<HTMLDivElement>(null)
  const outOfRange = (key: string) => (!!minKey && key < minKey) || (!!maxKey && key > maxKey)
  const shown = date ? `${date.replaceAll('-', '.')}${time ? ` ${time}` : ''}` : ''

  const close = (refocus = true) => { setOpen(false); if (refocus) trigger.current?.focus({ preventScroll: true }) }
  // 처음 초점: 고른 날, 없으면 오늘. 고를 수 있는 범위 밖이면 범위 끝으로
  const reveal = () => { setHost(trigger.current?.closest('dialog') ?? null); const start = date || todayKey(); setFocusKey(minKey && start < minKey ? minKey : maxKey && start > maxKey ? maxKey : start); setOpen(true) }
  const choose = (key: string) => {
    if (outOfRange(key)) return
    if (withTime) { onChange(`${key}T${time || DEFAULT_TIME}`); setFocusKey(key); return } // 시각을 이어서 고를 수 있게 열어 둔다
    onChange(key); close()
  }
  const setTime = (hour: string, minute: string) => onChange(`${date || todayKey()}T${hour}:${minute}`)

  useEffect(() => {
    if (!open) return
    const place = () => {
      const rect = trigger.current?.getBoundingClientRect()
      if (!rect) return
      const width = 280, height = panel.current?.offsetHeight ?? 360
      const up = window.innerHeight - rect.bottom < height + 16 && rect.top > window.innerHeight - rect.bottom
      // 위 · 아래 어느 쪽도 다 들어가지 않으면 화면 안에 들어오도록 위로 당긴다(11-13)
      const top = up ? Math.max(12, rect.top - height - 6) : rect.bottom + 6
      setPosition({ left: Math.max(12, Math.min(rect.left, window.innerWidth - width - 12)), top: Math.max(12, Math.min(top, window.innerHeight - height - 12)) })
    }
    // 시각 고르기 메뉴(Dropdown)는 body에 따로 뜨므로 바깥으로 치지 않는다
    const outside = (event: Event) => {
      const target = event.target as Element
      if (!trigger.current?.contains(target) && !panel.current?.contains(target) && !target.closest?.('.themed-select-menu')) setOpen(false)
    }
    if (host && !panel.current?.matches(':popover-open')) panel.current?.showPopover?.()
    place()
    requestAnimationFrame(place)
    document.addEventListener('pointerdown', outside)
    document.addEventListener('focusin', outside)
    window.addEventListener('resize', place)
    window.addEventListener('scroll', place, true)
    return () => {
      document.removeEventListener('pointerdown', outside)
      document.removeEventListener('focusin', outside)
      window.removeEventListener('resize', place)
      window.removeEventListener('scroll', place, true)
    }
  }, [open, host])
  useEffect(() => {
    if (open) panel.current?.querySelector<HTMLButtonElement>(`[data-day="${focusKey}"]`)?.focus({ preventScroll: true })
  }, [open, focusKey])

  const onDayKey = (event: KeyboardEvent<HTMLDivElement>) => {
    const step: Record<string, () => string> = {
      ArrowLeft: () => shift(focusKey, -1), ArrowRight: () => shift(focusKey, 1),
      ArrowUp: () => shift(focusKey, -7), ArrowDown: () => shift(focusKey, 7),
      PageUp: () => shiftMonth(focusKey, -1), PageDown: () => shiftMonth(focusKey, 1),
      Home: () => shift(focusKey, -parse(focusKey).getDay()), End: () => shift(focusKey, 6 - parse(focusKey).getDay()),
    }
    if (!step[event.key]) return
    event.preventDefault()
    setFocusKey(step[event.key]())
  }

  const view = parse(focusKey)
  const first = new Date(view.getFullYear(), view.getMonth(), 1)
  const days = new Date(view.getFullYear(), view.getMonth() + 1, 0).getDate()
  const today = todayKey()
  const [hour, minute] = (time || DEFAULT_TIME).split(':')
  const minuteOptions = MINUTES.includes(minute) ? MINUTES : [...MINUTES, minute].sort()

  return <>
    <button ref={trigger} id={id} type="button" disabled={disabled} aria-haspopup="dialog" aria-expanded={open} aria-label={`${label}: ${shown || placeholder}`}
      onClick={() => open ? close() : reveal()}
      onKeyDown={event => { if (event.key === 'ArrowDown' && !open) { event.preventDefault(); reveal() } }}
      className={`date-field ${shown ? '' : 'is-empty'} ${className}`}>
      <span>{shown || placeholder}</span><Calendar size={16} aria-hidden />
    </button>
    {open && createPortal(<div ref={panel} role="dialog" aria-label={`${label} 고르기`} className="date-panel" popover={host ? 'manual' : undefined} style={position}
      onKeyDown={event => { if (event.key === 'Escape') { event.preventDefault(); event.stopPropagation(); close() } }}>
      <div className="date-panel-head">
        <strong aria-live="polite">{view.getFullYear()}년 {view.getMonth() + 1}월</strong>
        <div className="date-panel-nav">
          <button type="button" aria-label="이전 달" onClick={() => setFocusKey(shiftMonth(focusKey, -1))}><ChevronLeft size={16} aria-hidden /></button>
          <button type="button" aria-label="다음 달" onClick={() => setFocusKey(shiftMonth(focusKey, 1))}><ChevronRight size={16} aria-hidden /></button>
        </div>
      </div>
      <div className="date-panel-week" aria-hidden>{WEEK.map(day => <span key={day}>{day}</span>)}</div>
      <div className="date-panel-days" onKeyDown={onDayKey}>
        {Array.from({ length: first.getDay() }, (_, index) => <span key={`blank-${index}`} />)}
        {Array.from({ length: days }, (_, index) => {
          const key = keyOf(new Date(view.getFullYear(), view.getMonth(), index + 1))
          return <button key={key} type="button" data-day={key} tabIndex={key === focusKey ? 0 : -1} aria-disabled={outOfRange(key) || undefined}
            aria-pressed={key === date} aria-current={key === today ? 'date' : undefined}
            aria-label={`${view.getMonth() + 1}월 ${index + 1}일 ${WEEK[(first.getDay() + index) % 7]}요일`}
            className={key === today ? 'is-today' : undefined}
            onClick={() => choose(key)}>{index + 1}</button>
        })}
      </div>
      {withTime && <div className="date-panel-time">
        <span>시각</span>
        <Dropdown variant="mini" label="시" value={hour} options={HOURS.map(h => ({ value: h, label: `${h}시` }))} onChange={h => setTime(h, minute)} />
        <Dropdown variant="mini" label="분" value={minute} options={minuteOptions.map(m => ({ value: m, label: `${m}분` }))} onChange={m => setTime(hour, m)} />
      </div>}
      <div className="date-panel-foot">
        <button type="button" disabled={required || !value} onClick={() => { onChange(''); close() }}>지우기</button>
        <button type="button" disabled={outOfRange(today)} onClick={() => choose(today)}>오늘</button>
      </div>
    </div>, host ?? document.body)}
  </>
}
