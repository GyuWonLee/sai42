import { useEffect, useState } from 'react'
import { ArrowRight } from 'lucide-react'
import { useReducedMotion } from 'motion/react'
import * as m from 'motion/react-m'
import { Link } from '../../../shared/motion/NavigationMotion'
import { BrandWordmark } from '../../../shared/brand/Brand'
import LandingLogoStory from '../components/LandingLogoStory'
import LandingWorkflow from '../components/LandingWorkflow'
import LandingJourney from '../components/LandingJourney'
import '../../notices/styles/notice-detail.css'
import '../styles/landing-experience.css'
import '../styles/landing-scroll.css'
import '../styles/landing-logo-story.css'
import '../styles/landing-workflow.css'
import '../styles/landing-journey.css'
import '../../home/styles/home-featured.css'
import '../styles/landing-service.css'
import '../../legal/styles/legal.css'

const NAV = [
  { id: 'lp-top', label: '사이42' },
  { id: 'lp-company', label: '회사 정보' },
  { id: 'lp-recommendations', label: '맞춤 공고' },
  { id: 'lp-review', label: '근거 검토' },
  { id: 'lp-conversation', label: '공고 대화' },
  { id: 'lp-prepare', label: '참여 준비' },
]

function useCompact() {
  const [compact, setCompact] = useState(() => window.matchMedia('(max-width: 800px), (max-height: 600px)').matches)
  useEffect(() => {
    const media = window.matchMedia('(max-width: 800px), (max-height: 600px)')
    const update = () => setCompact(media.matches)
    media.addEventListener('change', update)
    return () => media.removeEventListener('change', update)
  }, [])
  return compact
}

export default function LandingScroll() {
  const compact = useCompact()
  const reduced = useReducedMotion()
  const [active, setActive] = useState('lp-top')
  useEffect(() => {
    if (!reduced) return
    const read = () => {
      const position = window.scrollY + window.innerHeight * .35
      let current = 'lp-top'
      for (const item of NAV) {
        const element = document.getElementById(item.id)
        if (element && element.getBoundingClientRect().top + window.scrollY <= position) current = item.id
      }
      setActive(current)
    }
    read()
    window.addEventListener('scroll', read, { passive: true })
    return () => window.removeEventListener('scroll', read)
  }, [compact, reduced])
  return <div id="lp-top" className={`lp-landing ls-landing ls-film${!reduced ? ' ls-immersive' : ''}`} data-motion={reduced ? 'off' : 'on'} data-chapter={active}>
    <a className="lp-skip" href="#lp-main">본문으로 이동</a>
    {reduced && <nav className="ls-section-nav" aria-label="콘텐츠 탐색">{NAV.map(item => <a key={item.id} href={`#${item.id}`} aria-label={item.label} aria-current={active === item.id ? 'location' : undefined}><span className="ls-nav-tick"/><span className="ls-nav-label">{item.label}</span></a>)}</nav>}
    <main id="lp-main">{!reduced ? <LandingJourney compact={compact} onChapterChange={setActive}/> : <><LandingLogoStory compact={compact}/><LandingWorkflow/>
      <section className="ls-closing"><div className="ls-closing-light"/><m.div className="ls-closing-copy" initial={{ opacity: reduced ? 1 : 0, y: reduced ? 0 : 40 }} whileInView={{ opacity: 1, y: 0 }} viewport={{ once: true }} transition={{ duration: reduced ? 0 : .8 }}><div className="ls-closing-brand"><BrandWordmark/></div><span className="ls-overline">공고와 우리 회사 사이</span><h2>수많은 공고 사이, <br/>우리 기업에 맞는 기회를 찾다.</h2><p className="ls-closing-description">찾고, 이해하고, 판단하고, 준비하는 일.<br/>사이42에서 이어가세요.</p><Link to="/login" className="ls-start">우리 회사 공고 찾기<span><ArrowRight size={22}/></span></Link></m.div></section>
    </>}</main>
    {reduced && <footer className="ls-footer ls-container"><a href="#lp-top">처음으로</a><span>공고의 조건과 우리 회사의 경험을 연결합니다.</span><Link to="/privacy" state={{ returnToService: true }} className="privacy-link">개인정보처리방침</Link><Link to="/login">로그인</Link><small>© {new Date().getFullYear()} 사이42</small></footer>}
  </div>
}
