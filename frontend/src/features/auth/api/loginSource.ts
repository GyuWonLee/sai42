import { ApiError, DEMO_MODE, setAccessToken } from '../../../shared/api/httpClient'
import { DEFAULT_USER, DEMO_PASSWORD, EXAMPLE, MEMBERS } from '../../company/data/company'
import { isOperatorEmail, OPERATOR_EMAILS } from '../../admin/data/admin'
import { checkLogin, createdAccount, loginAttempts, recordLoginAttempt } from '../lib/signupFlow'
import { loadServerUser, logIn } from './authApi'

/*
 * 로그인 데이터 통로(11-12): 화면(LoginPage)은 signIn 하나만 부르고 시연인지 묻지 않는다.
 * 서버는 API 6.21 로그인 + 내 정보 · 회사 · 관심 분야, 시연(dev:demo)은 예시 계정 · 이 브라우저에서 가입한 계정으로 같은 결과를 돌려준다.
 * 실패는 서버와 같은 ApiError(LOGIN_FAILED · TOO_MANY_REQUESTS)로 던진다
 */
export type LoginProfile = Awaited<ReturnType<typeof loadServerUser>>['profile']
export type LoginOutcome =
  | { kind: 'operator'; email: string }
  | { kind: 'user'; profile: LoginProfile; interests: { fields: string[]; meta: { at: string; by: string | null } | null } | null }

// 시연용 계정(로그인 아이디 = 이메일). 관리자 후보는 무료 메일이라 자동 확인에 실패해 서류를 낸 상태, 승인 대기는 관리자가 있는 회사에 합류를 요청한 상태
const DEMO_ACCOUNTS = {
  admin: { id: DEFAULT_USER.id, name: DEFAULT_USER.name, email: DEFAULT_USER.email, role: '관리자' as const },
  member: { id: 'younghee.lee', name: MEMBERS[1].name, email: MEMBERS[1].email, role: '멤버' as const },
  candidate: { id: 'sample-e22fe82b@example.invalid', name: '정민수', email: 'sample-e22fe82b@example.invalid', company: '한빛데이터', bizNo: '214-86-11234', example: false, role: '관리자' as const, verification: 'candidate' as const, autoCheck: '개인 무료 메일이라 회사 홈페이지 도메인과 맞춰 볼 수 없습니다', proof: { documents: ['사업자등록증', '재직증명서'], at: '2026-10-20' } },
  joining: { id: 'sample-97c9823f@example.invalid', name: '박지훈', email: 'sample-97c9823f@example.invalid', company: EXAMPLE.company, bizNo: EXAMPLE.bizNo, example: false, role: '멤버' as const, verification: 'joining' as const },
  // 연결 없음: 관리자가 회사에서 내보낸 상태(가입 요청 취소 · 반려도 같은 상태가 된다)
  detached: { id: 'sample-64114201@example.invalid', name: '최유진', email: 'sample-64114201@example.invalid', company: EXAMPLE.company, bizNo: EXAMPLE.bizNo, example: false, role: '멤버' as const, verification: 'detached' as const },
}
const accountFor = (email: string) => Object.values(DEMO_ACCOUNTS).find((a) => a.email === email)

/** 이메일 · 비밀번호로 로그인. 이전 사용자(lastUser)는 서버 회사 이름 등을 이어 쓰는 데 쓴다 */
export async function signIn(email: string, password: string, lastUser: Parameters<typeof loadServerUser>[0]): Promise<LoginOutcome> {
  if (!DEMO_MODE) {
    try {
      const { data } = await logIn(email, password)
      setAccessToken(data.accessToken)
      if (data.user.serviceRole === 'OPERATOR') return { kind: 'operator', email }
      const { profile, interests } = await loadServerUser(lastUser)
      return { kind: 'user', profile, interests: interests ?? null }
    } catch (error) {
      setAccessToken(null)
      throw error
    }
  }
  const created = createdAccount<LoginProfile>(email)
  const kind = isOperatorEmail(email) || accountFor(email) || email === DEFAULT_USER.email ? 'demo' : created ? 'created' : null
  const result = checkLogin(kind, password, DEMO_PASSWORD, loginAttempts(email))
  if (!result.ok) {
    if (result.code === 'TOO_MANY_REQUESTS') throw new ApiError(429, 'TOO_MANY_REQUESTS', '로그인 시도가 너무 많습니다.', { retryAfter: Math.ceil(result.retryAfterMs / 1000) })
    recordLoginAttempt(email, false)
    throw new ApiError(401, 'LOGIN_FAILED', '이메일 또는 비밀번호가 맞지 않습니다.')
  }
  recordLoginAttempt(email, true)
  if (isOperatorEmail(email)) return { kind: 'operator', email }
  // 시연용 계정이면 그 사람으로, 이 브라우저에서 가입한 계정이면 가입 때 정해진 회사 · 확인 상태로 들어간다
  return { kind: 'user', profile: (accountFor(email) ?? created ?? { id: email, email }) as LoginProfile, interests: null }
}

/**
 * 역할별로 둘러보기(예시 회사 관리자 · 팀원 · 관리자 후보 · 승인 대기 · 연결 없음 · 운영자). 시연 계정이 있는 곳(시연)에서만 목록이 있다.
 * 서버에는 시연 계정이 없어 빈 목록 → 화면에 이 줄이 나오지 않는다
 */
export const EXPLORE_ROLES = DEMO_MODE ? [
  { key: 'admin', badge: '회사 관리자', tone: 'bg-indigo-soft text-indigo', title: '김싸피', desc: '공고 준비 · 담당자 지정 · 팀원 승인' },
  { key: 'member', badge: '일반 팀원', tone: 'bg-mist text-muted', title: '이영희', desc: '맡은 할 일 준비 · 공고 검토' },
  { key: 'candidate', badge: '관리자 후보', tone: 'bg-amber-soft text-amber', title: '정민수', desc: '회사 소속 확인 중 · 공고 둘러보기' },
  { key: 'joining', badge: '승인 대기', tone: 'bg-amber-soft text-amber', title: '박지훈', desc: '관리자 승인 전 전체 공고만' },
  { key: 'detached', badge: '연결 없음', tone: 'bg-amber-soft text-amber', title: '최유진', desc: '회사에서 내보내짐 · 전체 공고와 저장 목록만' },
  { key: 'operator', badge: '사이42 운영자', tone: 'bg-night text-mint', title: '운영자', desc: '소속 확인 · 관리자 이의제기 처리' },
] as const : []

/** 둘러보기 역할로 바로 들어가기(시연 계정) */
export function exploreAs(key: (typeof EXPLORE_ROLES)[number]['key']): LoginOutcome {
  if (key === 'operator') return { kind: 'operator', email: OPERATOR_EMAILS[0] }
  return { kind: 'user', profile: DEMO_ACCOUNTS[key] as LoginProfile, interests: null }
}
