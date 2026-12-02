import { api, newIdempotencyKey } from '../../../shared/api/httpClient'

/*
 * 팀원 관리 · 관리자 넘기기 · 회원 탈퇴(BE1, backend CompanyMemberController · UserWithdrawalController).
 * 팀원 목록 · 내보내기 · 되돌리기는 기업 관리자만. 관리자를 먼저, 그다음 연결한 순서로 온다.
 * 내보낸 팀원은 7일 안에 되돌릴 수 있다(restorableUntil)
 */
export type MemberView = { memberId: string; name: string; email: string; companyRole: 'ADMIN' | 'MEMBER'; joinedAt: string; domainVerified: boolean; version: number }
export type RemovedMemberView = { memberId: string; name: string; email: string; removedAt: string; restorableUntil: string; restorable: boolean }
type Page<T> = { items: T[]; nextCursor: string | null; hasNext: boolean }

const path = (companyId: string) => `/companies/${companyId}/members`

/** 한 번에 100명씩 끝까지 받는다 */
async function all<T>(url: string): Promise<T[]> {
  const items: T[] = []
  let cursor: string | null = null
  do {
    const query: string = `${url.includes('?') ? '&' : '?'}size=100${cursor ? `&cursor=${encodeURIComponent(cursor)}` : ''}`
    const { data } = await api<Page<T>>('GET', `${url}${query}`)
    items.push(...data.items)
    cursor = data.hasNext ? data.nextCursor : null
  } while (cursor)
  return items
}

export const listMembers = (companyId: string) => all<MemberView>(path(companyId))
/** 최근 7일 안에 내보낸 팀원(되돌리기 대상) */
export const listRemovedMembers = (companyId: string) => all<RemovedMemberView>(`${path(companyId)}?status=REMOVED`)
/** 내보내기. version은 팀원 목록에서 받은 값(다르면 412) */
export const removeMember = (companyId: string, memberId: string, version: number) =>
  api<{ memberId: string; removedAt: string; restorableUntil: string }>('DELETE', `${path(companyId)}/${memberId}?version=${version}`)
export const restoreMember = (companyId: string, memberId: string) =>
  api<{ memberId: string; restoredAt: string }>('POST', `${path(companyId)}/${memberId}/restore`)

/** 관리자 넘기기(API 6.8). 넘기면 나는 일반 회원이 된다. 대상 version이 다르면 412, 대상이 연결된 일반 회원이 아니면 409 */
export const transferAdmin = (companyId: string, body: { targetMemberId: string; reason?: string; version: number }) =>
  api<{ transferId: string; previousAdmin: { memberId: string; name: string }; newAdmin: { memberId: string; name: string }; transferredAt: string }>(
    'POST', `/companies/${companyId}/admin-transfers`, { body, idempotencyKey: newIdempotencyKey() })

/**
 * 회원 탈퇴(API 6.19). 비밀번호로 한 번 더 확인한다(틀리면 422 PASSWORD_MISMATCH).
 * 다른 팀원이 있는 기업의 관리자는 409 LAST_ADMIN_WITHDRAWAL_BLOCKED(관리자를 먼저 넘긴다). 성공하면 서버가 로그인 세션을 모두 끊는다
 */
export const withdraw = (password: string) => api<void>('DELETE', '/users/me', { body: { password } })

/** 이름 변경(API 6.19A, 11-11). 앞뒤 공백을 빼고 50자 이하, 빈 값은 422 VALIDATION_ERROR. 응답은 내 정보(GET /users/me와 같음) */
export const changeName = (name: string) => api<unknown>('PATCH', '/users/me', { body: { name } })
/**
 * 비밀번호 변경(API 6.19A). 성공 204. 422 PASSWORD_POLICY_VIOLATION(새 비밀번호 규칙) · VALIDATION_ERROR(지금과 같음) · PASSWORD_MISMATCH(현재 비밀번호 틀림),
 * 429 TOO_MANY_REQUESTS(15분에 5번 넘게 틀림, Retry-After). 이 기기는 로그인이 이어지고 다른 기기는 최대 15분 뒤 로그아웃된다
 */
export const changePassword = (currentPassword: string, newPassword: string) => api<void>('PUT', '/users/me/password', { body: { currentPassword, newPassword } })
