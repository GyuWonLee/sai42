import { Dropdown } from '../../../shared/ui/Dropdown'
import { ArrowRight, CheckCheck, ChevronLeft, ChevronRight, Clock3, Pause, X } from 'lucide-react'
import { useEffect, useState, type CSSProperties, type ReactNode } from 'react'
import { Link } from '../../../shared/motion/NavigationMotion'
import { useAssistant } from '../../chat/components/Assistant'
import type { Notice } from '../../notices/data/notices'
import { dayIso as demoDayIso, daysLeft as demoDaysLeft, dday as demoDday } from '../../notices/lib/noticeFormat'
import type { ScheduleClock } from '../lib/serverPreparation'
import type { ScheduleNotice } from '../lib/preparationSchedule'
import { isScheduleActionable, matchesScheduleItem, nearestDeadlineOffset, nextSchedule, scheduleEvents, scheduleSpan, scheduleState, scheduleTone, SCHEDULE_STATE_LABELS, SCHEDULE_TONE_LABELS, type ScheduleLifecycle, type ScheduleScope, type ScheduleTone } from '../lib/preparationSchedule'
import '../styles/preparation-schedule.css'
import PreparationSchedulePager from './PreparationSchedulePager'
import { useScheduleGesture } from './useScheduleGesture'

const dateKo = (iso: string | null) => iso ? `${Number(iso.slice(5, 7))}월 ${Number(iso.slice(8, 10))}일` : '미확정'
const WEEK = ['일', '월', '화', '수', '목', '금', '토']
const SCOPES: ScheduleScope[] = ['all', 'preparing', 'saved', 'stopped', 'closed', 'completed', 'submitted', 'cancelled']

export type ScheduleItem = { id?: string; description?: string; saved?: boolean; reviewRequired?: boolean; notice: ScheduleNotice & Pick<Notice, 'id' | 'title' | 'agency'> & { noticeStatus?: Notice['noticeStatus'] | null }; lifecycle: ScheduleLifecycle }

