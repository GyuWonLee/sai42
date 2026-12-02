import { useRef, useState, type ReactNode } from 'react'
import { ArrowRight } from 'lucide-react'
import { useMotionValueEvent, useScroll, useSpring, useTransform, type MotionStyle, type MotionValue } from 'motion/react'
import * as m from 'motion/react-m'
import { Link } from '../../../shared/motion/NavigationMotion'
import { BrandWordmark } from '../../../shared/brand/Brand'
import LandingLogoStory from './LandingLogoStory'
import { Discovery, Decision, Conversation, Preparation, WorkspaceExtras } from './LandingWorkflow'
import { FEATURED_NOTICE } from './LandingProduct'

// Native page scroll is the timeline. The viewport is one continuous stage;
// no wheel interception, snapping, or synthetic scrolling is required.
const TRAVEL = 10.2
const SCENES = [
  { id: 'opening', start: 0, end: 2.1 },
  { id: 'discovery', start: 2.1, end: 3.55 },
  { id: 'review', start: 3.55, end: 5.75 },
  { id: 'conversation', start: 5.75, end: 7.05 },
  { id: 'preparation', start: 7.05, end: 8.35 },
  { id: 'team', start: 8.35, end: 9.55 },
  { id: 'closing', start: 9.55, end: TRAVEL + 1 },
] as const

const CHAPTERS = [
  { id: 'lp-top', label: '처음', at: 0 },
  { id: 'lp-company', label: '회사 정보', at: 1.45 },
  { id: 'lp-recommendations', label: '맞춤 공고', at: 2.35 },
  { id: 'lp-review', label: '근거 검토', at: 3.8 },
  { id: 'lp-conversation', label: '공고 대화', at: 6 },
  { id: 'lp-prepare', label: '참여 준비', at: 7.3 },
  { id: 'lp-together', label: '팀과 함께', at: 8.6 },
  { id: 'lp-start', label: '시작하기', at: 9.8 },
]

function JourneyScene({ progress, index, active, children }: { progress: MotionValue<number>; index: number; active: boolean; children: ReactNode }) {
  const { start, end, id } = SCENES[index]
  // A narrow, soft reveal hands one surface to the next without double-exposed
  // text or an empty beat. The logo is independent of this shared reveal edge.
  const maskImage = useTransform(progress, value => {
    const enter = index === 0 ? 1 : Math.min(1, Math.max(0, (value - start + .2) / .22))
    const leave = Math.min(1, Math.max(0, (value - end + .2) / .22))
    return `linear-gradient(90deg, transparent ${leave * 104 - 4}%, #000 ${leave * 104}%, #000 ${enter * 104 - 4}%, transparent ${enter * 104}%)`
  })
  const visibility = useTransform(progress, value => value < start - .2 || value >= end + .04 ? 'hidden' : 'visible')
  const copyOpacity = useTransform(progress, [start - .2, start - .02, end - .02, end + .04], [0, 1, 1, 0])
  const copyX = useTransform(progress, [start - .36, start + .08], ['-16px', '0px'])
  const surfaceOpacity = useTransform(progress, [start - .36, start + .1], [.85, 1])
  const surfaceScale = useTransform(progress, [start - .36, start + .16, end - .28, end + .08], [.95, 1, 1, .98])
  const surfaceX = useTransform(progress, [start - .36, start + .16, end - .28, end + .08], ['34px', '0px', '0px', '-20px'])
  const detailOpacity = useTransform(progress, [start - .3, start + .12], [.75, 1])
  const detailX = useTransform(progress, [start - .15, start + .22], ['22px', '0px'])
  const reveal = useTransform(progress, [start - .36, start + .14], [0, 1.7])
  const link = useTransform(progress, [start - .12, start + .22], [0, 1])
  const style = { maskImage, visibility, '--lj-copy-opacity': copyOpacity, '--lj-copy-x': copyX, '--lj-surface-opacity': surfaceOpacity, '--lj-surface-scale': surfaceScale, '--lj-surface-x': surfaceX, '--lj-detail-opacity': detailOpacity, '--lj-detail-x': detailX, '--lj-reveal': reveal, '--lj-link': link } as MotionStyle
  return <m.div className={`lj-scene lj-scene--${id}`} style={style} inert={!active} aria-hidden={!active} data-active={active}>
    <div className="lj-scene-body">{children}</div>
  </m.div>
}

export default function LandingJourney({ compact, onChapterChange }: { compact: boolean; onChapterChange: (id: string) => void }) {
  const ref = useRef<HTMLDivElement>(null)
  const [scene, setScene] = useState(0)
  const { scrollYProgress } = useScroll({ target: ref, offset: ['start start', 'end end'] })
  const smooth = useSpring(scrollYProgress, { stiffness: 280, damping: 42, mass: .45 })
  const position = useTransform(smooth, [0, 1], [0, TRAVEL])
  const opening = useTransform(position, [0, 1.6], [0, 1])
  const review = useTransform(position, [3.55, 5.43], [0, 1])
  const backgroundColor = useTransform(position, [0, 1.2, 2.1, 3.55, 5.75, 7.05, 8.35, 9.55], ['#ffffff', '#ffffff', '#f4fbff', '#ffffff', '#f5f9ff', '#f6fcfa', '#ffffff', '#edf9ff'])
  useMotionValueEvent(position, 'change', value => {
    const index = SCENES.findIndex(item => value < item.end - .16)
    setScene(index < 0 ? SCENES.length - 1 : index)
    let current = 'lp-top'
    for (const item of CHAPTERS) if (value >= item.at - .25) current = item.id
    onChapterChange(current)
  })
  return <div ref={ref} className="lj-runway lw-workflow" style={{ height: `${(TRAVEL + 1) * 100}svh` }}>
    {CHAPTERS.slice(1).map(item => <span className="lj-anchor" id={item.id} key={item.id} style={{ top: `${item.at * 100}svh` }} aria-hidden="true"/>)}
    <m.div className="lj-stage" style={{ backgroundColor }}>
      <JourneyScene progress={position} index={0} active={scene === 0}><LandingLogoStory compact={compact} progress={opening}/></JourneyScene>
      <JourneyScene progress={position} index={1} active={scene === 1}><Discovery staged/></JourneyScene>
      <JourneyScene progress={position} index={2} active={scene === 2}><Decision notice={FEATURED_NOTICE} progress={review}/></JourneyScene>
      <JourneyScene progress={position} index={3} active={scene === 3}><Conversation notice={FEATURED_NOTICE} staged/></JourneyScene>
      <JourneyScene progress={position} index={4} active={scene === 4}><Preparation notice={FEATURED_NOTICE} staged/></JourneyScene>
      <JourneyScene progress={position} index={5} active={scene === 5}><WorkspaceExtras/></JourneyScene>
      <JourneyScene progress={position} index={6} active={scene === 6}>
        <section className="lj-closing"><div className="lj-closing-brand"><BrandWordmark/></div><div className="lj-closing-copy"><span>공고와 우리 회사 사이</span><h2>수많은 공고 사이, <br/><em>우리 기업에 맞는 기회를 찾다.</em></h2><p>우리 회사가 검토할 공고와 그 이유.<br/>사이42에서 만나보세요.</p><Link className="ll-start" to="/login">사이42 시작하기 <ArrowRight size={20}/></Link><small>© {new Date().getFullYear()} 사이42 · <Link to="/privacy" state={{ returnToService: true }} className="privacy-link">개인정보처리방침</Link></small></div></section>
      </JourneyScene>
    </m.div>
  </div>
}
