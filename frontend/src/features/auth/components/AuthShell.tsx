import type { ReactNode } from 'react'
import { Link } from '../../../shared/motion/NavigationMotion'
import { ArrowUpRight } from 'lucide-react'
import { Link as RouterLink } from 'react-router'
import '../../legal/styles/legal.css'
import { BrandWordmark } from '../../../shared/brand/Brand'
import '../styles/auth-theme.css'

/** Login and signup share the landing wordmark, doorway and light palette. */
export function AuthShell({ aside, children, className = '' }: { aside: ReactNode; children: ReactNode; className?: string }) {
  return (
    <div className={`route-content auth-shell min-h-svh ${className}`}>
      <header className="auth-header">
        <Link to="/" className="auth-brand" aria-label="사이42 서비스 소개"><BrandWordmark /></Link>
        <Link to="/" className="auth-home-link">서비스 소개 <ArrowUpRight size={15} /></Link>
      </header>
      <main className="auth-main">
        <aside className="auth-aside"><div className="auth-story">{aside}</div></aside>
        <div className="auth-form">{children}</div>
      </main>
      {/* 처리방침은 새 탭으로 연다: 가입 중에 열어도 입력한 내용이 그대로 남게 */}
      <footer className="auth-footer">공고와 우리 회사 사이, 사이42<RouterLink to="/privacy" target="_blank" rel="noopener" className="privacy-link">개인정보처리방침</RouterLink></footer>
    </div>
  )
}
