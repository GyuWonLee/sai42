import { useEffect, useMemo, useState } from 'react'
import { useLocation } from 'react-router'
import { useStore } from '../../../app/store'
import { useAccess } from '../../auth/components/CompanyAccess'
import { isCompanyAdmin } from './team'
import { teamGatewayFor } from './teamGateway'

/*
 * 관리자에게 온 합류 요청 수(API 6.5 대기 목록, 11-13). 왼쪽 메뉴 내 이름 칸에 빨간 점을 띄우는 데 쓴다.
 * 서버가 알려 주지 않으니 화면을 옮길 때 · 창으로 돌아올 때 다시 묻고, 설정 > 팀원에서 처리하면 그 자리에서 맞춘다
 */
const EVENT = 'sai42:join-requests'

/** 설정 > 팀원이 목록을 받거나 승인 · 반려한 뒤 남은 수를 알린다 */
export const announceJoinRequests = (count: number) => window.dispatchEvent(new CustomEvent(EVENT, { detail: count }))

export function usePendingJoinCount() {
  const { user } = useStore()
  const { status } = useAccess()
  const { pathname } = useLocation()
  const admin = isCompanyAdmin(user) && status === 'verified'
  const gateway = useMemo(() => teamGatewayFor(user, user?.companyId), [user])
  const [count, setCount] = useState(0)
  useEffect(() => {
    if (!admin) { setCount(0); return }
    // 가장 나중에 시작한 조회 · 알림만 반영한다(11-13: 승인 뒤 늦게 온 예전 목록이 빨간 점을 다시 띄웠다)
    let latest = 0
    const load = () => { const mine = ++latest; gateway.requests().then((list) => { if (mine === latest) setCount(list.length) }).catch(() => undefined) }
    load()
    const announced = (e: Event) => { latest++; setCount((e as CustomEvent<number>).detail) }
    window.addEventListener('focus', load)
    window.addEventListener(EVENT, announced)
    return () => { latest++; window.removeEventListener('focus', load); window.removeEventListener(EVENT, announced) }
  }, [admin, gateway, pathname])
  return count
}
