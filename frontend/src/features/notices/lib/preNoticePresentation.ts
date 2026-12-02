import { nowMs, today } from './noticeFormat'
import type { NoticeAmount } from '../api/noticeApi'

/*
 * 사전규격 · 발주계획(NTC-009, 11-12) 화면 글자. 서버 값만 쓰고 판정 · 추천은 없다.
 * D-n은 의견등록 마감에서 화면이 계산한다(다른 공고 화면의 D-n과 같은 방식, 11-12 사용자 승인)
 */
export type NoticeKind = 'bid' | 'pre-spec' | 'order-plan'
export const NOTICE_KINDS: { value: NoticeKind; label: string }[] = [
  { value: 'bid', label: '입찰공고' },
  { value: 'pre-spec', label: '사전규격' },
  { value: 'order-plan', label: '발주계획' },
]
export const noticeKind = (value: string | null): NoticeKind => value === 'pre-spec' || value === 'order-plan' ? value : 'bid'

/** 서버 금액(원)을 공고 화면 금액 칸 모양으로 */
export const won = (value: number | null): NoticeAmount | null => typeof value === 'number' && Number.isFinite(value) ? { value, currency: 'KRW' } : null

/** 의견등록 마감까지 남은 날: 'D-2' · '오늘 마감' · '지남'. 시각이 없으면 null */
export function opinionDue(at: string | null): { text: string; urgent: boolean; past: boolean } | null {
  const time = at ? Date.parse(at) : NaN
  if (Number.isNaN(time)) return null
  if (time < nowMs()) return { text: '지남', urgent: false, past: true }
  const days = Math.floor((time - today().getTime()) / 86_400_000)
  return { text: days <= 0 ? '오늘 마감' : `D-${days}`, urgent: days <= 5, past: false }
}

const KST = { timeZone: 'Asia/Seoul' } as const
/** '2026. 11. 14.' (날짜만) */
export const dayText = (at: string | null) => at && Number.isFinite(Date.parse(at)) ? new Intl.DateTimeFormat('ko-KR', { ...KST, year: 'numeric', month: '2-digit', day: '2-digit' }).format(new Date(at)) : null

/** 발주 예정: '2026년 12월'. 달이 없으면 연도만 */
export const planMonth = (year: number | null, month: number | null) => year ? `${year}년${month ? ` ${month}월` : ''}` : month ? `${month}월` : null

/** 계약 방식(조달 방식): 중앙조달 · 자체조달 */
export const PROCUREMENT_METHOD: Record<string, string | null> = { CENTRAL: '중앙조달', SELF: '자체조달', UNKNOWN: null }
