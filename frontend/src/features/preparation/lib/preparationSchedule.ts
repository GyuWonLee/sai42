import type { Notice } from '../../notices/data/notices'
import { daysLeft } from '../../notices/lib/noticeFormat'
import type { ScheduleClock } from './serverPreparation'

export type ScheduleNotice = Pick<Notice, 'stage' | 'deadline' | 'registrationDeadline'> & { posted: string | null; preparationStarted?: string | null; savedOn?: string | null; serverStatus?: boolean }
export type ScheduleFocus = 'all' | 'today' | 'week' | 'undated'
export type ScheduleEvent = { kind: 'registration' | 'deadline'; label: string; date: string }
export type ScheduleLifecycle = 'preparing' | 'saved' | 'stopped' | 'submitted' | 'completed'
export type ScheduleState = ScheduleLifecycle | 'closed' | 'cancelled'
export type ScheduleTone = 'green' | 'yellow' | 'red'
export type ScheduleScope = 'all' | ScheduleState
export type ScheduleEntry = { notice: ScheduleNotice & { noticeStatus?: Notice['noticeStatus'] | null }; lifecycle: ScheduleLifecycle; saved?: boolean; reviewRequired?: boolean }
const DEMO_CLOCK = { daysLeft }
type Clock = Pick<ScheduleClock, 'daysLeft'>
export const SCHEDULE_STATE_LABELS: Record<ScheduleState, string> = {
  preparing: '준비 중', saved: '저장', stopped: '중단', closed: '마감', submitted: '접수 기록', completed: '준비 완료', cancelled: '취소',
}
export const SCHEDULE_TONE_LABELS: Record<ScheduleTone, string> = {
  green: '완료', yellow: '준비·확인 필요', red: '중단·마감·취소',
}

/** 완료는 서버 준비 상태를 따른다. 체크 개수·잠정 날짜만으로 완료나 마감을 추정하지 않는다. */
export function scheduleTone(item: ScheduleEntry, clock: Clock = DEMO_CLOCK): ScheduleTone {
  const state = scheduleState(item, clock)
  if (state === 'cancelled' || state === 'stopped') return 'red'
  // 이미 접수한 기록은 마감 이후에도 완료로 남긴다.
  if (state === 'submitted') return 'green'
  if (isScheduleClosed(item.notice, clock)) return 'red'
  if (state === 'completed' && !item.reviewRequired) return 'green'
  return 'yellow'
}

/** 참여 준비 상태와 공고 마감은 별개다. 중단·접수 기록은 마감 후에도 그대로 남긴다. */
export function isScheduleClosed(notice: ScheduleEntry['notice'], clock: Clock = DEMO_CLOCK) {
  if (notice.serverStatus) return notice.noticeStatus === 'CLOSED'
  return notice.noticeStatus !== 'CANCELLED' && (notice.noticeStatus === 'CLOSED' || clock.daysLeft(notice.deadline) < 0)
}

export function scheduleState({ notice, lifecycle }: ScheduleEntry, clock: Clock = DEMO_CLOCK): ScheduleState {
  if (notice.noticeStatus === 'CANCELLED') return 'cancelled'
  if (lifecycle === 'submitted' || lifecycle === 'stopped' || lifecycle === 'completed') return lifecycle
  return isScheduleClosed(notice, clock) ? 'closed' : lifecycle
}

export function isScheduleActionable(item: ScheduleEntry, clock: Clock = DEMO_CLOCK) {
  const state = scheduleState(item, clock)
  return state === 'preparing' || state === 'saved'
}

export function matchesScheduleItem(item: ScheduleEntry, scope: ScheduleScope, focus: ScheduleFocus = 'all', date: string | null = null, clock: Clock = DEMO_CLOCK) {
  if (scope !== 'all' && (scope === 'closed' ? !isScheduleClosed(item.notice, clock) : scope === 'saved' && item.saved !== undefined ? !item.saved : scheduleState(item, clock) !== scope)) return false
  if (!date && (focus === 'today' || focus === 'week') && !isScheduleActionable(item, clock)) return false
  return matchesSchedule(item.notice, focus, date, clock)
}

// 화면에 전달된 날짜만 사용한다. 일정 미연결과 일정 없음은 구분한다.
export function scheduleEvents(notice: ScheduleNotice, clock: Clock = DEMO_CLOCK): ScheduleEvent[] {
  const events: ScheduleEvent[] = []
  if (notice.registrationDeadline) events.push({ kind: 'registration', label: '참가등록 마감', date: notice.registrationDeadline })
  if (notice.deadline) events.push({ kind: 'deadline', label: notice.stage === '사전규격' ? '의견등록 마감' : '입찰 마감', date: notice.deadline })
  return events.filter(event => Number.isFinite(clock.daysLeft(event.date))).sort((a, b) => a.date.localeCompare(b.date))
}

export function nextSchedule(notice: ScheduleNotice, clock: Clock = DEMO_CLOCK) {
  const events = scheduleEvents(notice, clock)
  return events.find(event => clock.daysLeft(event.date) >= 0) ?? events.at(-1)
}

export function matchesSchedule(notice: ScheduleNotice, focus: ScheduleFocus, date: string | null = null, clock: Clock = DEMO_CLOCK) {
  if (date) return scheduleEvents(notice, clock).some(event => event.date === date)
  if (focus === 'undated') return !notice.deadline
  if (focus === 'all') return true
  return scheduleEvents(notice, clock).some(event => {
    const offset = clock.daysLeft(event.date)
    return offset >= 0 && offset <= (focus === 'today' ? 0 : 6)
  })
}

/** 준비 공고는 시작일, 저장 공고는 저장일을 기준으로 마감까지 표시한다. */
export function scheduleSpan(notice: ScheduleNotice, start: number, days: number, clock: Clock = DEMO_CLOCK) {
  const from = clock.daysLeft(notice.preparationStarted ?? notice.savedOn ?? notice.posted), to = clock.daysLeft(notice.deadline)
  if (!Number.isFinite(from) || !Number.isFinite(to) || from > to || to < start || from > start + days - 1) return null
  const position = (offset: number) => ((offset - start + .5) / days) * 100
  const left = from < start ? 0 : position(from)
  const right = to >= start + days ? 100 : position(to)
  return { left, width: Math.max(right - left, 0), cutStart: from < start, cutEnd: to >= start + days }
}

/** 다가오는 마감이 없으면 가장 최근 마감으로 이동한다. 날짜가 없으면 이동하지 않는다. */
export function nearestDeadlineOffset(notices: ScheduleNotice[], clock: Clock = DEMO_CLOCK): number | null {
  const offsets = notices.map(notice => clock.daysLeft(notice.deadline)).filter(Number.isFinite)
  const upcoming = offsets.filter(offset => offset >= 0)
  return upcoming.length ? Math.min(...upcoming) : offsets.length ? Math.max(...offsets) : null
}
