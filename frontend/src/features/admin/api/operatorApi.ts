import { API_BASE, ApiError, DEMO_MODE, api, getAccessToken, refreshAccessToken } from '../../../shared/api/httpClient'
import { demoDocumentBlob } from './demoOperatorServer'
import type { CloseReason, SubmittedDocumentType } from '../../auth/api/verificationApi'
import type { AffiliationStatus } from '../../auth/lib/verificationRequests'

/*
 * 운영자(serviceRole OPERATOR) 쪽 — 소속 확인(API 6.17) · 관리자 이의제기(6.18) 처리, 요약, 가입 회사 목록(BE1, 11-08 연결).
 * 목록 · 상세 · 서류 원본은 소속 확인과 이의제기가 같은 경로를 쓰고 requestType으로 나눈다.
 * 진행 중 요청의 상세를 처음 연 운영자가 그 요청을 맡는다(다른 운영자가 맡았으면 409). 처리는 상세에서 받은 version으로(바뀌었으면 412)
 */
export type RequestType = 'AFFILIATION' | 'ADMIN_CLAIM'
export type Assignment = 'UNASSIGNED' | 'ME' | 'OTHER'
type Company = { companyId: string; name: string; businessRegistrationNo: string }
/** email은 앞부분을 가린 값(k***@abc.co.kr) */
type Requester = { name: string; email: string | null }
export type OperatorListItem = {
  verificationId: string
  company: Company
  requester: Requester
  requestType: RequestType
  method: 'AUTO' | 'MANUAL'
  status: AffiliationStatus
  autoResultReason: string | null
  latestDocumentTypes: SubmittedDocumentType[]
  submittedAt: string | null
  documentsDueAt: string | null
  assignment: Assignment
  disposalStatus?: DisposalStatus
  /** 11-10: 시각 · 닫힌 이유 · 반려/재제출 사유. 예전 서버는 주지 않는다 */
  createdAt?: string
  reviewedAt?: string | null
  closedAt?: string | null
  closeReason?: CloseReason | null
  reason?: string | null
}
export type DisposalStatus = 'NOT_REQUIRED' | 'PENDING' | 'PROCESSING' | 'SUCCEEDED' | 'FAILED'
/** 제출 서류 파기 상태(BE1 안내 11-08 2.13). lastError: STORAGE_DELETE_FAILED · UNEXPECTED_ERROR */
export type Disposal = { status: DisposalStatus; attemptCount: number; nextRetryAt: string | null; lastFailedAt: string | null; lastError: string | null }
export type OperatorDocument = { documentId: string; documentType: SubmittedDocumentType; submissionNo: number; format: string; byteSize: number; submittedAt: string; disposed: boolean }
export type ClaimantConnection = 'MEMBER' | 'JOIN_APPROVAL_PENDING' | 'JOIN_REJECTED' | 'UNLINKED' | 'ADMIN' | 'OTHER_COMPANY' | 'OTHER'
export type OperatorDetail = {
  verificationId: string
  company: Company
  requester: Requester
  requestType: RequestType
  method: 'AUTO' | 'MANUAL'
  status: AffiliationStatus
  autoCheck: { resultReason: string | null; homepageDomain: string | null; homepageSource: string | null; domainMatched: boolean | null } | null
  reason: string | null
  requiredDocumentTypes: SubmittedDocumentType[]
  documents: OperatorDocument[]
  documentsDueAt: string | null
  createdAt: string
  submittedAt: string | null
  reviewedAt: string | null
  closedAt: string | null
  closeReason: string | null
  assignment: Assignment
  adminClaim: { claimReason: string; previousAdmin: Requester; currentAdmin: Requester | null; sameAdmin: boolean; claimantConnection: ClaimantConnection } | null
  disposal?: Disposal
  version: number
}
export type OperatorSummary = { documentsRequired: number; reviewPending: number; resubmissionRequired: number; reviewPendingAssignedToMe: number; reviewPendingUnassigned: number; disposalFailed: number }
export type OperatorCompany = { companyId: string; businessRegistrationNo: string; name: string; createdAt: string; memberCount: number; candidateCount: number; verificationStatus: 'ADMIN_CONFIRMED' | 'CANDIDATE_ONLY' | 'NO_ADMIN' | 'NO_MEMBER'; openVerificationCount: number }
type Page<T> = { items: T[]; nextCursor: string | null; hasNext: boolean }

