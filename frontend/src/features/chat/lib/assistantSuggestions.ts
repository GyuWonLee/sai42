import { QUESTIONS, type Notice } from '../../notices/data/notices'

/*
 * 먼저 말 걸기(11-03): 지금 화면에서 '채우면 판정이 가장 많이 늘어나는' 부족한 정보 하나를 고른다.
 * 홈 질문판(useTodos)과 같은 기준: 안 답한 회사 정보 질문, 저장하지 않은 재무 정보. 발주기관 문의는 사람이 기관에 묻는 일이라 넣지 않는다.
 * 서버와 연결하면 BE3 판정의 COMPANY_INFO_REQUIRED · BE1 프로필 missingFields · 대화 info-requests(AIC-003~006)가 이 목록이 된다
 */
export type Question = (typeof QUESTIONS)[number]
export type Nudge =
  | { key: string; kind: 'question'; gain: number; question: Question }
  | { key: 'finance'; kind: 'finance'; gain: number }

const FINANCE = /매출|신용평가|재무|자본|부채/

export function pickNudge({ notices, answers, deferred, financeSaved, snoozed }: {
  notices: Notice[]
  answers: Partial<Record<string, unknown>>
  deferred: string[]
  financeSaved: boolean
  snoozed: (key: string) => boolean
}): Nudge | null {
  const waiting = (n: Notice, pending: string) => n.quals.some((q) => q.pending === pending && q.state === '정보 부족')
  const candidates: Nudge[] = QUESTIONS
    .filter((q) => !answers[q.id] && !deferred.includes(q.id))
    .map((q) => ({ key: q.id, kind: 'question' as const, gain: notices.filter((n) => waiting(n, q.id)).length, question: q }))
  if (!financeSaved) candidates.push({ key: 'finance', kind: 'finance', gain: notices.filter((n) => n.quals.some((q) => q.state === '정보 부족' && FINANCE.test(q.name))).length })
  return candidates.filter((c) => c.gain > 0 && !snoozed(c.key)).sort((a, b) => b.gain - a.gain)[0] ?? null
}

/** 하루 세 번까지, '나중에'는 하루 동안 다시 묻지 않는다. 브라우저에만 기억한다(못 읽으면 기본값) */
const KEY = 'sai42.nudge'
type Memo = { day: string; count: number; snooze: Record<string, number> }
const today = () => new Date().toISOString().slice(0, 10)
function read(): Memo {
  try { const m = JSON.parse(localStorage.getItem(KEY) ?? 'null') as Memo | null; return m && m.day === today() ? m : { day: today(), count: 0, snooze: m?.snooze ?? {} } } catch { return { day: today(), count: 0, snooze: {} } }
}
function write(m: Memo) { try { localStorage.setItem(KEY, JSON.stringify(m)) } catch { /* 저장할 수 없는 브라우저 */ } }
export const NUDGE_PER_DAY = 3
export const nudgeMemo = {
  canShow: () => read().count < NUDGE_PER_DAY,
  shown: () => { const m = read(); write({ ...m, count: m.count + 1 }) },
  snoozed: (key: string) => (read().snooze[key] ?? 0) > Date.now(),
  snooze: (key: string) => { const m = read(); write({ ...m, snooze: { ...m.snooze, [key]: Date.now() + 24 * 3600_000 } }) },
}
