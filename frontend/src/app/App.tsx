import { lazy, Suspense, useEffect, type ComponentType } from 'react'
import { createBrowserRouter, createHashRouter, Navigate, Outlet, RouterProvider, ScrollRestoration, useLocation } from 'react-router'
import { AppLayout } from './layout/AppLayout'
import { CompanyOnly } from '../features/auth/components/CompanyAccess'
import Login from '../features/auth/pages/LoginPage'
import { rememberPath } from '../shared/lib/navigation'
import { StoreProvider } from './store'
import DevBar from './dev/DevBar'
import { DEMO_MODE } from '../shared/api/httpClient'

/** 시연 모드 표시: 지금 화면이 가짜 데이터라는 것을 늘 알린다(서버 모드와 헷갈리지 않게, 11-06). 화면 아래 왼쪽 구석, 눌리지 않는다 */
function DemoBadge() {
  return <div aria-label="시연 데이터로 보는 중" className="demo-mode-badge pointer-events-none fixed bottom-3 left-3 z-30 rounded-[6px] border border-line bg-white px-2 py-1 text-[12px] font-semibold text-muted">시연 데이터</div>
}
import { MotionProvider, useRouteMotion } from '../shared/motion/NavigationMotion'
import './styles/motion.css'
import './styles/design-system.css'
import './styles/workspace-theme.css'

const Landing = lazy(() => import('../features/landing/pages/LandingPage'))

function Root() {
  const { pathname, search } = useLocation()
  useRouteMotion()
  // 화면을 그린 뒤에 지금 주소를 적어 둔다. 다음 화면은 처음 그릴 때 이 값을 '직전 화면'으로 읽는다
  useEffect(() => {
    rememberPath(pathname + search)
  }, [pathname, search])
  // 스크롤 위치를 기억하는 단위. 홈은 탭 · 안 읽음(?filter, ?unread)을 바꿔도 같은 화면이라 위치를 그대로 두고, 공고를 연 2단 화면(?notice)만 따로 기억한다
  const scrollKey = (location: { pathname: string; search: string; key: string }) => {
    if (location.pathname === '/home') return new URLSearchParams(location.search).has('notice') ? '/home?notice' : '/home'
    return location.pathname === '/notices' ? `${location.pathname}${location.search}` : location.key
  }
  return <><Outlet /><ScrollRestoration getKey={scrollKey} />{import.meta.env.DEV && DEMO_MODE && <DevBar />}{DEMO_MODE && <DemoBadge />}</>
}

// 평소에는 /home 같은 보통 주소를 쓴다.
// 공유용 빌드(npm run build:share)만 해시 주소(#/home)를 쓴다: HTML 한 파일을 더블클릭으로 열면 서버가 없어서 보통 주소로는 화면 이동이 안 된다
const createRouter = import.meta.env.MODE === 'share' ? createHashRouter : createBrowserRouter
// 첫 화면(소개 · 로그인)과 공통 틀만 바로 받고, 나머지 화면은 처음 들어갈 때 받는다(첫 로딩을 가볍게)
const page = (load: () => Promise<{ default: ComponentType }>) => async () => ({ Component: (await load()).default })
const router = createRouter([
  {
    element: <Root />,
    children: [
      {
        path: '/',
        element: <Suspense fallback={<div role="status" className="grid min-h-svh place-items-center bg-white text-sm text-muted">서비스 소개를 불러오고 있어요</div>}><Landing /></Suspense>,
      },
      { path: '/login', element: <Login /> },
      { path: '/signup', lazy: page(() => import('../features/auth/pages/SignupPage')) },
      { path: '/password-reset', lazy: page(() => import('../features/auth/pages/PasswordResetPage')) },
      // 개인정보 처리방침(공개 문서): 로그인 없이 본다. 옛 버전은 /privacy/{시행일}
      { path: '/privacy', lazy: page(() => import('../features/legal/pages/PrivacyPage')) },
      { path: '/privacy/:effective', lazy: page(() => import('../features/legal/pages/PrivacyPage')) },
      // 운영자 화면: 회사용 메뉴(AppLayout) 밖의 사이42 운영 쪽 화면. 소속 확인 · 이의제기 · 기록
      { path: '/admin', lazy: page(() => import('../features/admin/pages/AdminPage')) },
      // 운영자 왼쪽 메뉴: 소속 확인(/admin) · 이의제기 · 가입 회사를 주소로 나눈다
      { path: '/admin/claims', lazy: page(() => import('../features/admin/pages/AdminPage')) },
      { path: '/admin/companies', lazy: page(() => import('../features/admin/pages/AdminPage')) },
      { path: '/admin/reanalysis', lazy: page(() => import('../features/admin/pages/AdminPage')) },
      { path: '/admin/structuring', lazy: page(() => import('../features/admin/pages/AdminPage')) },
      {
        element: <AppLayout />,
        children: [
          { path: '/notices', lazy: page(() => import('../features/notices/pages/NoticeListPage')) },
          { path: '/notices/:id', lazy: page(() => import('../features/notices/pages/NoticeDetailPage')) },
          // 11-12: 사전규격 · 발주계획 상세(전체 공고의 탭 · 공고 상세 원문·첨부 탭에서 연결)
          { path: '/notices/pre-specs/:id', lazy: async () => { const { default: Detail } = await import('../features/notices/pages/PreNoticeDetailPage'); return { Component: () => <Detail kind="pre-spec" /> } } },
          { path: '/notices/order-plans/:id', lazy: async () => { const { default: Detail } = await import('../features/notices/pages/PreNoticeDetailPage'); return { Component: () => <Detail kind="order-plan" /> } } },
          { path: '/settings', lazy: page(() => import('../features/settings/pages/SettingsPage')) },
          // 사용 안내: 화면만 봐서는 알기 어려운 기능과 쓰는 순서
          { path: '/guide', lazy: page(() => import('../features/help/pages/GuidePage')) },
          // 회사 데이터 · 추천 · 준비 화면: 승인 대기는 열 수 없어 가입 요청 화면으로 보낸다(API 4.1 규칙 5)
          {
            element: <CompanyOnly />,
            children: [
              { path: '/home', lazy: page(() => import('../features/home/pages/HomePage')) },
              { path: '/search', lazy: page(() => import('../features/chat/pages/ChatRedirectPage')) },
              { path: '/prepare', lazy: page(() => import('../features/preparation/pages/PreparationPage')) },
              { path: '/company', lazy: page(() => import('../features/company/pages/CompanyPage')) },
              { path: '/documents', lazy: page(() => import('../features/documents/pages/DocumentsPage')) },
            ],
          },
          // 확인 요청(관리자 후보: 서류 제출 · 운영자 확인) · 가입 요청(승인 대기: 요청 확인 · 취소 · 이의제기)
          { path: '/verify', lazy: page(() => import('../features/auth/pages/VerificationPage')) },
        ],
      },
      { path: '*', element: <Navigate to="/" replace /> },
    ],
  },
])

export default function App() {
  return (
    <MotionProvider><StoreProvider>
      <RouterProvider router={router} />
    </StoreProvider></MotionProvider>
  )
}
