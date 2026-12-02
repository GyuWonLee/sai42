import { demoStoreSnapshot, type Review } from '../../../app/store'
import { dayIso } from '../../notices/lib/noticeFormat'
import { affKey } from '../../auth/lib/verification'
import type { AffiliationStatus } from '../../auth/lib/verificationRequests'
import type { SubmittedDocumentType } from '../../auth/api/verificationApi'
import { ADMIN_CLAIMS, AFFILIATION_REQUESTS, DISPOSAL_FAILURES, OPERATOR_EMAILS, operatorName } from '../data/admin'
import type { AuditLog, OperatorCompany, OperatorDetail, OperatorListItem, OperatorSummary, StructuringStatus } from './operatorApi'

/*
 * 시연(dev:demo) 가짜 서버 · 운영자 쪽(11-12). 화면(OperatorServer)은 서버와 같은 운영자 API를 부르고,
 * 응답은 예시 요청(소속 확인 · 이의제기) · 이 브라우저에서 가입한 관리자 후보 · 예시 저장소의 처리 결과로 만든다.
 * 처리(승인 · 반려 · 재제출 요청 · 인정 · 기각)는 예시 저장소(review)에 남겨 신청자 화면에도 바로 보인다
 */
type Req = { id: string; type: 'AFFILIATION' | 'ADMIN_CLAIM'; key: string; company: string; bizNo: string; name: string; email: string; auto: string | null; documents: string[]; submitted: string; assignee: string; statement?: string; currentAdmin?: string; closesWith?: string }
const store = () => demoStoreSnapshot()
const me = () => store()?.operator ?? OPERATOR_EMAILS[0]
const iso = (day: string) => `${day}T09:00:00+09:00`
const docType = (name: string): SubmittedDocumentType => name.includes('사업자') ? 'BUSINESS_LICENSE' : 'EMPLOYMENT_EVIDENCE'
const masked = (email: string) => email.replace(/^(.)[^@]*/, '$1***')
/** 처리 기록: 요청 ID → 버전 · 상태(새로고침하면 처음으로) */
const versions = new Map<string, number>()
/** 처리 기록(감사 이력): 이 브라우저에서 연 · 처리한 것만 쌓는다(새로고침하면 처음으로). 서버처럼 대상 하나로 걸러 최신순 */
const audits: AuditLog[] = []
function audit(r: Req, actionType: string, reason: string | null = null) {
  audits.unshift({ auditLogId: `audit-${audits.length + 1}`, operator: { userId: me(), name: operatorName(me()) }, company: { companyId: `demo-${r.bizNo}`, name: r.company }, targetType: 'AFFILIATION_REQUEST', targetId: r.id, actionType, beforeState: null, afterState: null, reason, requestId: null, occurredAt: new Date().toISOString() })
}
const DECIDED: Record<string, Record<string, string>> = {
  AFFILIATION: { APPROVE: 'AFFILIATION_APPROVED', REJECT: 'AFFILIATION_REJECTED', REQUEST_RESUBMISSION: 'AFFILIATION_RESUBMISSION_REQUESTED' },
  ADMIN_CLAIM: { ACCEPT: 'ADMIN_CLAIM_ACCEPTED', REJECT: 'ADMIN_CLAIM_REJECTED', REQUEST_RESUBMISSION: 'ADMIN_CLAIM_RESUBMISSION_REQUESTED' },
}
/** 공고 구조화 처리 현황 예시(시연에는 실행기가 없어 정해 둔 값) */
const structuring = (hours: number): StructuringStatus => {
  const to = new Date(), from = new Date(to.getTime() - hours * 3_600_000)
  return {
    readiness: { executorEnabled: true, autoApproveEnabled: false, callPurgeEnabled: true, ledgerWritable: true },
    holds: { WAITING_FOR_STRUCTURING: 9, 'RETRY_APPROVAL_REQUIRED:CORE_TASKS_NOT_SELECTED': 5, ATTEMPTS_EXHAUSTED: 2, STRUCTURING_RUNNING: 1 },
    window: {
      from: from.toISOString(), to: to.toISOString(),
      attempts: [{ key: 'SUCCEEDED', count: 128 }, { key: 'FAILED', count: 9 }, { key: 'CANCELLED', count: 4 }], uncountedAttempts: 3,
      failureReasons: [{ key: 'MODEL_TIMEOUT', count: 5 }, { key: 'ATTACHMENT_UNREADABLE', count: 4 }, { key: 'CORE_TASKS_NOT_SELECTED', count: 4 }],
      calls: { calls: [{ key: 'MODEL:SUCCEEDED', count: 137 }, { key: 'MODEL:FAILED', count: 4 }], paidModels: 141, inputTokens: 2_130_400, outputTokens: 312_900 },
      adoptedVersions: 128,
    },
  }
}

