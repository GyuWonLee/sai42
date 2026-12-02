import { useEffect, useState } from 'react'
import { ApiError, DEMO_MODE, getAccessToken, onSessionExpired, refreshAccessToken, setAccessToken } from '../../../shared/api/httpClient'
import { logOut } from '../../auth/api/authApi'

/*
 * 운영자 로그인 상태(11-12): 화면(AdminPage)은 이 훅 · 함수만 쓰고 시연인지 묻지 않는다.
 * 서버는 새로고침하면 메모리의 access 토큰이 없어 refresh 쿠키로 다시 받은 뒤 화면을 그린다.
 * 시연(dev:demo)은 토큰이 없어 바로 그린다(요청은 가짜 서버가 받는다)
 */
export function useOperatorSession(operator: string | null, expire: () => void) {
  const [ready, setReady] = useState(() => DEMO_MODE || !operator || !!getAccessToken())
  // refresh가 503 · 연결 끊김으로 실패하면 로그아웃하지 않고 다시 시도하게 한다(11-13). 401(refresh가 null)만 만료
  const [failed, setFailed] = useState(false)
  const resume = () => {
    setFailed(false)
    refreshAccessToken().then((token) => (token ? setReady(true) : expire())).catch(() => setFailed(true))
  }
  useEffect(() => {
    if (DEMO_MODE || !operator) return
    onSessionExpired(expire)
    if (!ready) resume()
    return () => onSessionExpired(null)
  }, [operator]) // eslint-disable-line react-hooks/exhaustive-deps
  return { ready, failed, retry: resume }
}

/** 운영자 로그아웃: 서버는 refresh 쿠키부터 지운다. 지우지 못하면(503 등) 던져서 다시 하게 한다(401은 이미 끝난 것) */
export async function operatorLogOut() {
  if (DEMO_MODE) return
  try { await logOut() } catch (error) {
    if (!(error instanceof ApiError) || error.status !== 401) throw error
  }
  setAccessToken(null)
}
