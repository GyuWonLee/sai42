import { useEffect, useRef, useState, type ReactNode } from 'react'
import { syncHiddenNotices } from '../../features/notices/api/hiddenNoticeApi'
import { AnimatePresence } from 'motion/react'
import { Building, CircleHelp, ClipboardCheck, FileText, FolderOpen, House, LogOut, MoreHorizontal, Settings, UserRoundCheck, type LucideIcon } from 'lucide-react'
import { Navigate, Outlet, useLocation } from 'react-router'
import { Link, NavLink, useNavigate } from '../../shared/motion/NavigationMotion'
import { useStore } from '../store'
import { AssistantProvider } from '../../features/chat/components/Assistant'
import { BrandMark } from '../../shared/brand/Brand'
import { DocumentsProvider } from '../../features/documents/model/DocumentsProvider'
import { showToast, Toaster } from '../../shared/ui/Toast'
import { ApiError, getAccessToken, onSessionExpired, refreshAccessToken, setAccessToken } from '../../shared/api/httpClient'
import { SessionRetry } from '../../shared/ui/SessionRetry'
import { loadServerUser, logOut } from '../../features/auth/api/authApi'
import { VerifyPrompt } from '../../features/auth/components/VerificationPrompt'
import { useAccess } from '../../features/auth/components/CompanyAccess'
import { accessLabel, type Verification } from '../../features/auth/lib/verification'
import Modal from '../../shared/ui/Modal'
import './app-layout.css'
import { usePagedBodyScroll } from './usePagedBodyScroll'
import { usePendingJoinCount } from '../../features/settings/lib/usePendingJoinCount'
import '../../features/legal/styles/legal.css'
import { setNoticeAccessToken } from '../../features/notices/api/noticeRuntime'
import { ServerPreparationProvider, useServerPreparation } from '../../features/preparation/model/ServerPreparationProvider'
import '../../features/preparation/styles/server-preparation.css'

const NAV: [string, string, LucideIcon][] = [
  ['/home', '맞춤 공고', House],
  ['/notices', '전체 공고', FileText],
  ['/prepare', '참여 준비', ClipboardCheck],
  ['/documents', '자료함', FolderOpen],
  ['/company', '회사 정보', Building],
]
const MOBILE_PRIMARY = ['/home', '/prepare', '/documents']

/**
 * 확인 상태별 메뉴. 못 쓰는 화면도 메뉴에서 숨기지 않는다(들어가면 블러 위에 이유를 띄운다, Access.CompanyOnly).
 * 관리자 후보 · 승인 대기 · 연결 없음은 지금 할 일인 확인 요청 · 가입 요청을 메뉴에 둔다
 */
function menuFor(status: Verification) {
  if (status === 'verified') return { nav: NAV, primary: MOBILE_PRIMARY, home: '/home' }
  const request: [string, string, LucideIcon] = ['/verify', status === 'candidate' ? '확인 요청' : '가입 요청', UserRoundCheck]
  if (status === 'candidate') return { nav: [...NAV, request], primary: MOBILE_PRIMARY, home: '/home' }
  return { nav: [...NAV, request], primary: ['/notices', '/verify'], home: '/notices' }
}

/** 메뉴 아이콘. '준비'에는 준비 중인 공고 수를 붙인다 */
function NavIcon({ to, Icon }: { to: string; Icon: LucideIcon }) {
  const server = useServerPreparation()
  const count = to === '/prepare' ? server.preparations.filter(p => p.status === 'IN_PROGRESS').length : 0
  return (
    <span className="relative shrink-0">
      <Icon className="size-5" strokeWidth={1.8} />
      {count > 0 && (
        <span aria-label={`준비 중 ${count}건`} className="absolute -right-2.5 -top-2 grid h-4 min-w-4 place-items-center rounded-full bg-indigo px-1 text-[10px] font-bold leading-none text-white tabular-nums">
          {count}
        </span>
      )}
    </span>
  )
}

/** 메뉴는 작은 아이콘으로 두고, 마우스와 키보드 탐색 시 이름을 함께 보여 준다. */
function SideNavigation({ nav, home, children }: { nav: [string, string, LucideIcon][]; home: string; children: ReactNode }) {
  // 메뉴를 고르면(지금 화면이어도) 마우스가 막대 위에 있어도 접는다. 막대 밖으로 나갔다 오면 다시 펼친다(11-13)
  const [picked, setPicked] = useState(false)
  return (
    <aside className="app-rail" aria-label="서비스 탐색" data-picked={picked || undefined}
      onClick={(e) => { if ((e.target as Element).closest('a')) setPicked(true) }}
      onMouseLeave={() => setPicked(false)}>
      <Link to={home} className="app-rail-brand" aria-label="사이42 홈">
        <BrandMark className="app-rail-mark" />
        <span className="app-rail-label">사이42</span>
      </Link>
      <nav aria-label="주 메뉴" className="app-rail-nav">
        {nav.map(([to, text, Icon]) => (
          <NavLink key={to} to={to} aria-label={text} className={({ isActive }) => `app-rail-link${isActive ? ' is-active' : ''}`}>
            <NavIcon to={to} Icon={Icon} />
            <span className="app-rail-label" aria-hidden="true">{text}</span>
          </NavLink>
        ))}
      </nav>
      <div className="app-rail-footer">{children}</div>
    </aside>
  )
}

