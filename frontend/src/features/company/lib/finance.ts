import { TODAY } from '../../notices/lib/noticeFormat'

/**
 * 재무 정보를 '넣었다'고 볼지(11-05): 가장 최근에 끝난 해의 매출액이 있어야 한다.
 * 한 칸만 넣어도 '입력함'으로 쳐서 홈 '먼저 채울 정보'의 재무 할 일이 사라지던 것을 고침(공고가 가장 많이 보는 값이 매출액이라서).
 * 예전 저장 모양(한 해 · values)도 읽는다
 */
export function financeReady(raw: string | undefined): boolean {
  try {
    const f = JSON.parse(raw ?? 'null')
    if (!f) return false
    if (f.years) return !!f.years[String(TODAY.getFullYear() - 1)]?.revenue
    return !!f.values?.revenue
  } catch { return false }
}
