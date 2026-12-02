import { useEffect } from 'react'
import { Navigate, useLocation, useParams } from 'react-router'
import { Link, useNavigate } from '../../../shared/motion/NavigationMotion'
import { BrandWordmark } from '../../../shared/brand/Brand'
import { useStore } from '../../../app/store'
import LegalMarkdown from '../components/LegalMarkdown'
import { CURRENT_PRIVACY, PRIVACY_VERSIONS } from '../lib/privacyVersions'
import '../styles/legal.css'

/**
 * 개인정보 처리방침 공개 페이지. 로그인 없이 누구나 본다(/privacy).
 * 옛 버전은 /privacy/2026-11-11처럼 시행일 주소로 보고, 버전이 둘 이상이면 맨 아래에 '이전 처리방침' 목록을 보인다
 */
export default function PrivacyPage() {
  const { effective } = useParams()
  const { state } = useLocation()
  const navigate = useNavigate()
  const { user } = useStore()
  const version = effective ? PRIVACY_VERSIONS.find(v => v.effective === effective) : CURRENT_PRIVACY
  useEffect(() => {
    const before = document.title
    document.title = '개인정보 처리방침 · 사이42'
    return () => { document.title = before }
  }, [])
  if (!version) return <Navigate to="/privacy" replace />
  const past = PRIVACY_VERSIONS.filter(v => v.effective !== CURRENT_PRIVACY.effective)
  const isPast = version.effective !== CURRENT_PRIVACY.effective

  return (
    <div className="route-content legal-page">
      <header className="legal-header">
        <Link to="/" className="legal-brand" aria-label="사이42 서비스 소개"><BrandWordmark /></Link>
        {state?.returnToService
          ? <button type="button" className="legal-back" onClick={() => navigate(-1)}>이전 화면으로 돌아가기</button>
          : <Link to={user ? '/home' : '/login'} className="legal-back">{user ? '사이42로 돌아가기' : '로그인'}</Link>}
      </header>
      <main className="legal-main">
        {isPast && <p role="note" className="legal-past-note">지난 처리방침입니다. <Link to="/privacy" replace={!!state?.returnToService} state={state}>지금 적용 중인 처리방침 보기</Link></p>}
        <LegalMarkdown text={version.content} />
        {past.length > 0 && (
          <nav aria-label="이전 처리방침" className="legal-versions">
            <h2>이전 처리방침</h2>
            <ul>{past.map(v => <li key={v.effective}><Link to={`/privacy/${v.effective}`} replace={!!state?.returnToService} state={state}>이전 처리방침({v.effective} 시행)</Link></li>)}</ul>
          </nav>
        )}
      </main>
    </div>
  )
}