const BASE = '/operator/affiliation-verifications'
export const getOperatorSummary = () => api<OperatorSummary>('GET', '/operator/summary').then(({ data }) => data)
/** status · disposalStatus를 둘 다 비우면 검토 대기만. disposalStatus만 주면 요청 상태는 거르지 않는다(파기 실패만 볼 때) */
export function listOperatorRequests(filter: { status?: AffiliationStatus; disposalStatus?: DisposalStatus; companyId?: string }, requestType?: RequestType) {
  const q = new URLSearchParams({ size: '100' })
  if (filter.status) q.set('status', filter.status)
  if (filter.disposalStatus) q.set('disposalStatus', filter.disposalStatus)
  if (filter.companyId) q.set('companyId', filter.companyId)
  if (requestType) q.set('requestType', requestType)
  return api<Page<OperatorListItem>>('GET', `${BASE}?${q}`).then(({ data }) => data.items)
}
/** 상세. 진행 중이면 이 운영자가 맡는다(다른 운영자 담당이면 409) */
// 같은 상세를 동시에 두 번 부르면 서버 감사 기록에 '요청 열람'이 두 줄 남는다(개발 모드는 화면을 두 번 그림). 받는 중이면 그 요청을 같이 쓴다
const detailInFlight = new Map<string, Promise<OperatorDetail>>()
export const getOperatorRequest = (verificationId: string) => {
  const running = detailInFlight.get(verificationId)
  if (running) return running
  const request = api<OperatorDetail>('GET', `${BASE}/${verificationId}`).then(({ data }) => data).finally(() => detailInFlight.delete(verificationId))
  detailInFlight.set(verificationId, request)
  return request
}
/** 소속 확인 처리. 반려 · 재제출 요청은 사유 필수, 재제출 요청은 서류 종류 1개 이상 */
export const decideAffiliation = (verificationId: string, body: { decision: 'APPROVE' | 'REJECT' | 'REQUEST_RESUBMISSION'; reason?: string; requiredDocumentTypes?: SubmittedDocumentType[]; version: number }) =>
  api<OperatorDetail>('PATCH', `${BASE}/${verificationId}`, { body }).then(({ data }) => data)
/** 이의제기 처리. 사유 필수. 인정이면 기존 관리자 처리(일반 회원으로 남김 · 연결 종료) 필수 */
export const decideAdminClaim = (claimId: string, body: { decision: 'ACCEPT' | 'REJECT' | 'REQUEST_RESUBMISSION'; reason: string; previousAdminAction?: 'KEEP_AS_MEMBER' | 'DISCONNECT'; requiredDocumentTypes?: SubmittedDocumentType[]; version: number }) =>
  api<OperatorDetail>('PATCH', `/operator/admin-claims/${claimId}`, { body }).then(({ data }) => data)
/** 파기 재시도: 끝난 요청의 파기 대기 · 실패 서류를 바로 다시 지운다. 응답은 시도 뒤 disposal */
export const retryDisposal = (verificationId: string) => api<Disposal>('POST', `${BASE}/${verificationId}/disposal-retries`).then(({ data }) => data)
/** 감사 이력(대상 하나의 처리 이력). 최신순. 조회도 기록에 남는다 */
export type AuditLog = { auditLogId: string; operator: { userId: string; name: string } | null; company: { companyId: string; name: string } | null; targetType: string; targetId: string; actionType: string; beforeState: Record<string, unknown> | null; afterState: Record<string, unknown> | null; reason: string | null; requestId: string | null; occurredAt: string }
export const listAuditLogs = (targetId: string) =>
  api<Page<AuditLog>>('GET', `/operator/audit-logs?targetType=AFFILIATION_REQUEST&targetId=${targetId}&size=50`).then(({ data }) => data.items)
