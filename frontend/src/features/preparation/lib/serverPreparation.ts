import type { PreparationItem, PreparationStatus } from '../api/preparationApi'

export const PREPARATION_STATUS_LABEL: Record<PreparationStatus, string> = { IN_PROGRESS: '준비 중', COMPLETED: '준비 완료', STOPPED: '중단' }

/** Presentation only. Required counts and completion always come from Summary. */
export function requirementLabel(item: Pick<PreparationItem, 'creationSource' | 'required' | 'requiredness' | 'requirednessUnconfirmed' | 'requiredCondition' | 'defaultItem' | 'notApplicable'>) {
  if (item.defaultItem && item.notApplicable === true) return { label: '해당 없음', unconfirmed: false }
  if (item.defaultItem || item.creationSource === 'USER') return { label: item.required ? '필수' : '선택', unconfirmed: false }
  if (item.requirednessUnconfirmed || item.requiredness === 'UNKNOWN') return { label: '필수 여부 확인 필요', unconfirmed: true }
  switch (item.requiredness) {
    case 'MANDATORY': return { label: '필수', unconfirmed: false }
    case 'CONDITIONAL': return { label: '조건 충족 시 필수', unconfirmed: false }
    case 'OPTIONAL': return { label: item.requiredCondition ? '조건부 선택' : '선택', unconfirmed: false }
    default: return { label: '필수 여부 확인 필요', unconfirmed: true }
  }
}

export const canSetNotApplicable = (item: Pick<PreparationItem, 'defaultItem' | 'notApplicable'>) =>
  item.defaultItem === true && typeof item.notApplicable === 'boolean'

export function itemDeadlineInput(instant: string | null | undefined) {
  const date = instant ? Date.parse(instant) : NaN
  return Number.isFinite(date) ? new Date(date + 9 * 3_600_000).toISOString().slice(0, 16) : ''
}

export function itemDeadlineInstant(value: string) {
  return value ? new Date(`${value}+09:00`).toISOString() : undefined
}

export function koreanDate(instant: string | null | undefined) {
  if (!instant || !Number.isFinite(Date.parse(instant))) return null
  return new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Seoul', year: 'numeric', month: '2-digit', day: '2-digit' }).format(new Date(instant))
}

export function createScheduleClock(now = new Date()) {
  const today = koreanDate(now.toISOString())!
  const midnight = Date.parse(`${today}T00:00:00Z`)
  const daysLeft = (date: string | null) => date && /^\d{4}-\d{2}-\d{2}$/.test(date) ? Math.round((Date.parse(`${date}T00:00:00Z`) - midnight) / 86_400_000) : Infinity
  return {
    daysLeft,
    dayIso: (offset: number) => new Date(midnight + offset * 86_400_000).toISOString().slice(0, 10),
    dday: (date: string | null) => !date ? '마감일 확인 필요' : daysLeft(date) < 0 ? '마감' : daysLeft(date) === 0 ? 'D-day' : `D-${daysLeft(date)}`,
  }
}
export type ScheduleClock = ReturnType<typeof createScheduleClock>
