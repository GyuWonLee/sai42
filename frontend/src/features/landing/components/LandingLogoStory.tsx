import { useRef, useState } from 'react'
import { ArrowDown, ArrowRight } from 'lucide-react'
import { useMotionValueEvent, useReducedMotion, useScroll, useTransform, type MotionStyle, type MotionValue } from 'motion/react'
import * as m from 'motion/react-m'
import { CompanyPreview } from './LandingProduct'
import { Link } from '../../../shared/motion/NavigationMotion'

const LOGO = `${import.meta.env.BASE_URL}brand/sai42-door-soft-balanced.png`
const OFFICE = `${import.meta.env.BASE_URL}landing/service/office-hero.webp`
const DOOR = `${import.meta.env.BASE_URL}landing/native/opportunity-door.png`

/** The real wordmark is split with CSS masks; no screenshot of the product.
 * Its doorway expands into the live company-information scene on scroll. */
export default function LandingLogoStory({ compact, progress }: { compact: boolean; progress?: MotionValue<number> }) {
  const ref = useRef<HTMLElement>(null)
  const reduced = useReducedMotion()
  const { scrollYProgress } = useScroll({ target: ref, offset: ['start start', 'end end'] })
  const p = progress ?? scrollYProgress
  const [entered, setEntered] = useState(() => p.get() > .72)
  const [opening, setOpening] = useState(() => p.get() < .27)
  useMotionValueEvent(p, 'change', value => setEntered(value > .72))
  useMotionValueEvent(p, 'change', value => setOpening(value < .27))
  const photoOpacity = useTransform(p, [.14, .46], [1, 0])
  const photoScale = useTransform(p, [0, .46], [1, 1.08])
  const leftX = useTransform(p, [.05, .34], ['0%', '-24%'])
  const rightX = useTransform(p, [.05, .34], ['0%', '24%'])
  const letterOpacity = useTransform(p, [.08, .27], [1, 0])
  const logoScale = useTransform(p, [0, .32], [1, 1.1])
  const doorScale = useTransform(p, [.06, .34], [1, compact ? 4 : 5.5])
  const doorOpacity = useTransform(p, [.16, .32], [1, 0])
  // The same doorway motif continues as a real glass asset, including its light.
  // It hands off to the product before fading, avoiding an empty white interval.
  const portalOpacity = useTransform(p, [.15, .29, .43, .64], [0, .95, .8, 0])
  const portalScale = useTransform(p, [.15, .64], [.55, 2.1])
  const companyOpacity = useTransform(p, [.44, .66], [0, 1])
  const copyX = useTransform(p, [.44, .7], [-24, 0])
  const cardX = useTransform(p, [.46, .72], [34, 0])
  const cardScale = useTransform(p, [.46, .72], [.93, 1])
  const cardRotate = useTransform(p, [.46, .72], [2.5, 0])
  const featureLine = useTransform(p, [.69, .85], [0, 1])
  const companyReveal = useTransform(p, [.46, .84], [0, 1.7])
  const company = <><div className="ll-company-copy"><span><b className="ll-step-no">01</b>회사 정보 연결</span><h2>우리 회사의 경험이,<br/><em>다음 공고의 근거로.</em></h2><p>사업자번호로 회사 정보를 확인하고,<br/>수행 실적과 보유 자료를 한곳에 모읍니다.</p><div className="ll-biz-number"><span>사업자등록번호</span><strong>123–45–67890</strong><ArrowRight size={18}/></div><small>화면과 기업 정보는 서비스 이해를 위한 예시입니다.</small></div><div className="ll-company-ui"><CompanyPreview/></div></>
  if (reduced) return <section className="ll-story is-reduced"><div className="ll-static-hero"><img src={OFFICE} alt="밝은 사무실에서 공고를 검토하는 기업 담당자"/><div className="ll-photo-shade"/><span className="ll-static-logo" role="img" aria-label="사이42"><img src={LOGO} alt="" className="ll-logo-left"/><img src={LOGO} alt="" className="ll-logo-right"/><img src={LOGO} alt="" className="ll-logo-door"/></span><h1>수많은 공고 사이, 우리 기업에 맞는 기회를 찾다.</h1><Link className="ll-start" to="/login">우리 회사 공고 찾기 <ArrowRight size={20}/></Link><a href="#lp-company">서비스 알아보기 <ArrowDown size={17}/></a></div><div id="lp-company" className="ll-static-company">{company}</div></section>
  return <section ref={ref} className={`ll-story${progress ? ' is-embedded' : ''}`} data-opening={opening}>
    {!progress && <span id="lp-company" className="ll-company-anchor" aria-hidden="true"/>}
    <div className="ll-pin">
      <div className="ll-backdrop"/>
      <m.div className="ll-photo" style={{ opacity: photoOpacity, scale: photoScale }}><img src={OFFICE} width="1642" height="958" fetchPriority="high" alt="밝은 사무실에서 공고를 검토하는 기업 담당자"/><div className="ll-photo-shade"/></m.div>
      <m.div className="ll-wordmark" style={{ scale: logoScale }} role="img" aria-label="사이42"><m.img src={LOGO} alt="" className="ll-logo-left" style={{ x: leftX, opacity: letterOpacity }}/><m.img src={LOGO} alt="" className="ll-logo-right" style={{ x: rightX, opacity: letterOpacity }}/><m.img src={LOGO} alt="" className="ll-logo-door" style={{ scale: doorScale, opacity: doorOpacity }}/></m.div>
      <m.div className="ll-portal" aria-hidden="true" style={{ opacity: portalOpacity, scale: portalScale }}><img src={DOOR} width="1024" height="1536" alt=""/></m.div>
      <m.div className="ll-tagline" style={{ opacity: letterOpacity }} inert={!opening}><h1>수많은 공고 사이, 우리 기업에 맞는 기회를 찾다.</h1><Link className="ll-start" to="/login">우리 회사 공고 찾기 <ArrowRight size={20}/></Link></m.div>
      <m.a className="ll-scroll-cue" href="#lp-company" style={{ opacity: letterOpacity }} inert={!opening} aria-label="로고를 지나 서비스 소개로 이동"><span>사이42 알아보기</span><ArrowDown size={17}/></m.a>
      <m.div className="ll-company-scene" style={{ opacity: companyOpacity, '--lj-reveal': companyReveal } as MotionStyle} inert={!entered}>
        <m.div className="ll-company-copy" style={{ x: copyX }}><span><b className="ll-step-no">01</b>회사 정보 연결</span><h2>우리 회사의 경험이,<br/><em>다음 공고의 근거로.</em></h2><p>사업자번호로 회사 정보를 확인하고,<br/>수행 실적과 보유 자료를 한곳에 모읍니다.</p><div className="ll-biz-number"><span>사업자등록번호</span><strong>123–45–67890</strong><ArrowRight size={18}/></div><small>화면과 기업 정보는 서비스 이해를 위한 예시입니다.</small></m.div>
        <m.div className="ll-company-ui" style={{ x: cardX, scale: cardScale, rotate: cardRotate }}><CompanyPreview/></m.div>
        <m.div className="ll-collected-sources" style={{ opacity: featureLine }}><span>공공 정보</span><i/>나라장터<i/>금융위원회<i/>국세청<i/>NTIS<i/>KIPRIS</m.div>
      </m.div>
    </div>
  </section>
}