function requests(): Req[] {
  const s = store()
  const list: Req[] = []
  // 이 브라우저에서 가입한 관리자 후보가 서류를 냈으면 대기열 맨 앞(지금 운영자에게 배정)
  const user = s?.user ?? s?.lastUser
  if (user?.verification === 'candidate' && user.proof) list.push({ id: `live-${affKey(user)}`, type: 'AFFILIATION', key: affKey(user), company: user.company, bizNo: user.bizNo, name: user.name, email: user.email, auto: user.autoCheck ?? null, documents: user.proof.documents, submitted: user.proof.at, assignee: me() })
  for (const r of AFFILIATION_REQUESTS) list.push({ id: r.key.replace(/[^a-z0-9]+/gi, '-'), type: 'AFFILIATION', key: r.key, company: r.company, bizNo: r.bizNo, name: r.name, email: r.email, auto: r.autoResult, documents: r.documents, submitted: r.submitted, assignee: r.assignee, closesWith: r.closesWith })
  for (const c of ADMIN_CLAIMS) list.push({ id: c.key.replace(/[^a-z0-9]+/gi, '-'), type: 'ADMIN_CLAIM', key: c.key, company: c.company, bizNo: c.bizNo, name: c.claimant, email: c.email, auto: null, documents: c.documents, submitted: c.filed, assignee: c.assignee, statement: c.statement, currentAdmin: c.currentAdmin, closesWith: c.closesWith })
  return list
}

// 방금 처리한 결과(11-13): 예시 저장소(review)는 화면이 다시 그려진 뒤에야 바뀌어, 처리 직후 응답이 '대기'로 나갔다.
// 저장소가 따라오기 전까지는 여기 값을 먼저 쓴다
const justDecided = new Map<string, Review>()
function reviewOf(r: Req): Review | undefined {
  const stored = store()?.reviews[r.key], fresh = justDecided.get(r.key)
  if (fresh && stored && stored.result === fresh.result && stored.reason === fresh.reason) justDecided.delete(r.key)
  return fresh ?? stored
}

function statusOf(r: Req): AffiliationStatus {
  const result = reviewOf(r)?.result
  if (r.closesWith) return 'WITHDRAWN'
  return result === 'approved' ? 'APPROVED' : result === 'rejected' ? 'REJECTED' : result === 'resubmit' ? 'RESUBMISSION_REQUIRED' : 'OPERATOR_REVIEW_PENDING'
}
const company = (r: Req) => ({ companyId: `demo-${r.bizNo}`, name: r.company, businessRegistrationNo: r.bizNo.replace(/\D/g, '') })
const assignment = (r: Req) => r.assignee === me() ? 'ME' as const : 'OTHER' as const

function item(r: Req): OperatorListItem {
  const status = statusOf(r)
  const review = reviewOf(r)
  return {
    verificationId: r.id, company: company(r), requester: { name: r.name, email: masked(r.email) }, requestType: r.type, method: 'MANUAL', status,
    autoResultReason: r.auto, latestDocumentTypes: r.documents.map(docType), submittedAt: iso(r.submitted), documentsDueAt: null, assignment: assignment(r),
    disposalStatus: status === 'OPERATOR_REVIEW_PENDING' ? 'NOT_REQUIRED' : 'SUCCEEDED', createdAt: iso(r.submitted),
    reviewedAt: review ? iso(review.at) : null, closedAt: review && review.result !== 'resubmit' ? iso(review.at) : null,
    closeReason: r.closesWith ? 'REQUESTER_WITHDRAWN' as const : review?.result === 'rejected' ? 'OPERATOR_REJECTED' as const : null, reason: review?.reason ?? null,
  }
}

function detail(r: Req): OperatorDetail {
  // 상세에는 목록 전용 칸(최근 서류 종류 · 자동 확인 이유 · 파기 상태)이 없다(백엔드 Detail)
  const { latestDocumentTypes: _latest, autoResultReason: _auto, disposalStatus, ...base } = item(r)
  return {
    ...base,
    disposal: { status: disposalStatus ?? 'NOT_REQUIRED', attemptCount: 0, nextRetryAt: null, lastFailedAt: null, lastError: null }, autoCheck: r.auto ? { resultReason: r.auto, homepageDomain: null, homepageSource: null, domainMatched: false } : null,
    reason: base.reason ?? null, requiredDocumentTypes: [],
    documents: r.documents.map((name, i) => ({ documentId: `${r.id}-d${i}`, documentType: docType(name), submissionNo: 1, format: 'PDF', byteSize: 180_000, submittedAt: iso(r.submitted), disposed: disposalStatus === 'SUCCEEDED' })),
    createdAt: iso(r.submitted), submittedAt: iso(r.submitted), reviewedAt: base.reviewedAt ?? null, closedAt: base.closedAt ?? null, closeReason: base.closeReason ?? null,
    adminClaim: r.type === 'ADMIN_CLAIM' ? { claimReason: r.statement ?? '', previousAdmin: { name: r.currentAdmin ?? '', email: null }, currentAdmin: { name: r.currentAdmin ?? '', email: null }, sameAdmin: true, claimantConnection: 'MEMBER' } : null,
    version: versions.get(r.id) ?? 0,
  }
}

