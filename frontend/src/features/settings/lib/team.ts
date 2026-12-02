import { JOIN_REQUESTS, MEMBERS } from '../../company/data/company'

export type TeamUser = { name: string; email: string; example?: boolean; role?: string } | null | undefined
export type TeamMember = (typeof MEMBERS)[number]

/**
 * 우리 회사 팀원(설정 > 팀원과 같은 목록).
 * 로그인한 사람이 이미 팀원 목록에 있으면(예: 멤버 이영희) 그대로, 아니면 첫 사람(관리자)을 로그인한 나로 바꾼다.
 * 새로 가입한 회사는 아직 나 혼자다
 */
export function teamOf(user: TeamUser): TeamMember[] {
  const members = user?.example === false ? MEMBERS.slice(0, 1) : MEMBERS
  if (user && members.some((m) => m.email === user.email)) return members
  return members.map((m, i) => (i === 0 && user ? { ...m, name: user.name, email: user.email } : m))
}

/** 관리자인지: 역할이 없으면 처음 가입한 사람이라 관리자로 본다 */
export const isCompanyAdmin = (user: TeamUser) => (user?.role ?? '관리자') === '관리자'

/**
 * 합류 요청(API 6.5 가입 요청 목록). 기업 관리자만 본다(11장).
 * requestedAt: 요청 시각. domainVerified: 가입할 때 이메일 도메인이 회사 홈페이지 도메인과 맞았는지(자동 확인 통과).
 * source: 직접 가입 / 관리자 후보에서 전환(같은 회사의 다른 사람이 먼저 관리자로 확정되어 자동으로 합류 요청이 된 경우, 4.1 규칙 3)
 */
export type JoinSource = 'direct' | 'converted'
// requestId · version: 서버 요청에만 있다(승인 · 반려에 그대로 보낸다). note: 요청자가 남긴 말
export type JoinRequest = { name: string; email: string; requested: string; requestedAt: string; domainVerified: boolean; source: JoinSource; requestId?: string; version?: number; note?: string }
export const JOIN_SOURCE_LABEL: Record<JoinSource, string> = { direct: '직접 가입', converted: '관리자 후보에서 전환' }

// data/company.ts의 JOIN_REQUESTS에 없는 값(요청 시각 · 도메인 확인 · 경로)을 여기서 채운다. 없는 사람은 직접 가입 · 확인 안 됨으로 본다
const REQUEST_EXTRA: Record<string, Pick<JoinRequest, 'requestedAt' | 'domainVerified' | 'source'>> = {
  'sample-97c9823f@example.invalid': { requestedAt: '14:32', domainVerified: true, source: 'direct' },
}
// 시연용 두 번째 요청: 개인 메일로 가입해 관리자 후보였다가, 김싸피가 먼저 관리자로 확정되면서 합류 요청으로 바뀐 사람
const CONVERTED_EXAMPLE: JoinRequest = { name: '정하늘', email: 'sample-8ee8f691@example.invalid', requested: '2026-10-21', requestedAt: '10:05', domainVerified: false, source: 'converted' }

/** 우리 회사에 들어온 합류 요청. 새로 가입한 회사는 아직 없다 */
export function joinRequestsOf(user: TeamUser): JoinRequest[] {
  if (user?.example === false) return []
  const base = JOIN_REQUESTS.map((r): JoinRequest => ({ ...r, ...(REQUEST_EXTRA[r.email] ?? { requestedAt: '', domainVerified: false, source: 'direct' }) }))
  return [...base, CONVERTED_EXAMPLE]
}

// 반려 사유: 요청한 사람에게 그대로 보인다(6.5 반려 시 reason 필수)
export const JOIN_REJECT_REASONS = ['우리 회사 직원이 아닙니다', '이미 퇴사한 사람입니다', '다른 계정으로 이미 합류했습니다']
