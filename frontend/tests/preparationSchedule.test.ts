import assert from 'node:assert/strict'
import test from 'node:test'
import { dayIso } from '../src/features/notices/lib/noticeFormat'
import { isScheduleActionable, isScheduleClosed, matchesSchedule, matchesScheduleItem, nearestDeadlineOffset, nextSchedule, scheduleEvents, scheduleSpan, scheduleState, scheduleTone, type ScheduleNotice } from '../src/features/preparation/lib/preparationSchedule'

const notice = (overrides: Partial<ScheduleNotice> = {}): ScheduleNotice => ({ stage: '본공고', posted: dayIso(-5), deadline: dayIso(10), ...overrides })

test('대표 마감이 미연결이면 임박 건수에서 빼고 확인 필요 목록에 남긴다', () => {
  const unknown = notice({ deadline: null })
  assert.deepEqual(scheduleEvents(unknown), [])
  assert.equal(nextSchedule(unknown), undefined)
  assert.equal(matchesSchedule(unknown, 'week'), false)
  assert.equal(matchesSchedule(unknown, 'today'), false)
  assert.equal(matchesSchedule(unknown, 'undated'), true)
  assert.equal(scheduleSpan(unknown, -3, 21), null)
})

test('참가등록이 입찰 마감보다 먼저면 가까운 일정과 임박 필터에 반영한다', () => {
  const upcoming = notice({ registrationDeadline: dayIso(2), deadline: dayIso(12) })
  assert.equal(nextSchedule(upcoming)?.kind, 'registration')
  assert.equal(matchesSchedule(upcoming, 'week'), true)
  assert.equal(matchesSchedule(upcoming, 'all', dayIso(2)), true)
  assert.equal(matchesSchedule(upcoming, 'all', dayIso(3)), false)
  assert.equal(nextSchedule(notice({ registrationDeadline: dayIso(-1) }))?.kind, 'deadline', '지난 참가등록 대신 다음 마감')
})

test('오늘부터 7일은 오늘과 6일 뒤까지, 지난 마감과 7일 뒤는 제외한다', () => {
  for (const offset of [-1, 0, 6, 7]) {
    const n = notice({ deadline: dayIso(offset) })
    assert.equal(matchesSchedule(n, 'week'), offset >= 0 && offset <= 6)
    assert.equal(matchesSchedule(n, 'today'), offset === 0)
  }
})

test('대표 마감 미확정이어도 알려진 참가등록 일정은 유지한다', () => {
  const partial = notice({ deadline: null, registrationDeadline: dayIso(0) })
  assert.equal(matchesSchedule(partial, 'undated'), true)
  assert.equal(matchesSchedule(partial, 'today'), true)
  assert.equal(nextSchedule(partial)?.kind, 'registration')
  assert.equal(scheduleEvents(notice({ stage: '사전규격', deadline: dayIso(1) }))[0].label, '의견등록 마감')
})

test('같은 날 참가등록과 입찰 마감을 합쳐 지우지 않는다', () => {
  const sameDay = notice({ registrationDeadline: dayIso(2), deadline: dayIso(2) })
  assert.equal(scheduleEvents(sameDay).length, 2)
  assert.equal(matchesSchedule(sameDay, 'all', dayIso(2)), true)
})

test('기간 밖 공고는 막대를 만들지 않고, 걸친 구간은 화면 안으로 자른다', () => {
  assert.equal(scheduleSpan(notice({ posted: dayIso(-10), deadline: dayIso(-4) }), -3, 7), null)
  assert.equal(scheduleSpan(notice({ posted: dayIso(8), deadline: dayIso(12) }), -3, 7), null)
  assert.deepEqual(scheduleSpan(notice({ posted: dayIso(-10), deadline: dayIso(10) }), -3, 7), { left: 0, width: 100, cutStart: true, cutEnd: true })
  const sameDay = scheduleSpan(notice({ posted: dayIso(0), deadline: dayIso(0) }), 0, 7)!
  assert.equal(sameDay.width, 0, '당일 공고는 점으로 표시하며 가짜 기간을 만들지 않는다')
  assert.equal(scheduleSpan(notice({ posted: dayIso(3), deadline: dayIso(1) }), 0, 7), null, '역전된 날짜를 정상 기간으로 그리지 않는다')
})

test('준비 시작일을 우선하고 없는 날짜나 역전된 기간은 임의로 채우지 않는다', () => {
  const preparing = notice({ preparationStarted: dayIso(0), posted: dayIso(-10), deadline: dayIso(30) })
  const span = scheduleSpan(preparing, -14, 21)!
  assert.ok(span.left > 0)
  assert.equal(span.cutStart, false)
  assert.equal(span.cutEnd, true)
  assert.equal(scheduleSpan(notice({ posted: null }), 0, 21), null)
  assert.equal(scheduleSpan(notice({ preparationStarted: dayIso(11) }), 0, 21), null)
  assert.equal(scheduleSpan({ ...preparing, deadline: null }, 0, 21), null)
})

