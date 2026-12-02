import { useState, type ReactNode } from 'react'
import { useMotionValue, useMotionValueEvent, useReducedMotion, type MotionValue } from 'motion/react'
import * as m from 'motion/react-m'
import { FileText, History, MessageCircle, ShieldCheck } from 'lucide-react'
import AgencyIdentity from '../../../shared/brand/AgencyIdentity'
import { BrandMark } from '../../../shared/brand/Brand'
import { EvidencePreview, FEATURED_NOTICE } from './LandingProduct'
import { NoticeFacts } from '../../notices/components/NoticeSummary'
import { contractsById } from '../../company/data/company'
import type { Notice } from '../../notices/data/notices'
import { Discovery, Preparation, WorkspaceExtras, ReviewFilesPreview, ReviewMemosPreview, ChatContextPreview } from './LandingServiceScreens'
export { Discovery, Preparation, WorkspaceExtras } from './LandingServiceScreens'

const EASE = [.22, 1, .36, 1] as const
const COMPANY_FIELDS = ['기본 정보', '수행 실적', '조달 자격', '인력', '재무', '특허']

function Reveal({ children, className = '', delay = 0 }: { children: ReactNode; className?: string; delay?: number }) {
  const reduced = useReducedMotion()
  return <m.div className={className} initial={{ opacity: reduced ? 1 : 0, y: reduced ? 0 : 45 }} whileInView={{ opacity: 1, y: 0 }} viewport={{ once: true, amount: .15 }} transition={{ duration: reduced ? 0 : .85, delay, ease: EASE }}>{children}</m.div>
}

const REVIEW_STEPS = [
  { Panel: ReviewSummary, title: '공고 요약', headline: '긴 공고도,\n판단에 필요한 것부터.', copy: '사업 목적과 과업, 예산과 마감을 먼저 확인합니다.' },
  { Panel: QualificationPreview, title: '참가 조건', headline: '우리 경험과 연결되는,\n분명한 근거.', copy: '참여 자격과 유사한 과업을 각각 확인합니다.' },
  { Panel: ReviewFilesPreview, title: '원문·일정', headline: '확인하고 싶을 때,\n원문까지 바로.', copy: '요약에서 원문과 일정으로 이어집니다.' },
  { Panel: ReviewMemosPreview, title: '팀 메모', headline: '우리 팀의 검토도,\n공고 옆에 함께.', copy: '검토한 내용을 공고별로 남깁니다.' },
]

function ReviewSummary({ notice }: { notice: Notice }) {
  return <div className="lw-review-summary">
    <div className="lw-review-overview"><AgencyIdentity name={notice.agency} size="compact"/><h3>{notice.title}</h3><NoticeFacts notice={notice}/></div>
    <div className="lw-summary-columns">
      <div><span className="lw-field-label">사업 목적</span><h4>{notice.outline.purpose}</h4><p>{notice.summary}</p></div>
      <div><span className="lw-field-label">주요 과업</span><ol>{notice.outline.scope.slice(0, 3).map((task, index) =>
        <li key={task}><span>0{index + 1}</span><p>{task}</p></li>
      )}</ol></div>
    </div>
  </div>
}

function QualificationPreview({ notice }: { notice: Notice }) {
  const quals = notice.quals.filter(qual => qual.state !== '해당 없음')
  const met = quals.filter(qual => qual.state === '충족').length
  return <div className="lws-review-conditions">
    <div className="lws-qualification-summary"><div><ShieldCheck size={18}/><span>참여 자격</span><strong>{met}/{quals.length} 충족</strong></div></div>
    <EvidencePreview notice={notice}/>
  </div>
}

export function Decision({ notice, progress }: { notice: Notice; progress?: MotionValue<number> }) {
  const still = useMotionValue(0)
  const [step, setStep] = useState(0)
  useMotionValueEvent(progress ?? still, 'change', value => {
    setStep(Math.max(0, Math.min(REVIEW_STEPS.length - 1, Math.floor(value * REVIEW_STEPS.length))))
  })
  const { Panel, headline, copy, title } = REVIEW_STEPS[step]
  return <section id={progress ? undefined : 'lp-review'} className="lw-decision is-static">
    <div className="lw-decision-pin lw-container">
      <div className="lw-decision-heading"><span className="lw-kicker"><b>03</b>공고 상세</span><h2>{headline}</h2></div>
      <div className="lw-decision-window lws-product-window">
        <header className="lws-product-bar"><AgencyIdentity name={notice.agency} size="compact"/><strong>{notice.title}</strong><small>예시</small></header>
        {progress ? <>
          <ol className="lw-decision-tabs">{REVIEW_STEPS.map((item, index) =>
            <li key={item.title} aria-current={index === step ? 'step' : undefined}>{item.title}</li>
          )}</ol>
          <section className="lw-decision-panel" aria-label={title}><Panel notice={notice}/></section>
        </> : REVIEW_STEPS.map(({ title, Panel }) =>
          <section className="lw-decision-panel lw-review-section" key={title}><h3>{title}</h3><Panel notice={notice}/></section>
        )}
      </div>
      {progress && <p className="lw-decision-description">{copy}</p>}
    </div>
  </section>
}

export function Conversation({ notice, staged = false }: { notice: Notice; staged?: boolean }) {
  const records = contractsById(notice.recordIds)
  return <section id={staged ? undefined : 'lp-conversation'} className="lw-conversation lw-section"><div className="lw-container lw-conversation-layout">
    <Reveal className="lw-conversation-copy">
      <span className="lw-kicker"><b>04</b>공고에 대해 묻기</span><h2>읽다가 궁금하면,<br/><em>그 자리에서 물어요.</em></h2>
      <p>지금 보고 있는 공고를 아는 대화.<br/>답변에서 근거까지 이어집니다.</p>
      <div className="lw-conversation-points"><span><MessageCircle size={19}/> 공고에 맞는 질문과 답변</span><span><FileText size={19}/> 답변과 연결되는 원문</span><span><History size={19}/> 새 대화 후에도 남는 기록</span></div>
    </Reveal>
    <Reveal className="lw-chat-stage lws-chat-workspace" delay={.1}>
      <ChatContextPreview notice={notice}/>
      <div className="lw-window">
        <header className="lw-window-header"><BrandMark className="lw-mark"/><strong>사이42</strong></header>
        <div className="lw-chat-content">
          <p className="lw-chat-question">어떤 실적을 활용할 수 있어요?</p>
          <div className="lw-chat-answer">
            <span className="lw-answer-brand"><BrandMark className="lw-mark"/>사이42</span>
            <p className="lw-chat-lead">이 공고와 연결된 실적 {records.length}건을 찾았어요.</p>
            <ul className="lw-chat-records">{records.map(record =>
              <li key={record.id}><span className="lw-chat-record-year">{record.year}</span><div><strong>{record.title}</strong><small>{record.agency}</small></div></li>
            )}</ul>
          </div>
        </div>
      </div>
      <span className="lw-chat-note">질문과 답변은 서비스 이해를 위한 예시입니다.</span>
    </Reveal>
  </div></section>
}

export default function LandingWorkflow() {
  return <div className="lw-workflow"><div className="lw-company-coverage lw-container"><div><span>회사 정보</span><strong>흩어진 정보가<br/>검토의 근거로.</strong></div><ul>{COMPANY_FIELDS.map((field, index) => <li key={field}><span>0{index + 1}</span>{field}</li>)}</ul></div>
    <Discovery/><Decision notice={FEATURED_NOTICE}/><Conversation notice={FEATURED_NOTICE}/><Preparation notice={FEATURED_NOTICE}/><WorkspaceExtras/>
  </div>
}