export default function PrepSchedule({ items, selectedId, initialScope = 'all', onSelect, clock, additionalRows = [] }: { clock?: ScheduleClock; items: ScheduleItem[]; selectedId?: string; initialScope?: ScheduleScope; onSelect: (id: string) => void; additionalRows?: { id: string; content: ReactNode }[] }) {
  const { dayIso, daysLeft, dday } = clock ?? { dayIso: demoDayIso, daysLeft: demoDaysLeft, dday: demoDday }
  const { setOpen: setChatOpen } = useAssistant()
  const [days, setDays] = useState<7 | 21>(21), [start, setStart] = useState(0)
  const [scope, setScope] = useState<ScheduleScope>(initialScope)
  const [date, setDate] = useState<string | null>(null)
  useEffect(() => { setScope(initialScope) }, [initialScope])
  const offsets = Array.from({ length: days }, (_, i) => start + i)
  const inView = (offset: number) => offset >= start && offset < start + days
  const position = (offset: number) => ((offset - start + .5) / days) * 100
  const scoped = items.filter(item => matchesScheduleItem(item, scope, 'all', null, clock))
  const filtered = scoped.filter(item => matchesScheduleItem(item, 'all', 'all', date, clock)).sort((a, b) => {
    const aNext = nextSchedule(a.notice, clock), bNext = nextSchedule(b.notice, clock)
    return Number(isScheduleActionable(b, clock)) - Number(isScheduleActionable(a, clock)) || daysLeft(a.notice.deadline) - daysLeft(b.notice.deadline) || daysLeft(aNext?.date ?? null) - daysLeft(bNext?.date ?? null) || a.notice.title.localeCompare(b.notice.title)
  })
  const dated = filtered.filter(item => item.notice.deadline)
  const undated = filtered.filter(item => !item.notice.deadline)
  const nearestDeadline = nearestDeadlineOffset(dated.map(item => item.notice), clock)
  const visibleTones = (['green', 'yellow', 'red'] as ScheduleTone[]).filter(tone => filtered.some(item => scheduleTone(item, clock) === tone))
  const openSchedule = (id: string) => { setChatOpen(false); onSelect(id) }
  const reset = () => { setScope('all'); setDate(null) }
  const move = (offset: number) => { setStart(offset); setDate(null) }
  const moveWeek = (by: number) => move(start + by * 7)
  const calendar = useScheduleGesture<HTMLElement>('y', moveWeek)
  const first = new Date(`${dayIso(start)}T00:00:00Z`)
  const range = `${first.getUTCFullYear()}년 ${dateKo(dayIso(start))} – ${dateKo(dayIso(start + days - 1))}`

  const rows = [...dated, ...undated].map(item => {
    const { notice: n } = item
    const state = scheduleState(item, clock)
    const stateLabel = item.reviewRequired && (state === 'preparing' || state === 'completed') ? '재확인 필요' : SCHEDULE_STATE_LABELS[state]
    const span = scheduleSpan(n, start, days, clock)
    const startLabel = n.preparationStarted ? `준비 시작 ${dateKo(n.preparationStarted)}` : n.savedOn ? `저장일 ${dateKo(n.savedOn)}` : ''
    const next = nextSchedule(n, clock)
    const label = n.deadline ? `${next?.label ?? '마감'} ${dateKo(next?.date ?? n.deadline)}` : '일정 확인 필요'
    return { id: item.id ?? n.id, content: <button type="button" className="sch-notice" data-state={state} data-tone={scheduleTone(item, clock)} data-selected={(item.id ?? n.id) === selectedId || undefined}
      aria-haspopup="dialog" aria-label={`${n.title}, ${n.agency ? `${n.agency}, ` : ''}${stateLabel}, ${label}, 공고 확인`}
      aria-description={item.description}
      title={`${n.title}\n${n.agency} · ${stateLabel}\n${[startLabel, ...scheduleEvents(n, clock).map(event => `${event.label} ${dateKo(event.date)}`)].filter(Boolean).join(' · ')}`}
      onClick={() => openSchedule(item.id ?? n.id)}>
      <span className="sch-notice-label"><strong>{n.title}</strong><ScheduleStateMark item={item} clock={clock} /></span>
      <span className="sch-track">
        <span className="sch-columns" aria-hidden>{offsets.map(offset => <i key={offset} />)}</span>
        {inView(0) && <i className="sch-today" style={{ left: `${position(0)}%` }} aria-hidden />}
        {!n.deadline ? <span className="sch-outside">일정 확인 필요</span> : span ? <>
          <i className="sch-bar" data-preparation={!!n.preparationStarted || undefined} data-cut-start={span.cutStart || undefined} data-cut-end={span.cutEnd || undefined} style={{ left: `${span.left}%`, width: `${span.width}%` }} aria-hidden />
          {startLabel && <span className="sr-only">{startLabel}부터 {dateKo(n.deadline)} 마감까지</span>}
          {scheduleEvents(n, clock).filter(event => inView(daysLeft(event.date))).map(event => {
            const x = position(daysLeft(event.date)), end = event.kind === 'deadline', urgent = isScheduleActionable(item, clock) && daysLeft(event.date) >= 0 && daysLeft(event.date) <= 5
            return <span key={event.kind} className="sch-milestone" data-end={end || undefined} style={{ left: `${x}%` }} title={`${event.label} · ${dateKo(event.date)}`}><i aria-hidden />{end && <span data-urgent={urgent || undefined} data-left={x > 75 || undefined}>{dday(event.date)}</span>}</span>
          })}
          {span.cutEnd && <span className="sch-after">{dateKo(n.deadline)} 마감 →</span>}
        </> : inView(daysLeft(n.deadline)) ? <span className="sch-milestone" data-end style={{ left: `${position(daysLeft(n.deadline))}%` }}><i aria-hidden /><span>{dday(n.deadline)}</span></span> : <span className="sch-outside">{daysLeft(n.deadline) < start ? '←' : '→'} {dateKo(n.deadline)} 마감</span>}
      </span>
      <span className="sch-compact-date" data-urgent={!!n.deadline && isScheduleActionable(item, clock) && daysLeft(n.deadline) >= 0 && daysLeft(n.deadline) <= 5 || undefined}>
        {n.deadline ? <><time dateTime={n.deadline}>{dateKo(n.deadline)}</time><b>{dday(n.deadline)}</b></> : <span>일정 확인 필요</span>}
      </span>
    </button> }
  })
  const pageRows = [...rows, ...additionalRows]

  return (
    <section ref={calendar} className="sch" aria-label="관심 공고 일정" style={{ '--days': days } as CSSProperties}>
      <h2 className="sr-only">공고 일정</h2>

      <div className="sch-toolbar">
        <div className="sch-period"><span aria-live="polite">{range}</span><nav aria-label="일정 기간 이동">
          <button type="button" aria-label="한 주 전" onClick={() => moveWeek(-1)}><ChevronLeft size={16} aria-hidden /></button>
          <button type="button" onClick={() => move(0)}>오늘</button>
          <button type="button" aria-label="한 주 뒤" onClick={() => moveWeek(1)}><ChevronRight size={16} aria-hidden /></button>
        </nav>{nearestDeadline !== null && !inView(nearestDeadline) && <button type="button" className="sch-jump-deadline" aria-label={`가까운 마감일 ${dateKo(dayIso(nearestDeadline))} 보기`} onClick={() => move(nearestDeadline - Math.floor(days / 2))}>마감일 보기<ArrowRight size={13} aria-hidden /></button>}</div>
        <div className="sch-tools">
        <div className="sch-scope-select">
          <Dropdown<ScheduleScope> label="표시할 공고" value={scope} options={SCOPES.filter(value => value === 'all' || value === scope || items.some(item => matchesScheduleItem(item, value, 'all', null, clock))).map(value => ({ value, label: `${value === 'all' ? '전체' : value === 'preparing' ? '준비' : SCHEDULE_STATE_LABELS[value]} ${items.filter(item => matchesScheduleItem(item, value, 'all', null, clock)).length}` }))} onChange={value => { setScope(value); setDate(null) }} />
        </div>
        <div className="sch-views" role="group" aria-label="일정 표시 기간">{([7, 21] as const).map(count => <button type="button" key={count} aria-pressed={days === count} onClick={() => { setDays(count); move(0) }}>{count === 7 ? '1주' : '3주'}</button>)}</div>
        </div>
      </div>

      {date && <div className="sch-date-filter"><span>{dateKo(date)} 마감 공고</span><button type="button" onClick={() => setDate(null)} aria-label="날짜 선택 해제"><X size={14} /></button></div>}
      <p className="sr-only" role="status">표시된 공고 {filtered.length}건{date ? `, ${dateKo(date)} 마감` : ''}</p>

      {items.length === 0 && !additionalRows.length ? <div className="sch-empty"><Link to="/notices">공고 살펴보기<ArrowRight size={14} /></Link></div> : pageRows.length > 0 ? <PreparationSchedulePager
        key={`${scope}:${date ?? ''}:${pageRows.map(row => row.id).join('|')}`} rows={pageRows}
        header={
          <div className="sch-axis"><span className="sch-axis-label">공고</span><div className="sch-days">
            {offsets.map(offset => {
              const value = dayIso(offset), d = new Date(`${value}T00:00:00Z`)
              const count = scoped.filter(item => scheduleEvents(item.notice, clock).some(event => event.date === value)).length
              return <button type="button" key={offset} data-today={offset === 0 || undefined} data-weekend={d.getUTCDay() === 0 || d.getUTCDay() === 6 || undefined} aria-pressed={date === value} aria-label={`${dateKo(value)} ${WEEK[d.getUTCDay()]}요일, 마감 공고 ${count}건`} onClick={() => setDate(date === value ? null : value)}><em>{WEEK[d.getUTCDay()]}</em><b>{d.getUTCDate() === 1 ? `${d.getUTCMonth() + 1}/${d.getUTCDate()}` : d.getUTCDate()}</b></button>
            })}
          </div></div>}
        footer={visibleTones.length > 0 && <ul className="sch-legend" aria-label="일정 상태 범례">{visibleTones.map(tone => <li key={tone} data-tone={tone}><i aria-hidden />{SCHEDULE_TONE_LABELS[tone]}</li>)}</ul>}
      /> : <div className="sch-empty"><p>선택한 조건에 해당하는 공고가 없습니다.</p><button type="button" onClick={reset}>전체 일정 보기<ArrowRight size={14} /></button></div>}

    </section>
  )
}

function ScheduleStateMark({ item, clock }: { item: ScheduleItem; clock?: ScheduleClock }) {
  const state = scheduleState(item, clock)
  const Icon = state === 'stopped' ? Pause : state === 'submitted' || state === 'completed' ? CheckCheck : state === 'closed' ? Clock3 : state === 'cancelled' ? X : null
  return Icon ? <Icon className="sch-state-marker" size={13} aria-hidden /> : null
}