/** 계정 메뉴는 탐색 막대 옆에 열고, 바깥 클릭이나 Esc로 닫는다. */
function ProfileMenu({ name, company, role, joinRequests, onLogout }: { name: string; company: string; role: string; joinRequests: number; onLogout: () => void }) {
  const [open, setOpen] = useState(false)
  const root = useRef<HTMLDivElement>(null)
  const { pathname } = useLocation()
  useEffect(() => { setOpen(false) }, [pathname])
  useEffect(() => {
    if (!open) return
    const outside = (e: Event) => { if (!root.current?.contains(e.target as Node)) setOpen(false) }
    const escape = (e: KeyboardEvent) => {
      if (e.key !== 'Escape') return
      setOpen(false)
      root.current?.querySelector('button')?.focus()
    }
    document.addEventListener('pointerdown', outside)
    document.addEventListener('keydown', escape)
    return () => { document.removeEventListener('pointerdown', outside); document.removeEventListener('keydown', escape) }
  }, [open])
  return (
    <div ref={root} className="app-profile">
      <button type="button" aria-expanded={open} aria-haspopup="menu" aria-label={`${name} 메뉴${joinRequests ? `, 합류 요청 ${joinRequests}건` : ''}`} onClick={() => setOpen((v) => !v)} className="app-profile-button"><span className="app-profile-avatar">{name.slice(0, 1)}{joinRequests > 0 && <span className="app-alert-dot" aria-hidden />}</span><span className="app-profile-name">{name}</span></button>
      {open && (
        <div role="menu" className="app-profile-menu">
          <div className="app-profile-head"><b>{name}</b><span>{company} · {role}</span></div>
          {/* 지금 있는 화면을 누르면 주소가 그대로라 위 pathname 효과로는 안 닫힌다(11-13): 누르면 바로 닫는다 */}
          <Link role="menuitem" to="/guide" onClick={() => setOpen(false)} className="app-profile-item"><CircleHelp className="size-4" />사용 안내</Link>
          {/* 관리자에게 온 합류 요청(11-13): 설정 줄에 점, 누르면 설정 > 팀원으로 바로 */}
          <Link role="menuitem" to={joinRequests ? '/settings?tab=team' : '/settings'} aria-label={joinRequests ? `설정, 합류 요청 ${joinRequests}건` : undefined} onClick={() => setOpen(false)} className="app-profile-item"><Settings className="size-4" />설정{joinRequests > 0 && <span className="app-alert-dot is-inline" aria-hidden />}</Link>
          <button role="menuitem" type="button" onClick={onLogout} className="app-profile-item is-quiet"><LogOut className="size-4" />로그아웃</button>
        </div>
      )}
    </div>
  )
}

/**
 * 서버 계정의 화면 상태를 서버에 다시 맞춘다(내 정보 · 회사 이름 · 관심 분야). 새로고침 · 가입 요청 처리 뒤 · 승인됐는지 다시 볼 때 쓴다.
 * 관리자가 승인해도 서버가 알려 주지 않아서, 승인 대기 화면은 이걸로 다시 확인한다
 */
export function useReloadServerUser() {
  const { user, login, loadFields, loadHidden } = useStore()
  return async () => {
    const loaded = await loadServerUser(user)
    login(loaded.profile)
    loadFields(loaded.interests?.fields ?? [], loaded.interests?.meta ?? null)
    void syncHiddenNotices(loadHidden)
    return loaded
  }
}

