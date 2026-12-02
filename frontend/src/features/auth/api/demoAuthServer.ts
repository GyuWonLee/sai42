import { ApiError } from '../../../shared/api/httpClient'
import { passwordProblem } from '../lib/signupFlow'

/*
 * 시연 서버 · 로그인 전 비밀번호 재설정(API 6.19B). 서버처럼 가입 여부와 상관없이 코드를 '보내고', 코드는 화면에 보여 준다(devCode).
 * 시연 계정에는 바꿀 비밀번호 저장소가 없어 완료는 검사만 하고 성공을 돌려준다
 */
const DEMO_CODE = '123456'
const challenges = new Map<string, { email: string; fails: number }>()
const issue = (email: string, id: string = crypto.randomUUID()) => {
  challenges.set(id, { email, fails: challenges.get(id)?.fails ?? 0 })
  const now = Date.now()
  return { challengeId: id, codeExpiresAt: new Date(now + 10 * 60_000).toISOString(), resendAvailableAt: new Date(now + 60_000).toISOString(), devCode: DEMO_CODE }
}

export function handleAuthDemo(method: string, path: string, body: Record<string, unknown>): unknown {
  if (method !== 'POST' || !path.startsWith('/auth/password-resets')) return undefined
  const email = String(body.email ?? '').trim().toLowerCase()
  if (path === '/auth/password-resets') return issue(email)
  const m = path.match(/^\/auth\/password-resets\/([^/]+)\/(resends|completions)$/)
  const challenge = m && challenges.get(m[1])
  if (!m || !challenge || challenge.email !== email) throw new ApiError(422, 'EMAIL_VERIFICATION_EXPIRED', '인증 시간이 만료되었습니다. 인증을 다시 요청해 주세요.')
  if (m[2] === 'resends') return issue(email, m[1])
  if (passwordProblem(String(body.newPassword ?? ''))) throw new ApiError(422, 'PASSWORD_POLICY_VIOLATION', '비밀번호 정책을 충족하지 않습니다.')
  if (challenge.fails >= 5) throw new ApiError(409, 'EMAIL_VERIFICATION_LOCKED', '인증 실패 횟수를 초과했습니다. 인증을 다시 요청해 주세요.')
  if (body.code !== DEMO_CODE) { challenge.fails += 1; throw new ApiError(422, 'EMAIL_VERIFICATION_CODE_INVALID', '인증 코드가 일치하지 않습니다.') }
  challenges.delete(m[1])
  return null
}
