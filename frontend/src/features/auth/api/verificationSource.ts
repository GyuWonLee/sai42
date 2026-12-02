import { DEMO_MODE } from '../../../shared/api/httpClient'
import { dayIso } from '../../notices/lib/noticeFormat'
import type { AffiliationStatus, VerifyLocal } from '../lib/verificationRequests'
import { cancelJoinRequest, rerequestJoin } from './joinRequestApi'
import { applyAdminClaim, findOpenVerification, getVerification, reapplyVerification, submitVerificationDocuments, withdrawVerification, type VerificationView } from './verificationApi'

/*
 * 회사 확인 화면(소속 확인 · 가입 요청 · 관리자 이의제기)의 데이터 통로(11-12).
 * 화면(VerificationPage)은 아래 통로만 쓰고 시연인지 묻지 않는다. 서버는 API 6.4 · 6.6 · 6.18,
 * 시연(dev:demo)은 예시 저장소(낸 서류 · 운영자 결과 · 이 브라우저의 요청 기록)로 같은 응답 모양을 만든다
 */

/** 소속 확인 데이터 통로: 화면(ServerAffiliation)은 하나, 서버 = API 6.6, 시연 = 같은 응답 모양 */
export type AffiliationGateway = {
  open: (companyId: string) => Promise<string | null>
  get: (id: string) => Promise<VerificationView>
  reapply: (companyId: string) => Promise<VerificationView>
  submit: (id: string, businessLicense: File, employmentEvidence: File) => Promise<VerificationView>
  withdraw: (id: string) => Promise<VerificationView>
  /** 상태가 바뀐 뒤 내 정보를 다시 받는다(시연은 저장소가 이미 바뀌어 할 일 없음) */
  reload?: () => Promise<unknown>
}
/** 관리자 이의제기 데이터 통로: 화면(ServerAdminClaim)은 하나, 서버 = API 6.18, 시연 = 같은 응답 모양 */
export type ClaimGateway = Omit<AffiliationGateway, 'reapply'> & { apply: (companyId: string, reason: string) => Promise<VerificationView> }

const serverAffiliation: Omit<AffiliationGateway, 'reload'> = {
  open: companyId => findOpenVerification('AFFILIATION', companyId),
  get: getVerification,
  reapply: reapplyVerification,
  submit: (id, a, b) => submitVerificationDocuments(id, a, b),
  withdraw: withdrawVerification,
}
const serverClaim: Omit<ClaimGateway, 'reload'> = {
  open: companyId => findOpenVerification('ADMIN_CLAIM', companyId),
  get: getVerification,
  apply: applyAdminClaim,
  submit: (id, a, b) => submitVerificationDocuments(id, a, b),
  withdraw: withdrawVerification,
}

/** 개발 서버의 시연 시나리오(?verify=resubmit | rejected | expired | superseded | join-rejected). 시연 데이터에서만 */
export const verifyScenario = (params: URLSearchParams) => import.meta.env.DEV && DEMO_MODE ? params.get('verify') : null

type Review = { result: string; reason?: string; documents?: string[] } | undefined
type Demo = {
  key: string; aff: AffiliationStatus; proofAt: string | null; result: Review; local: VerifyLocal
  update: (patch: Partial<VerifyLocal>) => void
  review: (key: string, result: null) => void
  submitProof: (documents: string[]) => void
  clearProof: () => void
}

/** 소속 확인 통로와 그 회사 ID · 화면을 다시 그릴 키 */
export function affiliationSource(server: { companyId: string | null; reload: () => Promise<unknown> }, demo: Demo): { gateway: AffiliationGateway; companyId: string | null; viewKey: string } {
  if (!DEMO_MODE) return { gateway: { ...serverAffiliation, reload: server.reload }, companyId: server.companyId, viewKey: 'server' }
  const { key, aff, proofAt, result, local, update, review, submitProof, clearProof } = demo
  const id = `demo-${key}`
  const view = (status: AffiliationStatus, submitted = proofAt): VerificationView => ({
    verificationId: id, companyId: 'demo', requestType: 'AFFILIATION', method: 'AUTO', status, autoResultReason: null,
    reason: status === 'REJECTED' || status === 'RESUBMISSION_REQUIRED' ? result?.reason ?? null : null, claimReason: null,
    requiredDocumentTypes: status === 'RESUBMISSION_REQUIRED' ? (result?.documents ?? []).map(d => d.includes('사업자') ? 'BUSINESS_LICENSE' : 'EMPLOYMENT_EVIDENCE') : [],
    documents: [], documentsDueAt: null, createdAt: new Date().toISOString(), submittedAt: submitted, reviewedAt: null, closedAt: null,
    closeReason: status === 'WITHDRAWN' ? 'REQUESTER_WITHDRAWN' : null, version: 0,
  })
  return {
    companyId: 'demo', viewKey: aff,
    gateway: {
      open: async () => id,
      get: async () => view(aff),
      reapply: async () => { if (result) review(key, null); if (proofAt) clearProof(); update({ ended: undefined, round: (local.round ?? 1) + 1 }); return view('DOCUMENTS_REQUIRED', null) },
      submit: async () => { if (result) review(key, null); update({ ended: undefined }); submitProof(['사업자등록증', '재직증명서']); return view('OPERATOR_REVIEW_PENDING', dayIso(0)) },
      withdraw: async () => { if (proofAt) clearProof(); update({ ended: 'WITHDRAWN' }); return view('WITHDRAWN', null) },
    },
  }
}

