import { api } from '../../../shared/api/httpClient'
import type { JoinRequest } from '../../settings/lib/team'

/*
 * 가입 요청(API 6.4 회원 재요청 · 취소, 6.5 관리자 목록 · 승인 · 반려). 경로는 모두 /companies/{companyId}/join-requests.
 * 승인 · 반려는 목록에서 받은 version을 그대로 보낸다. 다른 관리자가 먼저 처리했으면 412 VERSION_CONFLICT
 */
export type JoinRequestView = {
  requestId: string
  status: 'PENDING' | 'APPROVED' | 'REJECTED' | 'CANCELLED'
  source: 'DIRECT' | 'ADMIN_CANDIDATE_CONVERTED'
  requestedAt: string
  requestNote: string | null
  /** 같은 기업 관리자에게만 이름 · 이메일이 온다 */
  requester: { userId: string; name: string | null; email: string | null }
  domainVerified: boolean
  reviewedAt: string | null
  rejectionReason: string | null
  version: number
}
const path = (companyId: string) => `/companies/${companyId}/join-requests`

/** 대기 중인 요청(관리자). 한 번에 100건까지만 받는다(그보다 많으면 다음 쪽은 아직 부르지 않음) */
export const listPendingJoinRequests = (companyId: string) =>
  api<{ items: JoinRequestView[]; nextCursor: string | null; hasNext: boolean }>('GET', `${path(companyId)}?status=PENDING&size=100`)
export const decideJoinRequest = (companyId: string, requestId: string, body: { decision: 'APPROVE' | 'REJECT'; reason?: string; version: number }) =>
  api<JoinRequestView>('PATCH', `${path(companyId)}/${requestId}`, { body })
/** 반려 · 취소한 같은 기업에 다시 요청(회원). 이미 대기 중이면 그 요청을 돌려준다(200) */
export const rerequestJoin = (companyId: string, message: string) =>
  api<JoinRequestView>('POST', path(companyId), { body: message ? { message } : {} })
/** 본인의 대기 요청 취소(회원). 취소하면 연결이 풀려 UNLINKED가 된다 */
export const cancelJoinRequest = (companyId: string, requestId: string) => api<JoinRequestView>('DELETE', `${path(companyId)}/${requestId}`)

/** 서버 요청 → 설정 > 팀원 목록이 쓰는 모양(요청 시각은 한국 시간) */
export function toTeamRequest(view: JoinRequestView): JoinRequest {
  const at = new Date(view.requestedAt)
  const kst = new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Seoul', year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hour12: false }).format(at)
  return {
    name: view.requester.name ?? '이름 없음',
    email: view.requester.email ?? '',
    requested: kst.slice(0, 10),
    requestedAt: kst.slice(11, 16),
    domainVerified: view.domainVerified,
    source: view.source === 'ADMIN_CANDIDATE_CONVERTED' ? 'converted' : 'direct',
    requestId: view.requestId,
    version: view.version,
    ...(view.requestNote ? { note: view.requestNote } : {}),
  }
}