/*
 * 공고 구조화 처리 현황(BE2 11-12, 운영자 읽기 전용). 최근 hours시간(1~720, 기본 24)의 시도 · 실패 사유 · AI 호출과
 * 아직 반영 안 된 공고의 보류 사유별 건수, 실행 스위치 값. 건수는 서버가 센 값 그대로 쓴다(화면에서 더하지 않는다)
 */
export type StructuringCount = { key: string; count: number }
export type StructuringStatus = {
  readiness: { executorEnabled: boolean; autoApproveEnabled: boolean; callPurgeEnabled: boolean; ledgerWritable: boolean }
  holds: Record<string, number>
  window: { from: string; to: string; attempts: StructuringCount[]; uncountedAttempts: number; failureReasons: StructuringCount[]; calls: { calls: StructuringCount[]; paidModels: number; inputTokens: number; outputTokens: number }; adoptedVersions: number }
}
export const getStructuringStatus = (hours: number) =>
  api<StructuringStatus>('GET', `/operator/notice-structuring/status?hours=${hours}`).then(({ data }) => data)
export function listOperatorCompanies(keyword: string) {
  const q = new URLSearchParams({ size: '100' })
  if (keyword.trim()) q.set('keyword', keyword.trim())
  return api<Page<OperatorCompany>>('GET', `/operator/companies?${q}`).then(({ data }) => data.items)
}
/*
 * 재분석 요청(6.17D, 11-09): 회사 정보가 바뀌어 BE3에 다시 분석하라고 보낸 요청. 최신순.
 * DELIVERED는 BE3가 받았다는 뜻이지 분석이 끝났다는 뜻이 아니다. FAILED(재시도 한도 넘김)만 다시 보낼 수 있다
 */
export type DispatchStatus = 'QUEUED' | 'DELIVERING' | 'DELIVERED' | 'FAILED'
export type ReanalysisDispatch = {
  dispatchRequestId: string; companyId: string; companyName: string; eventType: string; triggerType: string; changeType: string; dataBasis: string
  deliveryStatus: DispatchStatus; attemptCount: number; maxAttempts: number; lastError: string | null
  /** QUEUED이고 BE3 '준비 안 됨'으로 기다리는 중(시도 횟수에 세지 않음) */
  notReady: boolean
  nextRetryAt: string | null; createdAt: string; deliveredAt: string | null
}
export function listReanalysisDispatches(status?: DispatchStatus, companyId?: string) {
  const q = new URLSearchParams({ size: '100' })
  if (status) q.set('status', status)
  if (companyId) q.set('companyId', companyId)
  return api<Page<ReanalysisDispatch>>('GET', `/operator/reanalysis-dispatches?${q}`).then(({ data }) => data.items)
}
/** FAILED를 다시 보낸다(시도 횟수 0, 마지막 오류는 남음). FAILED가 아니면 409 */
export const requeueReanalysisDispatch = (dispatchRequestId: string) =>
  api<ReanalysisDispatch>('POST', `/operator/reanalysis-dispatches/${dispatchRequestId}/requeues`).then(({ data }) => data)

/** 제출 서류 원본(화면 표시용 inline, no-store). Authorization이 필요해 fetch로 받아 Blob으로 */
export async function fetchOperatorDocument(verificationId: string, documentId: string): Promise<Blob> {
  // 시연에는 원본 파일이 없어 빈 서류를 보인다
  if (DEMO_MODE) return demoDocumentBlob()
  const get = () => fetch(`${API_BASE}${BASE}/${verificationId}/documents/${documentId}/content`, { credentials: 'include', headers: { ...(getAccessToken() ? { Authorization: `Bearer ${getAccessToken()}` } : {}) } })
  let response = await get().catch(() => { throw new ApiError(0, 'NETWORK_ERROR', '서버에 연결하지 못했습니다. 잠시 후 다시 시도해 주십시오.') })
  if (response.status === 401 && await refreshAccessToken().catch(() => null)) response = await get()
  if (response.ok) return response.blob()
  const json = await response.json().catch(() => null)
  throw new ApiError(response.status, json?.error?.code ?? 'UNKNOWN', json?.error?.message ?? '서류를 열지 못했습니다.')
}