/** 관리자 이의제기 통로와 회사 ID · 기억해 둔 신청 ID */
export function claimSource(server: { companyId: string | null; reload: () => Promise<unknown>; claimId?: string }, demo: { local: VerifyLocal; claimResult: Review; update: (patch: Partial<VerifyLocal>) => void }): { gateway: ClaimGateway; companyId: string | null; storedId?: string; viewKey: string; remember: boolean } {
  if (!DEMO_MODE) return { gateway: { ...serverClaim, reload: server.reload }, companyId: server.companyId, storedId: server.claimId, viewKey: 'server', remember: true }
  const { local, claimResult, update } = demo
  const view = (status: AffiliationStatus, claim = local.claim): VerificationView => ({
    verificationId: 'demo-claim', companyId: 'demo', requestType: 'ADMIN_CLAIM', method: 'MANUAL', status, autoResultReason: null,
    reason: claimResult?.reason ?? null, claimReason: claim?.statement ?? null, requiredDocumentTypes: [],
    documents: claim ? [{ documentType: 'BUSINESS_LICENSE', submissionNo: 1, submittedAt: claim.at }, { documentType: 'EMPLOYMENT_EVIDENCE', submissionNo: 1, submittedAt: claim.at }] : [],
    documentsDueAt: null, createdAt: claim?.at ?? new Date().toISOString(), submittedAt: claim?.at ?? null, reviewedAt: null, closedAt: null, closeReason: null, version: 0,
  })
  const current = (): AffiliationStatus => claimResult?.result === 'approved' ? 'APPROVED' : claimResult?.result === 'rejected' ? 'REJECTED' : 'OPERATOR_REVIEW_PENDING'
  let pending = ''
  return {
    companyId: 'demo', storedId: local.claim ? 'demo-claim' : undefined, viewKey: `${!!local.claim}:${claimResult?.result ?? ''}`, remember: false,
    gateway: {
      open: async () => (local.claim ? 'demo-claim' : null),
      get: async () => view(current()),
      apply: async (_companyId, reason) => { pending = reason; return view('DOCUMENTS_REQUIRED', { statement: reason, documents: [], at: dayIso(0) }) },
      submit: async () => { const claim = { statement: pending || local.claim?.statement || '', documents: ['사업자등록증', '재직증명서'], at: dayIso(0) }; update({ claim }); return view('OPERATOR_REVIEW_PENDING', claim) },
      withdraw: async () => { update({ claim: undefined }); return view('WITHDRAWN', undefined) },
    },
  }
}

/** 승인됐는지 다시 볼 내 정보. 시연은 저장소가 곧 상태라 다시 볼 것이 없어 null */
export const joinStatus = <T,>(reload: () => Promise<T>): Promise<T | null> => DEMO_MODE ? Promise.resolve(null) : reload()

/**
 * 가입 요청 취소 · 다시 요청. 서버는 API 6.4로 보낸 뒤 상태를 다시 맞추고(after),
 * 시연은 이 브라우저 기록과 계정 연결 상태(relink)만 바꾼다. 실패는 그대로 던진다
 */
export async function changeJoin(kind: 'cancel' | 'rerequest', args: { companyId: string | null; requestId: string | null; message: string; local: () => void; relink: () => void; after: () => Promise<unknown> }) {
  if (DEMO_MODE) { args.local(); args.relink(); return }
  if (kind === 'cancel') {
    if (!args.companyId || !args.requestId) throw new Error('가입 요청을 찾지 못했습니다. 화면을 새로 고친 뒤 다시 시도해 주십시오.')
    await cancelJoinRequest(args.companyId, args.requestId)
    args.local()
  } else {
    if (!args.companyId) throw new Error('다시 요청할 회사를 찾지 못했습니다. 회원가입으로 회사를 다시 골라 주십시오.')
    await rerequestJoin(args.companyId, args.message)
  }
  await args.after()
}
