import { useState } from 'react'
import { dayIso } from '../../notices/lib/noticeFormat'

/*
 * 확인 요청 화면의 요청 상태(시연용). 관리자 후보의 소속 확인 요청(API 4.2 · 6.6)과 승인 대기의 가입 요청(4.10 · 6.4),
 * 관리자 이의제기(6.18)를 이 브라우저에만 둔다. 서류 제출 · 운영자 처리 결과는 store(user.proof · reviews)가 갖고,
 * 여기에는 store에 없는 것(철회 · 만료 · 대체로 끝난 요청, 회차, 가입 요청 상태, 이의제기)만 남긴다
 */
export type AffiliationStatus = 'DOCUMENTS_REQUIRED' | 'OPERATOR_REVIEW_PENDING' | 'RESUBMISSION_REQUIRED' | 'APPROVED' | 'REJECTED' | 'WITHDRAWN' | 'SUPERSEDED' | 'EXPIRED'
export type JoinRequest = { status: 'PENDING' | 'REJECTED' | 'CANCELLED' | 'REMOVED'; at: string; source: 'SIGNUP' | 'RE_REQUEST' | 'ADMIN_CANDIDATE_CONVERTED'; reason?: string; message?: string }
export type AdminClaim = { statement: string; documents: string[]; at: string }
export type VerifyLocal = {
  /** 소속 확인 요청 회차(반려 · 철회 · 만료 뒤 새로 신청하면 +1) */
  round?: number
  /** 이번 소속 확인 요청이 끝난 사유(운영자 승인 · 반려는 reviews에 있다) */
  ended?: 'WITHDRAWN' | 'SUPERSEDED' | 'EXPIRED'
  /** 관리자 후보였다가 다른 직원의 관리자 확정으로 승인 대기가 됨(4.1 규칙 3 · 4) */
  converted?: string
  join?: JoinRequest
  claim?: AdminClaim
  /** 서버 계정(11-08): 지금 소속 확인 요청 ID(내 정보에 없어서 기억해 둔다) */
  verificationId?: string
  /** 서버 계정(11-08): 내 관리자 이의제기 요청 ID */
  claimId?: string
}

const KEY = 'sai42-wireframe2.verify-requests'
function readAll(): Record<string, VerifyLocal> {
  try {
    const raw = localStorage.getItem(KEY)
    const parsed: unknown = raw ? JSON.parse(raw) : {}
    return parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? (parsed as Record<string, VerifyLocal>) : {}
  } catch {
    return {}
  }
}
function writeOne(key: string, value: VerifyLocal) {
  try {
    localStorage.setItem(KEY, JSON.stringify({ ...readAll(), [key]: value }))
  } catch {
    /* 저장하지 못해도 이번 화면에서는 그대로 쓴다 */
  }
}

/** 사람(affKey)마다 요청 상태를 읽고 고친다. 고치면 바로 저장한다 */
export function useVerifyLocal(key: string) {
  const [state, setState] = useState<{ key: string; value: VerifyLocal }>(() => ({ key, value: readAll()[key] ?? {} }))
  // 다른 계정으로 바뀌면 그 사람 것을 다시 읽는다
  const value = state.key === key ? state.value : readAll()[key] ?? {}
  const update = (patch: Partial<VerifyLocal>) => {
    const next = { ...value, ...patch }
    for (const k of Object.keys(next) as (keyof VerifyLocal)[]) if (next[k] === undefined) delete next[k]
    writeOne(key, next)
    setState({ key, value: next })
  }
  return [value, update] as const
}

/**
 * 소속 확인 요청의 지금 상태(4.2). 끝난 요청(철회 · 대체 · 만료)이 먼저, 그다음 운영자 처리 결과, 낸 서류 순
 */
export function affiliationStatus(proof: unknown, review: { result: string } | undefined, local: VerifyLocal): AffiliationStatus {
  if (review?.result === 'approved') return 'APPROVED'
  if (local.ended) return local.ended
  if (review?.result === 'rejected') return 'REJECTED'
  if (review?.result === 'resubmit') return 'RESUBMISSION_REQUIRED'
  return proof ? 'OPERATOR_REVIEW_PENDING' : 'DOCUMENTS_REQUIRED'
}
/** 서류를 낼 수 있는 상태(6.6). 끝난 요청(반려 포함)에 내면 409 AFFILIATION_VERIFICATION_CLOSED라 새 요청부터 만든다 */
export const canSubmitDocuments = (status: AffiliationStatus) => status === 'DOCUMENTS_REQUIRED' || status === 'RESUBMISSION_REQUIRED'
/** 철회할 수 있는 상태(진행 중일 때만) */
export const canWithdraw = (status: AffiliationStatus) => status === 'DOCUMENTS_REQUIRED' || status === 'OPERATOR_REVIEW_PENDING' || status === 'RESUBMISSION_REQUIRED'
/** 새 요청으로 다시 신청해야 하는 상태 */
export const needsNewRequest = (status: AffiliationStatus) => status === 'REJECTED' || status === 'WITHDRAWN' || status === 'EXPIRED'

/** 가입 요청: 가입할 때 자동으로 하나 생긴다 */
export const joinRequestOf = (local: VerifyLocal): JoinRequest => local.join ?? { status: 'PENDING', at: dayIso(0), source: 'SIGNUP' }

// 운영자가 재제출을 요청하며 고른 서류(코드로 올 수도 있다)를 화면 이름으로
const DOC_LABEL: Record<string, string> = { BUSINESS_LICENSE: '사업자등록증', EMPLOYMENT_CERTIFICATE: '재직증명서', EMPLOYMENT_EVIDENCE: '재직 증빙', INSURANCE_CERTIFICATE: '4대보험 가입확인서', HEALTH_INSURANCE_CERTIFICATE: '건강보험 자격득실확인서' }
export const documentLabel = (doc: string) => DOC_LABEL[doc] ?? doc
/** 재제출 요청 서류가 사업자등록증 칸인지 재직 증빙 칸인지 */
export const documentSlot = (doc: string): 'registration' | 'proof' => (doc === 'BUSINESS_LICENSE' || doc.includes('사업자') ? 'registration' : 'proof')