test('마감일 이동은 다가오는 가장 가까운 마감, 없으면 최근 마감을 사용한다', () => {
  assert.equal(nearestDeadlineOffset([notice({ deadline: dayIso(28) }), notice({ deadline: dayIso(-1) }), notice({ deadline: dayIso(22) })]), 22)
  assert.equal(nearestDeadlineOffset([notice({ deadline: dayIso(0) }), notice({ deadline: dayIso(1) })]), 0)
  assert.equal(nearestDeadlineOffset([notice({ deadline: dayIso(-8) }), notice({ deadline: dayIso(-2) })]), -2)
  assert.equal(nearestDeadlineOffset([notice({ deadline: null })]), null)
  assert.equal(nearestDeadlineOffset([]), null)
})

test('날짜 미연결은 마감으로 확정하지 않고, 명시된 마감·취소 상태를 우선한다', () => {
  const unknown = { notice: notice({ deadline: null }), lifecycle: 'saved' as const }
  assert.equal(isScheduleClosed(unknown.notice), false)
  assert.equal(scheduleState(unknown), 'saved')
  assert.equal(scheduleState({ ...unknown, notice: { ...unknown.notice, noticeStatus: 'CLOSED' } }), 'closed')
  assert.equal(scheduleState({ ...unknown, notice: { ...unknown.notice, noticeStatus: 'CANCELLED' } }), 'cancelled')
  assert.equal(scheduleState({ notice: notice({ deadline: dayIso(-1) }), lifecycle: 'preparing' }), 'closed')
})

test('마감되어도 중단·접수 기록을 보존하고 마감 필터에서도 찾을 수 있다', () => {
  for (const lifecycle of ['stopped', 'submitted'] as const) {
    const item = { notice: notice({ deadline: dayIso(-1) }), lifecycle }
    assert.equal(scheduleState(item), lifecycle)
    assert.equal(matchesScheduleItem(item, lifecycle), true)
    assert.equal(matchesScheduleItem(item, 'closed'), true)
    assert.equal(isScheduleActionable(item), false)
  }
})

test('중단·접수·취소 공고는 임박 건수에서 제외하되 날짜로는 확인할 수 있다', () => {
  for (const item of [
    { notice: notice({ deadline: dayIso(0) }), lifecycle: 'stopped' as const },
    { notice: notice({ deadline: dayIso(0) }), lifecycle: 'submitted' as const },
    { notice: { ...notice({ deadline: dayIso(0) }), noticeStatus: 'CANCELLED' as const }, lifecycle: 'saved' as const },
  ]) {
    assert.equal(matchesScheduleItem(item, 'all', 'today'), false)
    assert.equal(matchesScheduleItem(item, 'all', 'week'), false)
    assert.equal(matchesScheduleItem(item, 'all', 'all', dayIso(0)), true)
  }
  assert.equal(matchesScheduleItem({ notice: notice({ deadline: dayIso(0) }), lifecycle: 'preparing' }, 'all', 'today'), true)
})

test('일정 색상은 준비 상태를 따르며 재확인이 남으면 완료 색상을 쓰지 않는다', () => {
  const n = notice()
  assert.equal(scheduleTone({ notice: n, lifecycle: 'preparing' }), 'yellow')
  assert.equal(scheduleTone({ notice: n, lifecycle: 'saved' }), 'yellow')
  assert.equal(scheduleTone({ notice: n, lifecycle: 'completed' }), 'green')
  assert.equal(scheduleTone({ notice: n, lifecycle: 'completed', reviewRequired: true }), 'yellow')
  assert.equal(scheduleTone({ notice: n, lifecycle: 'stopped' }), 'red')
})

test('취소·중단·마감은 빨강이며 이미 접수한 기록은 마감 뒤에도 초록으로 보존한다', () => {
  const closed = { ...notice(), noticeStatus: 'CLOSED' as const, serverStatus: true }
  assert.equal(scheduleTone({ notice: closed, lifecycle: 'preparing' }), 'red')
  assert.equal(scheduleTone({ notice: closed, lifecycle: 'completed' }), 'red')
  assert.equal(scheduleTone({ notice: closed, lifecycle: 'stopped' }), 'red')
  assert.equal(scheduleTone({ notice: closed, lifecycle: 'submitted' }), 'green')
  assert.equal(scheduleTone({ notice: { ...closed, noticeStatus: 'CANCELLED' }, lifecycle: 'submitted' }), 'red')
})

test('서버 UNKNOWN·null 상태를 잠정 마감 날짜만으로 빨강으로 바꾸지 않는다', () => {
  for (const noticeStatus of ['UNKNOWN', null] as const) {
    assert.equal(scheduleTone({ notice: { ...notice({ deadline: dayIso(-2), serverStatus: true }), noticeStatus }, lifecycle: 'preparing' }), 'yellow')
  }
  assert.equal(scheduleTone({ notice: notice({ deadline: null, serverStatus: true }), lifecycle: 'preparing' }), 'yellow')
})
