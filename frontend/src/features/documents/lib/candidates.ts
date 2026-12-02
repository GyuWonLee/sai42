import type { Candidate, CandidateDecision } from '../api/documentApi'

/*
 * 값 후보 카드(API 6.12-1 extraction · 6.13)의 계산: 보여 줄 칸, 값 모양, 고친 칸만 고르기, 보낼 수 있는지.
 * 화면(components/CandidateReview)과 테스트가 같이 쓴다
 */

// 카드에 보여 줄 칸과 순서(BE1 후보 필드 이름)
export const FIELDS: Record<Candidate['type'], [string, string][]> = {
  PROJECT: [['projectName', '사업명'], ['client', '발주처'], ['contractorName', '계약자'], ['contractDate', '계약일'], ['periodStart', '수행 시작일'], ['periodEnd', '수행 종료일'], ['totalAmount', '전체 계약금액'], ['shareAmount', '우리 몫 금액'], ['shareRate', '지분율'], ['partyRole', '참여 형태'], ['performanceStatus', '수행 상태'], ['completedDate', '완료일']],
  CERTIFICATION: [['certificationName', '인증명'], ['certificationNo', '인증 번호'], ['issuer', '발급 기관'], ['holderName', '보유 회사'], ['issueDate', '발급일'], ['validFrom', '유효 시작일'], ['validUntil', '유효기간 끝'], ['noExpiry', '무기한']],
}
export const TYPE_LABEL: Record<Candidate['type'], string> = { PROJECT: '실적', CERTIFICATION: '인증' }
export const TITLE_FIELD: Record<Candidate['type'], string> = { PROJECT: 'projectName', CERTIFICATION: 'certificationName' }
// 문서에 적힌 회사 이름 칸(우리 회사 이름과 다르면 알린다)
export const HOLDER_FIELD: Record<Candidate['type'], string> = { PROJECT: 'contractorName', CERTIFICATION: 'holderName' }
const NUMBER_FIELDS = new Set(['totalAmount', 'shareAmount', 'shareRate'])
const PERFORMANCE_STATUS: Record<string, string> = { CONTRACTED: '계약함', IN_PROGRESS: '수행 중', COMPLETED: '수행 완료' }

/** 화면에서 고르는 중인 결정. corrected는 고쳐서 맞음에서 칸 이름 → 친 글자 */
export type Draft = { decision?: CandidateDecision['decision']; corrected: Record<string, string>; certType?: string }

// 무기한(noExpiry, 11-11 BE1)은 참 · 거짓 값이라 글자로는 'true' 또는 빈 칸으로 다룬다
export const raw = (value: unknown) => (value === null || value === undefined || value === false ? '' : String(value))
export function shown(name: string, value: unknown) {
  if (value === null || value === undefined || value === '') return ''
  if ((name === 'totalAmount' || name === 'shareAmount') && typeof value === 'number') return `${value.toLocaleString('ko-KR')}원`
  // 지분율은 0~1 비율로 오면 백분율로 바꾼다
  if (name === 'shareRate' && typeof value === 'number') return `${value <= 1 ? Math.round(value * 1000) / 10 : value}%`
  if (name === 'noExpiry') return value === true ? '무기한' : ''
  if (name === 'performanceStatus') return PERFORMANCE_STATUS[String(value)] ?? String(value)
  return String(value)
}
export const sameCompany = (a: string, b: string) => { const norm = (s: string) => s.replace(/\(주\)|㈜|주식회사|\s/g, '').toLowerCase(); return norm(a) === norm(b) }
export const hasReasons = (reasons: unknown) => Array.isArray(reasons) ? reasons.length > 0 : !!reasons && typeof reasons === 'object' && Object.keys(reasons).length > 0

/** 고쳐서 맞음: 처음 값과 다른 칸만 보낸다. 금액 · 지분율은 숫자로, 비운 칸은 null */
export function correctedValue(candidate: Candidate, draft: Draft) {
  const out: Record<string, string | number | boolean | null> = {}
  for (const [name, typed] of Object.entries(draft.corrected)) {
    if (typed.trim() === raw(candidate.fields[name]?.value)) continue
    const text = typed.trim()
    out[name] = !text ? null : name === 'noExpiry' ? text === 'true' : NUMBER_FIELDS.has(name) ? Number(text.replace(/[,원%\s]/g, '')) : text
  }
  // 무기한으로 고치면 읽은 만료일을 함께 지운다(11-13: 둘 다 남으면 서버에서 값이 부딪힌다)
  if (out.noExpiry === true) out.validUntil = null
  return out
}
/** 보낼 수 있게 정했는지(사업명 없는 실적의 맞음 · 인증 종류 빠짐 · 고친 칸 없음은 아직) */
export function ready(candidate: Candidate, draft?: Draft) {
  if (!draft?.decision) return false
  if (draft.decision === 'REJECT') return true
  if (candidate.type === 'CERTIFICATION' && !draft.certType) return false
  const title = TITLE_FIELD[candidate.type]
  if (draft.decision === 'ACCEPT') return candidate.type !== 'PROJECT' || raw(candidate.fields[title]?.value) !== ''
  const fixed = correctedValue(candidate, draft)
  if (!Object.keys(fixed).length) return false
  return candidate.type !== 'PROJECT' || !!raw(fixed[title] ?? candidate.fields[title]?.value)
}
export const candidateTitle = (candidate: Candidate) => `${TYPE_LABEL[candidate.type]} · ${raw(candidate.fields[TITLE_FIELD[candidate.type]]?.value) || '이름 못 읽음'}`
