import type { Notice, Qual } from '../data/notices'

/*
 * 자격 판단 기준일(기능명세 6.2.2 · SYS-003, API 8.2 representativeReferenceDate · referenceDateType).
 * 공고가 조건에 기준일을 적었으면 그 날(예: '입찰 공고일 현재'), 없으면 입찰참가등록 마감일,
 * 그것도 모르면 입찰 마감일을 잠정으로 쓴다. 사전규격은 입찰 일정이 없어 의견 마감을 잠정으로 둔다.
 * 대표 기준일은 조건별 기준일 중 가장 이른 날. 종류 이름은 화면용 제안값(팀 확정 전)
 */
export type ReferenceDateType = 'NOTICE_STATED' | 'BID_PARTICIPATION_REGISTRATION' | 'BID_CLOSE' | 'OPINION_CLOSE'
/** date가 null이면 마감 미확정 공고라 기준일을 아직 정할 수 없다. 이것만으로 자격 미충족으로 보지 않는다 */
export type ReferenceDate = { type: ReferenceDateType; date: string | null; provisional: boolean; label: string }

const shift = (iso: string, days: number) => new Date(new Date(`${iso}T00:00:00Z`).getTime() + days * 86_400_000).toISOString().slice(0, 10)

/** 공고 일정에서 고른 기본 기준일(조건에 따로 적힌 날이 없을 때) */
export function defaultReferenceDate(n: Notice): ReferenceDate {
  if (n.registrationDeadline) return { type: 'BID_PARTICIPATION_REGISTRATION', date: n.registrationDeadline, provisional: false, label: '입찰참가등록 마감' }
  if (n.stage === '사전규격') return { type: 'OPINION_CLOSE', date: n.deadline, provisional: true, label: '의견 마감' }
  return { type: 'BID_CLOSE', date: n.deadline, provisional: true, label: '입찰 마감' }
}

/** 조건 하나의 기준일: 원문 조항에 적힌 날이 먼저 */
export function conditionReferenceDate(n: Notice, q: Qual): ReferenceDate {
  if (/공고일\s*전일/.test(q.clause)) return { type: 'NOTICE_STATED', date: shift(n.posted, -1), provisional: false, label: '공고일 전일(공고에 명시)' }
  if (/공고일/.test(q.clause)) return { type: 'NOTICE_STATED', date: n.posted, provisional: false, label: '공고일(공고에 명시)' }
  return defaultReferenceDate(n)
}

/** 대표 기준일: 판정에 쓴 조건별 기준일 중 가장 이른 날 */
export function representativeReferenceDate(n: Notice): ReferenceDate {
  const dates = n.quals.filter(q => q.state !== '해당 없음').map(q => conditionReferenceDate(n, q))
  return dates.reduce((a, b) => (b.date !== null && (a.date === null || b.date < a.date) ? b : a), defaultReferenceDate(n))
}
