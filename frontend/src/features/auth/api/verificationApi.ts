import { api, newIdempotencyKey } from '../../../shared/api/httpClient'
import { getMe } from './authApi'
import type { AffiliationStatus } from '../lib/verificationRequests'

/*
 * 소속 확인(API 6.6) · 관리자 이의제기(6.18) — 신청자 본인 쪽(BE1 AffiliationVerificationController · AdminClaimController, 11-08 연결).
 * 소속 확인: 관리자 후보가 사업자등록증 + 재직 증빙을 내면 운영자가 승인 · 반려 · 재제출 요청을 한다.
 * 이의제기: 이미 관리자가 있는 회사에 사유를 내 요청을 만들고(ADMIN_CLAIM), 같은 서류 제출 경로로 서류를 낸다.
 * 진행 중 요청 번호는 내 정보(/users/me openVerifications, 11-10)에서 찾고, 끝난 요청은 이 브라우저에 기억해 둔 번호로 본다
 */
export type SubmittedDocumentType = 'BUSINESS_LICENSE' | 'EMPLOYMENT_EVIDENCE'
export type VerificationView = {
  verificationId: string
  companyId: string
  requestType: 'AFFILIATION' | 'ADMIN_CLAIM'
  method: 'AUTO' | 'MANUAL'
  status: AffiliationStatus
  /** 가입 때 자동 확인이 실패한 사유 코드 */
  autoResultReason: string | null
  /** 운영자가 남긴 반려 · 재제출 요청 사유 */
  reason: string | null
  /** 이의제기 신청 사유(ADMIN_CLAIM만) */
  claimReason: string | null
  /** 운영자가 다시 내라고 한 서류 종류 */
  requiredDocumentTypes: SubmittedDocumentType[]
  documents: { documentType: SubmittedDocumentType; submissionNo: number; submittedAt: string | null }[]
  /** 서류 제출 기한(제출 대기 · 재제출 요청일 때만). 지나면 요청이 만료된다 */
  documentsDueAt: string | null
  createdAt: string
  submittedAt: string | null
  reviewedAt: string | null
  closedAt: string | null
  /** 닫힌 이유. 진행 중 · 승인이면 null */
  closeReason?: CloseReason | null
  version: number
}

/** 확인 요청 만들기(본문 없음). 진행 중인 요청이 있으면 그 요청(200), 없으면 새로(201) */
export const reapplyVerification = (companyId: string) =>
  api<VerificationView>('POST', `/companies/${companyId}/affiliation-verifications`).then(({ data }) => data)
export const getVerification = (verificationId: string) =>
  api<VerificationView>('GET', `/affiliation-verifications/${verificationId}`).then(({ data }) => data)
/** 철회. 응답은 닫힌 요청(WITHDRAWN). 끝난 요청이면 409 */
export const withdrawVerification = (verificationId: string) =>
  api<VerificationView>('DELETE', `/affiliation-verifications/${verificationId}`).then(({ data }) => data)
/**
 * 서류 제출(multipart: businessLicense + employmentEvidence 둘 다). 202. 형식은 내용으로 판별(PDF · JPG · PNG).
 * 같은 키로 다시 보내면 지금 요청 상태를 돌려준다. 끝난 요청이면 409 AFFILIATION_VERIFICATION_CLOSED
 */
export function submitVerificationDocuments(verificationId: string, businessLicense: File, employmentEvidence: File, idempotencyKey = newIdempotencyKey()) {
  const form = new FormData()
  form.append('businessLicense', businessLicense, businessLicense.name)
  form.append('employmentEvidence', employmentEvidence, employmentEvidence.name)
  return api<VerificationView>('POST', `/affiliation-verifications/${verificationId}/documents`, { body: form, idempotencyKey }).then(({ data }) => data)
}
/** 관리자 이의제기 신청(사유 500자 이하). 201로 서류 제출 대기 요청이 생긴다. 서류는 submitVerificationDocuments로 */
export const applyAdminClaim = (companyId: string, reason: string) =>
  api<VerificationView>('POST', `/companies/${companyId}/admin-claims`, { body: { reason } }).then(({ data }) => data)

export type CloseReason = 'REQUESTER_WITHDRAWN' | 'SUBMISSION_DEADLINE_PASSED' | 'OPERATOR_REJECTED' | 'FIRST_ADMIN_CONFIRMED' | 'USER_WITHDRAWN' | 'ADMIN_CLAIM_ACCEPTED' | 'ADMIN_CHANGED'
/**
 * 지금 진행 중인 내 요청 번호: 내 정보(/users/me)의 openVerifications에서 찾는다. 다른 PC에서도 같다.
 * 닫힌 요청은 목록에서 빠지므로, 끝난 결과(반려 · 철회 등)를 보여 주려면 이 브라우저에 기억해 둔 번호를 쓴다
 */
export const findOpenVerification = (type: 'AFFILIATION' | 'ADMIN_CLAIM', companyId?: string | null) =>
  getMe().then(({ data }) => data.openVerifications?.find((v) => v.requestType === type && (!companyId || v.companyId === companyId))?.verificationId ?? null).catch(() => null)

/** 진행 중(서류 제출 대기 · 운영자 검토 · 재제출 요청) */
export const isOpenVerification = (status: AffiliationStatus) => status === 'DOCUMENTS_REQUIRED' || status === 'OPERATOR_REVIEW_PENDING' || status === 'RESUBMISSION_REQUIRED'
