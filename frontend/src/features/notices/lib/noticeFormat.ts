import type { Notice, Status, QualState, TaskMatch } from '../data/notices'
import { DEMO_MODE } from '../../../shared/api/httpClient'

// 시연 · 공유 화면은 언제 열어도 같은 D-day를 보이도록 오늘 날짜를 고정한다
const DEMO_TODAY = new Date('2026-10-21T00:00:00+09:00')
/** 한국 날짜 기준 그날 0시. 사용자 컴퓨터 시간대와 관계없이 자정에 하루가 바뀐다 */
const kstMidnight = (at: Date) => new Date(`${at.toLocaleDateString('sv-SE', { timeZone: 'Asia/Seoul' })}T00:00:00+09:00`)
/** 화면 기준 오늘(11-11): 시연은 고정 날짜, 서버 화면은 실제 오늘(부를 때마다 다시 계산) */
export const today = () => DEMO_MODE ? DEMO_TODAY : kstMidnight(new Date())
export const TODAY = today()
/** 지금 시각: 시연은 고정된 오늘 0시, 서버 화면은 실제 지금 */
export const nowMs = () => DEMO_MODE ? DEMO_TODAY.getTime() : Date.now()

/** 남은 날. 마감 미확정(대표 마감 null)은 끝이 없는 것으로 보아 Infinity: 임박 · 마감으로 세지 않고 마감순에서 맨 뒤로 간다 */
export function daysLeft(iso: string | null) {
  if (!iso) return Infinity
  return Math.round((new Date(`${iso}T00:00:00+09:00`).getTime() - today().getTime()) / 86_400_000)
}

/** 오늘에서 offset일 뒤의 날짜(YYYY-MM-DD, 한국 시간). 마감 달력에서 쓴다 */
export function dayIso(offset: number) {
  return new Date(today().getTime() + offset * 86_400_000).toLocaleDateString('sv-SE', { timeZone: 'Asia/Seoul' })
}

/** 마감 임박: 남은 날이 5일 이하면 마감 글자를 빨갛게 보여 준다 */
export const isUrgent = (iso: string | null) => daysLeft(iso) <= 5

/** 마감순 정렬. 마감 미확정은 맨 뒤(API 7.1 · 8.1 effective_deadline_at null 마지막) */
export const byDeadlineDate = (a: string | null, b: string | null) => a === b ? 0 : a === null ? 1 : b === null ? -1 : a.localeCompare(b)

/** 마감 미확정 공고의 짧은 표시(D-day 자리). 화면 이름은 팀 용어집 확정 전 잠정안 */
export const DEADLINE_UNKNOWN = '마감일 확인 필요'

export function dday(iso: string | null) {
  if (!iso) return DEADLINE_UNKNOWN
  const n = daysLeft(iso)
  if (n < 0) return '마감'
  return n === 0 ? 'D-day' : `D-${n}`
}

/** 사전규격은 의견 마감, 본공고는 입찰 마감 */
export function deadlineLabel(n: Notice) {
  if (!n.deadline) return n.stage === '사전규격' ? `사전규격 · 의견 ${DEADLINE_UNKNOWN}` : `입찰 ${DEADLINE_UNKNOWN}`
  return n.stage === '사전규격' ? `사전규격 · 의견 마감 ${dday(n.deadline)}` : `입찰 마감 ${dday(n.deadline)}`
}

export function won(amount: number) {
  // 금액을 받지 못한 공고(서버 추천 카드 등)
  if (!Number.isFinite(amount)) return '확인 전'
  const eok = amount / 100_000_000
  if (eok >= 1) return `${Number.isInteger(eok) ? eok : eok.toFixed(1)}억 원`
  return `${Math.round(amount / 10_000).toLocaleString()}만 원`
}

/** 날짜가 없으면(마감 미확정) '미확정' */
export function dateKo(iso: string | null) {
  if (!iso) return '미확정'
  const d = new Date(`${iso}T00:00:00+09:00`)
  return d.toLocaleDateString('ko-KR', { timeZone: 'Asia/Seoul', month: 'long', day: 'numeric' })
}

