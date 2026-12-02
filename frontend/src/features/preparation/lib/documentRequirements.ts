import type { Notice } from '../../notices/data/notices'
import type { DocumentKind, WorkspaceDocument } from '../../documents/lib/documents'

/**
 * 공고가 요구하는 서류. type은 자료함에 올릴 때의 종류(API documentType)다.
 * 공통 자료(common)는 회사 자료함에서 종류와 이름(match)으로 찾고, 이 공고용 자료는 준비 항목에 연결한 자료만 센다(PRE-003A)
 */
export type DocumentRequirement = { id: string; label: string; type: DocumentKind; common: boolean; optional?: boolean; match?: RegExp }
const proposal: DocumentRequirement = { id: 'proposal', label: '제안서와 요약서', type: 'PORTFOLIO', common: false }
// Requirements belong to the notice and stage. These are demo examples,
// not a universal procurement filing rule or a verified institution checklist.
export function noticeDocuments(n: Notice): DocumentRequirement[] {
  if (n.stage === '사전규격') return [{ id: 'opinion', label: '사전규격 의견서', type: 'OTHER', common: false, optional: true }, { ...proposal, optional: true }]
  const docs: DocumentRequirement[] = [proposal, { id: 'price', label: '가격 입찰서', type: 'OTHER', common: false }, { id: 'registration', label: '경쟁입찰참가자격 등록증', type: 'CERTIFICATE', common: true, match: /경쟁입찰|입찰참가|조달 등록/ }]
  if (n.quals.some(q => /중소|소기업/.test(q.name) && q.state !== '해당 없음')) docs.push({ id: 'sme', label: '중소기업 확인서', type: 'CERTIFICATE', common: true, match: /중소|소기업/ })
  if (n.quals.some(q => /직접생산/.test(q.name))) docs.push({ id: 'production', label: '직접생산확인증명서', type: 'CERTIFICATE', common: true, match: /직접생산/ })
  if (n.quals.some(q => /실적/.test(q.name))) docs.push({ id: 'performance', label: '유사 사업 실적증명서', type: 'PROJECT_EVIDENCE', common: true })
  if (n.quals.some(q => q.pending === 'isms')) docs.push({ id: 'isms', label: 'ISMS 인증서', type: 'CERTIFICATE', common: true, match: /isms|정보보호/i })
  docs.push({ id: 'security', label: '보안 서약서', type: 'OTHER', common: false })
  return docs
}
/** 준비 목록에서 이 서류의 항목 id */
export const requirementItemId = (r: Pick<DocumentRequirement, 'label'>) => `d:${r.label}`
/** 자료함의 자료가 이 공통 서류인지: 같은 종류이고, 이름으로 구분해야 하면 이름도 맞아야 한다 */
export const matchesRequirement = (file: WorkspaceDocument, r: DocumentRequirement) => file.draftText === undefined && file.kind === r.type && (!r.match || r.match.test(file.name))
