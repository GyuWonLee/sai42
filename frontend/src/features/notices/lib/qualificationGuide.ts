import type { Notice, Qual } from '../data/notices'
import { inferKind, type DocumentKind, type WorkspaceDocument } from '../../documents/lib/documents'
import { canShowEvidence } from './evidenceAccess'

/**
 * 조건을 확인할 자료: 올릴 때의 종류(API documentType)와 화면 이름, 자료함에서 이 조건의 자료를 알아보는 이름(match).
 * 종류가 다섯 가지뿐이라 같은 인증서끼리는 이름으로 구분한다. 이 조건에서 올리면 이름 앞에 서류 이름을 붙여 보낸다(displayName)
 */
export function qualificationDocument(qual: Qual): { kind: DocumentKind; label: string; match?: RegExp } {
  if (/경쟁입찰/.test(qual.name)) return { kind: 'CERTIFICATE', label: '경쟁입찰참가자격 등록증', match: /경쟁입찰|입찰참가|조달 등록/ }
  if (/소프트웨어사업자/.test(qual.name)) return { kind: 'CERTIFICATE', label: '소프트웨어사업자 신고 확인자료', match: /소프트웨어사업자|SW사업자/i }
  if (/실적/.test(qual.name)) return { kind: 'PROJECT_EVIDENCE', label: '관련 실적증명서' }
  if (/중소|소기업/.test(qual.name)) return { kind: 'CERTIFICATE', label: '중소기업 확인서', match: /중소|소기업/ }
  if (/직접생산/.test(qual.name)) return { kind: 'CERTIFICATE', label: '직접생산확인증명서', match: /직접생산/ }
  if (/ISMS/i.test(qual.name)) return { kind: 'CERTIFICATE', label: 'ISMS 인증서', match: /isms|정보보호/i }
  const label = `${qual.name} 확인자료`
  return { kind: inferKind(qual.name), label, match: new RegExp(qual.name.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')) }
}

export function qualificationDocumentPath(notice: Notice, qual: Qual) {
  const params = new URLSearchParams({ notice: notice.id, kind: qualificationDocument(qual).kind, from: 'review', condition: qual.name })
  return `/documents?${params}`
}

/** 자료함의 자료가 이 조건의 자료인지. 자료는 회사 전체 것이라 공고와 상관없이 종류와 이름으로 본다 */
export function matchesQualificationDocument(file: WorkspaceDocument, qual: Qual) {
  const { kind, match } = qualificationDocument(qual)
  return file.draftText === undefined && file.kind === kind && (!match || match.test(file.name))
}

/** Only resolve conditions belonging to this notice; URL text is not a new requirement. */
export function focusedQualification(notice: Notice | undefined, params: URLSearchParams) {
  if (!notice || params.get('from') !== 'review') return undefined
  const condition = params.get('condition')
  if (condition) return notice.quals.find(qual => qual.name === condition)
  const kind = params.get('kind')
  return kind ? notice.quals.find(qual => qualificationDocument(qual).kind === kind && qual.state !== '충족') : undefined
}

/** 기관 문의 문장. 쓸 수 없는 근거면 원문 조항 대신 조건 이름으로 묻는다(API 3.12) */
export function inquiryText(notice: Notice, qual: Qual) {
  return `[${notice.title}] 참여 자격 중 “${canShowEvidence(qual) ? qual.clause : qual.name}”의 인정 범위와 확인에 필요한 증빙을 안내 부탁드립니다.`
}