const RESULT: Record<string, 'approved' | 'rejected' | 'resubmit'> = { APPROVE: 'approved', ACCEPT: 'approved', REJECT: 'rejected', REQUEST_RESUBMISSION: 'resubmit' }

/** 요청 하나. 운영자 주소가 아니면 undefined */
export function handleOperatorDemo(method: string, path: string, body: Record<string, unknown>, query: URLSearchParams): unknown {
  if (!path.startsWith('/operator/')) return undefined
  const all = requests()
  let m: RegExpMatchArray | null
  if (method === 'GET' && path === '/operator/summary') {
    const pending = all.filter(r => statusOf(r) === 'OPERATOR_REVIEW_PENDING')
    return { documentsRequired: 0, reviewPending: pending.length, resubmissionRequired: all.filter(r => statusOf(r) === 'RESUBMISSION_REQUIRED').length, reviewPendingAssignedToMe: pending.filter(r => r.assignee === me()).length, reviewPendingUnassigned: 0, disposalFailed: DISPOSAL_FAILURES.length } satisfies OperatorSummary
  }
  if (method === 'GET' && path === '/operator/affiliation-verifications') {
    const status = query.get('status'), type = query.get('requestType'), disposal = query.get('disposalStatus')
    if (disposal === 'FAILED') return { items: [], nextCursor: null, hasNext: false }
    return { items: all.filter(r => (!type || r.type === type) && (status ? statusOf(r) === status : statusOf(r) === 'OPERATOR_REVIEW_PENDING')).map(item), nextCursor: null, hasNext: false }
  }
  if ((m = path.match(/^\/operator\/affiliation-verifications\/([^/]+)$/))) {
    const r = all.find(x => x.id === decodeURIComponent(m![1]))
    if (!r) return undefined
    if (method === 'GET') { audit(r, 'AFFILIATION_VIEWED'); return detail(r) }
    if (method === 'PATCH') return decide(r, body)
  }
  if (method === 'PATCH' && (m = path.match(/^\/operator\/admin-claims\/([^/]+)$/))) {
    const r = all.find(x => x.id === decodeURIComponent(m![1]))
    return r ? decide(r, body) : undefined
  }
  if (method === 'POST' && /^\/operator\/affiliation-verifications\/[^/]+\/disposal-retries$/.test(path)) return { status: 'SUCCEEDED', attemptCount: 1, nextRetryAt: null, lastFailedAt: null, lastError: null }
  if (method === 'GET' && path === '/operator/audit-logs') {
    const target = query.get('targetId')
    return { items: audits.filter(a => !target || a.targetId === target), nextCursor: null, hasNext: false }
  }
  if (method === 'GET' && path === '/operator/notice-structuring/status') return structuring(Number(query.get('hours') ?? 24))
  if (method === 'GET' && path === '/operator/companies') {
    const keyword = query.get('keyword') ?? ''
    const seen = new Map<string, OperatorCompany>()
    for (const r of all) {
      if (keyword && !r.company.includes(keyword)) continue
      const c = seen.get(r.bizNo) ?? { companyId: `demo-${r.bizNo}`, businessRegistrationNo: r.bizNo.replace(/\D/g, ''), name: r.company, createdAt: iso(r.submitted), memberCount: 0, candidateCount: 0, verificationStatus: 'CANDIDATE_ONLY', openVerificationCount: 0 }
      c.candidateCount++; if (statusOf(r) === 'OPERATOR_REVIEW_PENDING') c.openVerificationCount++
      seen.set(r.bizNo, c)
    }
    return { items: [...seen.values()], nextCursor: null, hasNext: false }
  }
  if (method === 'GET' && path === '/operator/reanalysis-dispatches') return { items: [], nextCursor: null, hasNext: false }
  return undefined
}

function decide(r: Req, body: Record<string, unknown>) {
  const result = RESULT[String(body.decision)]
  if (!result) return undefined
  const reason = typeof body.reason === 'string' ? body.reason : undefined
  const documents = Array.isArray(body.requiredDocumentTypes) ? (body.requiredDocumentTypes as string[]).map(t => t === 'BUSINESS_LICENSE' ? '사업자등록증' : '재직 증빙') : undefined
  store()?.review(r.key, result, reason, documents)
  justDecided.set(r.key, { result, at: dayIso(0), ...(reason ? { reason } : {}), ...(documents?.length ? { documents } : {}) })
  audit(r, DECIDED[r.type][String(body.decision)] ?? String(body.decision), reason ?? null)
  versions.set(r.id, (versions.get(r.id) ?? 0) + 1)
  return detail(r)
}

/** 서류 원본 대신 보여 줄 빈 PDF(시연에는 원본 파일이 없다) */
export const demoDocumentBlob = () => new Blob(['%PDF-1.4\n%시연 서류\n'], { type: 'application/pdf' })
