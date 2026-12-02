import { DEMO_MODE } from '../../../shared/api/httpClient'
import type { Qual } from '../data/notices'

/*
 * 공고 근거 조회 상태(API 3.12 공고 근거 공개 조회 계약). 근거마다 BE2가 조회해 알려 준다.
 * 쓸 수 있음(AVAILABLE)만 인용문 · 쪽 위치를 보여 주고, 사용 금지 · 원본 파기 · 근거 없음 · 조회 실패는 숨긴다.
 * 근거만 숨기고 판정은 그대로 둔다. 조회 실패를 '파기'로 바꾸거나 예전에 받은 인용문으로 채우지 않는다
 */
export type EvidenceAccess = 'AVAILABLE' | 'BLOCKED' | 'DELETED' | 'NOT_FOUND' | 'LOOKUP_FAILED'

/** 숨긴 근거 자리에 보이는 한 줄. 판정이 바뀌지 않았다는 것까지 알린다 */
export const HIDDEN_EVIDENCE_TEXT: Record<Exclude<EvidenceAccess, 'AVAILABLE'>, string> = {
  BLOCKED: '원문 사용이 제한된 근거라 인용문과 위치를 보여 드리지 않습니다.',
  // 원본 삭제 표시만으로 실제 파기까지 끝났다고 단정하지 않는다(10-29 BE3 → BE1 계약 회신)
  DELETED: '원본 자료를 더 쓸 수 없어 인용문과 위치를 보여 드리지 않습니다.',
  NOT_FOUND: '근거를 찾지 못해 인용문과 위치를 보여 드리지 않습니다.',
  LOOKUP_FAILED: '근거를 잠시 불러오지 못했습니다. 잠시 뒤 다시 열어 주십시오.',
}

const DEV_ACCESS: Record<string, EvidenceAccess> = { blocked: 'BLOCKED', deleted: 'DELETED', 'not-found': 'NOT_FOUND', failed: 'LOOKUP_FAILED' }
/** 개발 서버 전용(주소 ?evidence=blocked · deleted · not-found · failed): 열린 화면의 모든 공고 근거를 그 상태로 본다 */
function devEvidenceAccess(): EvidenceAccess | null {
  if (!(import.meta.env?.DEV && DEMO_MODE) || typeof location === 'undefined') return null
  return DEV_ACCESS[new URLSearchParams(location.search).get('evidence') ?? ''] ?? null
}

/** 개발 서버 전용(주소 ?source=none): 원문을 열 수 없는 공고로 본다 */
const devNoSource = () => !!(import.meta.env?.DEV && DEMO_MODE) && typeof location !== 'undefined' && new URLSearchParams(location.search).get('source') === 'none'
/** [원문 보기]를 만들 수 있는지: 서버가 원문 접근 가능 여부를 알려 준다. 파기 · 회수된 원문으로 링크를 만들지 않는다(10-29 BE3 회신) */
export const canOpenSource = (n: { sourceAvailable?: boolean }) => !devNoSource() && n.sourceAvailable !== false

export const evidenceAccessOf = (q: Pick<Qual, 'evidenceAccess'>): EvidenceAccess => devEvidenceAccess() ?? q.evidenceAccess ?? 'AVAILABLE'
export const canShowEvidence = (q: Pick<Qual, 'evidenceAccess'>) => evidenceAccessOf(q) === 'AVAILABLE'
