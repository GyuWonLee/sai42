import { useEffect, useState } from 'react'
import { LogOut } from 'lucide-react'
import { AnimatePresence } from 'motion/react'
import { Navigate, useLocation } from 'react-router'
import OperatorServer from '../components/OperatorServer'
import { setAccessToken } from '../../../shared/api/httpClient'
import { showToast } from '../../../shared/ui/Toast'
import { useNavigate } from '../../../shared/motion/NavigationMotion'
import { Mark42 } from '../../../shared/brand/Logo'
import { useStore } from '../../../app/store'
import { operatorName } from '../data/admin'
import { operatorLogOut, useOperatorSession } from '../api/operatorSession'
import { SessionRetry } from '../../../shared/ui/SessionRetry'
import Modal from '../../../shared/ui/Modal'
import { changePassword } from '../../auth/api/memberApi'
import { PasswordChangeForm } from '../../settings/components/PasswordChangeForm'

/*
 * 운영자 화면(서비스 운영자, API serviceRole OPERATOR, 11-12): 시연(dev:demo)과 서버 모두 이 화면 하나(OperatorServer).
 * 소속 확인 처리(6.17) · 관리자 이의제기(6.18) · 가입 회사 · 재분석 요청 · 서류 파기. 시연이면 운영자 API 요청을 가짜 서버(demoOperatorServer)가 받는다
 */
export default function Admin() {
  const { operator, setOperator } = useStore()
  const navigate = useNavigate()
  const { pathname } = useLocation()
  const [passwordOpen, setPasswordOpen] = useState(false)
  const { ready, failed, retry } = useOperatorSession(operator, () => { setAccessToken(null); setOperator(null); navigate('/login', { replace: true, state: { notice: 'expired' } }) })
  // 목록 길이에 따라 세로 스크롤 막대가 생겼다 없어지며 화면이 좌우로 흔들리지 않게 막대 자리를 늘 비워 둔다
  useEffect(() => {
    const root = document.documentElement
    root.style.scrollbarGutter = 'stable'
    return () => { root.style.scrollbarGutter = '' }
  }, [])
  // 운영자 이메일로 로그인한 사람만 들어온다. 주소(/admin)만 알아서는 열리지 않는다
  if (!operator) return <Navigate to="/login" replace />
  if (failed) return <SessionRetry onRetry={retry} />
  const me = operator
  return (
    <div className="operator-shell min-h-svh bg-canvas">
      {/* 운영 쪽 머리: 서비스 화면과 헷갈리지 않게 짙은 남색 띠 */}
      <header className="bg-night text-white">
        <div className="mx-auto flex h-14 max-w-6xl items-center gap-3 px-5 sm:px-8">
          <Mark42 className="size-8 rounded-md text-[13px]" />
          <span className="text-[15px] font-bold">사이42 운영</span>
          <span className="ml-auto hidden text-[13px] text-white/60 sm:block">
            {/* 이름을 모르는 운영자(서버 로그인은 이름을 주지 않는다)는 이메일만 한 번 */}
            {operatorName(me) !== me && `${operatorName(me)} · `}{me}
          </span>
          {/* 비밀번호 바꾸기(6.19A): 운영자도 회원과 같은 API. 설정 화면이 없어 머리에서 창으로 연다 */}
          <button type="button" onClick={() => setPasswordOpen(true)} className="rounded-md px-2 py-1 text-[13px] font-semibold text-white/70 hover:bg-white/10 hover:text-white">
            비밀번호 바꾸기
          </button>
          <button
            type="button"
            onClick={async () => {
              try { await operatorLogOut() } catch { return showToast('로그아웃하지 못했습니다. 잠시 뒤 다시 시도해 주십시오.') }
              setOperator(null)
              navigate('/login', { replace: true, viewTransition: false })
            }}
            className="inline-flex items-center gap-1.5 rounded-md px-2 py-1 text-[13px] font-semibold text-white/70 hover:bg-white/10 hover:text-white"
          >
            <LogOut className="size-4" /> 로그아웃
          </button>
        </div>
      </header>
      <main className="mx-auto max-w-6xl px-5 pb-24 pt-8 sm:px-8">
        {/* 새로고침 뒤 로그인 상태를 다시 받는 동안은 머리 띠만 먼저 그린다(화면 전체가 하얗게 비지 않게) */}
        {ready && <OperatorServer section={pathname === '/admin/companies' ? 'companies' : pathname === '/admin/reanalysis' ? 'reanalysis' : pathname === '/admin/structuring' ? 'structuring' : pathname === '/admin/claims' ? 'claim' : 'aff'} />}
      </main>
      <AnimatePresence>{passwordOpen && (
        <Modal compact title="비밀번호 바꾸기" onClose={() => setPasswordOpen(false)}>
          <div className="grid gap-3 px-5 pb-5 pt-3">
            <p className="text-[13px] text-faint">바꾸면 이 기기는 로그인이 유지되고, 다른 기기는 다시 로그인해야 합니다.</p>
            <PasswordChangeForm save={changePassword} onDone={() => setPasswordOpen(false)} onCancel={() => setPasswordOpen(false)} />
          </div>
        </Modal>
      )}</AnimatePresence>
    </div>
  )
}