/**
 * 참여 자격 상태와 실적 근거 보완을 분리한다.
 * label은 자격 상태, note는 추가로 확인할 실적 근거, desc는 상태의 의미다.
 */
export const STATUS: Record<Status, { label: string; note?: string; color: string; dot: string; badge: string; desc: string }> = {
  active: { label: '자격 충족', color: 'text-teal', dot: 'bg-teal', badge: 'bg-mint-soft text-teal', desc: '현재 확인한 정보로 참여 자격을 충족하고, 유사 실적도 확인했습니다. 제출 서류는 별도로 준비해야 합니다.' },
  conditional: { label: '자격 충족', note: '실적 보완 필요', color: 'text-teal', dot: 'bg-teal', badge: 'bg-mint-soft text-teal', desc: '현재 확인한 정보로 참여 자격을 충족합니다. 핵심 과업과 관련된 실적을 확인할 자료가 더 필요합니다.' },
  check: { label: '자격 확인 필요', color: 'text-amber', dot: 'border border-dashed border-amber bg-amber-soft', badge: 'bg-amber-soft text-amber', desc: '회사 정보나 발주기관 확인이 필요한 조건이 있습니다. 확인되지 않은 조건은 미충족과 구분합니다.' },
  no: { label: '참여 제한', color: 'text-hot', dot: 'border-2 border-hot', badge: 'bg-hot-soft text-hot', desc: '근거가 확인된 참여 제한 조건이 있습니다. 상세 화면에서 해당 조건을 확인할 수 있습니다.' },
}

export const statusSummary = (status: Status) => [STATUS[status].label, STATUS[status].note].filter(Boolean).join(' · ')
/**
 * 조건 상태의 화면 이름(API 4.3 자격 상태 배지): 미충족 → 참여 제한(PARTICIPATION_RESTRICTED) · 정보 부족 → 입력 필요(COMPANY_INFO_REQUIRED)
 * · 확인 필요 → 원문 확인 필요(SOURCE_REVIEW_REQUIRED). 보완 필요(ACTION_REQUIRED)는 시연 데이터에 아직 예시가 없다. 안쪽 값은 서버 연결 때 코드로 바꾼다
 */
export const qualificationLabel = (state: QualState) => ({ 충족: '충족', 미충족: '참여 제한', '정보 부족': '입력 필요', '확인 필요': '원문 확인 필요', '해당 없음': '해당 없음' } satisfies Record<QualState, string>)[state]
export const taskMatchLabel = (result: TaskMatch['result'], strength?: TaskMatch['strength']) => strength === '회사 소개' ? '기술 자료만 확인' : ({ '대응 확인': '유사 실적 확인', '일부 대응': '일부 과업 경험', '불일치': '해당 과업 실적 없음', '판단 불가': '확인할 자료 없음' })[result]

export const STATUS_ORDER: Status[] = ['active', 'conditional', 'check', 'no']

/** '2024 ○○ 구축 (5.6억 원)' → '2024 ○○ 구축 · 5.6억 원'. 금액은 줄바꿈에 끊기지 않게 띄어쓰기를 붙는 공백으로 */
export const evidenceText = (t: string) => t.replace(/ \(([^)]+)\)$/, (_, amount: string) => ` · ${amount.replace(/ /g, ' ')}`)

/**
 * 실패 뒤 다시 시도 안내(BE3 FE-04 회신): false는 '다시 시도할 수 없음'만 알린다.
 * '담당자가 확인하고 있습니다'는 실제 운영 접수 상태를 받을 때만 쓴다(retryable=false만으로 약속하지 않는다)
 */
export const retryText = (retryable: boolean | null) =>
  retryable === true ? '잠시 후 다시 시도해 주세요.' : retryable === false ? '현재 다시 시도할 수 없습니다.' : '재시도 가능 여부를 확인할 수 없습니다.'