export function AppLayout() {
  const { user, logout } = useStore()
  const reload = useReloadServerUser()
  const navigate = useNavigate()
  const { status } = useAccess()
  const { pathname } = useLocation()
  const [menuOpen, setMenuOpen] = useState(false)
  const joinRequests = usePendingJoinCount()
  // 합류 요청이 있으면 '설정'은 팀원 탭으로 바로 연다(11-13)
  const settingsTo = joinRequests ? '/settings?tab=team' : '/settings'
  // 서버 계정: 새로고침하면 메모리의 access 토큰이 없어서 refresh 쿠키로 다시 받고, 내 정보로 확인 상태를 맞춘 뒤 화면을 그린다
  const [sessionReady, setSessionReady] = useState(() => !user?.server || !!getAccessToken())
  const serverUser = !!user?.server
  // refresh가 503 · 연결 끊김으로 실패하면 로그아웃하지 않고 '다시 시도'를 보인다(11-13). 401일 때만 만료로 본다
  const [connectFailed, setConnectFailed] = useState(false)
  const expire = () => { setAccessToken(null); logout(); navigate('/login', { replace: true, state: { notice: 'expired' } }) }
  const resume = () => {
    setConnectFailed(false)
    refreshAccessToken()
      .then(async token => {
        if (!token) return expire()
        await reload()
        setSessionReady(true)
      })
      .catch(error => (error instanceof ApiError && error.status === 401 ? expire() : setConnectFailed(true)))
  }
  useEffect(() => {
    if (!serverUser) return
    onSessionExpired(expire)
    if (!sessionReady) resume()
    return () => onSessionExpired(null)
  }, [serverUser]) // eslint-disable-line react-hooks/exhaustive-deps
  if (!user) return <Navigate to="/login" replace />
  if (connectFailed) return <SessionRetry onRetry={resume} />
  if (!sessionReady) return null
  const { nav, primary, home } = menuFor(status)
  // 서버 계정은 refresh 쿠키부터 지운다. 서버가 지우지 못하면(503 등) 쿠키가 남아 있으니 로그아웃하지 않고 다시 하게 한다
  const signOut = async () => {
    if (user.server) {
      try { await logOut() } catch (error) {
        if (!(error instanceof ApiError) || error.status !== 401) return showToast('로그아웃하지 못했습니다. 잠시 뒤 다시 시도해 주십시오.')
      }
    }
    setNoticeAccessToken(null); logout(); navigate('/login', { replace: true, viewTransition: false })
  }

  return (
    <ServerPreparationProvider key={`${user.id}:${user.companyId ?? ''}:${status}`}><div className="workspace-shell min-h-svh">
      <SideNavigation nav={nav} home={home}>
        <ProfileMenu name={user.name} company={user.company} role={accessLabel(status, user.role)} joinRequests={joinRequests} onLogout={signOut} />
      </SideNavigation>
      {/* 휴대폰: 아래 탭 막대 */}
      <nav aria-label="주 메뉴" style={{ gridTemplateColumns: `repeat(${primary.length + 1}, minmax(0, 1fr))` }} className="mobile-navigation fixed inset-x-0 bottom-0 z-30 grid h-16 border-t border-line bg-white/95 backdrop-blur-xl sm:hidden">
        {nav.filter(([to]) => primary.includes(to)).map(([to, text, Icon]) => (
          <NavLink key={to} to={to} className={({ isActive }) => `relative flex flex-col items-center justify-center gap-1 text-[11px] ${isActive ? 'font-semibold text-indigo' : 'text-faint'}`}>
            {({ isActive }) => <>{isActive && <span className="mobile-nav-indicator" aria-hidden />}
            <NavIcon to={to} Icon={Icon} />
            <span className="relative">{text}</span></>}
          </NavLink>
        ))}
        <button type="button" aria-expanded={menuOpen} aria-haspopup="dialog" onClick={() => setMenuOpen(true)} aria-label={joinRequests ? `더보기, 합류 요청 ${joinRequests}건` : undefined} className={`flex flex-col items-center justify-center gap-1 text-[11px] ${primary.includes(pathname) ? 'text-faint' : 'font-semibold text-indigo'}`}><span className="relative"><MoreHorizontal className="size-5" />{joinRequests > 0 && <span className="app-alert-dot" aria-hidden />}</span><span>더보기</span></button>
      </nav>
      <AnimatePresence>{menuOpen && <Modal title="전체 메뉴" onClose={() => setMenuOpen(false)}><nav aria-label="더보기 메뉴" className="grid gap-1 p-4">{[...nav.filter(([to]) => !primary.includes(to)), ['/guide', '사용 안내', CircleHelp] as [string, string, LucideIcon], [settingsTo, '설정', Settings] as [string, string, LucideIcon]].map(([to, text, Icon]) => <Link key={to} to={to} onClick={() => setMenuOpen(false)} aria-label={to === settingsTo && joinRequests ? `설정, 합류 요청 ${joinRequests}건` : undefined} className={`flex min-h-12 items-center gap-3 rounded-xl px-4 text-[15px] font-medium ${pathname.startsWith(to.split('?')[0]) ? 'bg-indigo-soft text-ink' : 'hover:bg-mist'}`}><Icon className="size-5" />{text}{to === settingsTo && joinRequests > 0 && <span className="app-alert-dot is-inline" aria-hidden />}</Link>)}<button type="button" onClick={() => { setMenuOpen(false); signOut() }} className="mt-2 flex min-h-12 items-center gap-3 border-t border-line px-4 text-left text-sm text-muted"><LogOut className="size-5" />로그아웃</button></nav></Modal>}</AnimatePresence>

      <DocumentsProvider key={`${user.bizNo}:${user.id}`}>
      <AssistantProvider>
        <Body />
      </AssistantProvider>
      </DocumentsProvider>
      <Toaster />
      <VerifyPrompt />
    </div></ServerPreparationProvider>
  )
}

/**
 * 상단 헤더 없이 본문에서 바로 시작한다.
 * 하단 미니 입력창에서 전송하면 우측 대화 패널에 맞춰 본문 폭을 줄인다.
 */
function Body() {
  const { pathname } = useLocation()
  const main = usePagedBodyScroll(pathname)
  return (
    <div className="workspace-body flex min-h-svh min-w-0 flex-col pb-16 sm:pb-0">
      <main ref={main} className="route-content min-w-0 flex-1">
        <Outlet />
      </main>
      <div id="workspace-assistant-anchor" />
    </div>
  )
}
