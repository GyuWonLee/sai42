import { DEMO_MODE } from './httpClient'

/** 시연 가짜 서버가 쓰는 회사 ID. 화면은 이 값을 몰라도 된다 */
export const DEMO_COMPANY_ID = 'demo'

/**
 * 회사 API를 부를 때 쓸 회사 ID(11-11): 시연 · 서버를 가르는 곳은 여기 하나.
 * 화면은 이 값만 받아 같은 API 함수를 부르고, 시연이면 요청이 가짜 서버로 간다
 */
export function companyIdOf(user: { server?: boolean; companyId?: string | null } | null | undefined): string | null {
  if (!user) return null
  if (DEMO_MODE) return DEMO_COMPANY_ID
  return user.server ? user.companyId ?? null : null
}
