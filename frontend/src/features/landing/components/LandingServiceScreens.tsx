import type { CSSProperties } from 'react'
import { withRecommendationFacts } from '../../notices/lib/recommendationFacts'
import { useReducedMotion } from 'motion/react'
import * as m from 'motion/react-m'
import { CalendarDays, FileText, FolderOpen, Link2, MessageCircle, Users } from 'lucide-react'
import { BrandMark } from '../../../shared/brand/Brand'
import AgencyIdentity from '../../../shared/brand/AgencyIdentity'
import { CardBody, type CardData } from '../../home/components/FeaturedCardVariants'
import { contractsById, MEMBERS } from '../../company/data/company'
import type { Notice } from '../../notices/data/notices'
import { dateKo, won } from '../../notices/lib/noticeFormat'
import { fitScore } from '../../notices/lib/fitScore'
import { GROUP_LABEL, recommendationGroup } from '../../notices/lib/recommendations'
import { prepItems } from '../../preparation/lib/preparation'
import { FEATURED_NOTICE, LANDING_NOTICES } from './LandingProduct'

const EASE = [.22, 1, .36, 1] as const

export function Discovery({ staged = false }: { staged?: boolean }) {
  const reduced = useReducedMotion()
  return <section id={staged ? undefined : 'lp-recommendations'} className="lw-section lws-discovery"><div className="lw-container">
    <div className="lws-scene-heading"><div><span className="lw-kicker"><b>02</b>맞춤 공고</span><h2>많은 공고 속,<br/><em>우리 회사가 먼저 볼 기회.</em></h2></div><p>사업 규모와 참여 조건, 추천하는 이유까지.<br/>공고를 고르기 전에 알아야 할 것을 한눈에.</p></div>
    <div className="lws-product-window lw-discovery-stage">
      <header className="lws-product-bar"><BrandMark className="lw-mark"/><span>맞춤 공고</span><small>서비스 화면 · 예시</small></header>
      <div className="lws-discovery-head"><h3>추천 공고 <span>3</span></h3><span>포티투마루</span></div>
      <div className="lws-cards home-flow"><div className="today-trio">
        {LANDING_NOTICES.map((item, index) => {
          const records = contractsById(item.recordIds)
          const quals = item.quals.filter(qual => qual.state !== '해당 없음')
          const group = recommendationGroup(item)
          const data: CardData = { notice: withRecommendationFacts(item), records, quals, met: quals.filter(qual => qual.state === '충족').length, score: fitScore(item), group: GROUP_LABEL[group], hasResult: true, save: null, title: <h4 className="fv-title">{item.title}</h4> }
          return <m.article key={item.id} className="today-card lws-notice-card" data-status={item.status} data-group={group} data-current={FEATURED_NOTICE.id === item.id} style={{ '--card-index': index } as CSSProperties}
            initial={{ opacity: reduced ? 1 : 0, y: reduced ? 0 : 22 }} whileInView={{ opacity: 1, y: 0 }} viewport={{ once: true }} transition={{ duration: reduced ? 0 : .65, delay: index * .1, ease: EASE }}>
            <CardBody variant="b-facts" d={data}/>
          </m.article>
        })}
      </div></div>
    </div>
  </div></section>
}

export function ReviewFilesPreview({ notice }: { notice: Notice }) {
  return <div className="lws-review-files">
    <div><span className="lw-field-label">주요 일정</span><div className="lws-deadline-line"><CalendarDays size={21}/><div><strong>{dateKo(notice.deadline)}</strong><span>{notice.stage === '사전규격' ? '의견등록 마감' : '입찰 마감'}</span></div></div></div>
    <div><span className="lw-field-label">원문·첨부</span><div className="lws-preview-file"><FileText size={21}/><span><strong>공고문 · 제안요청서</strong><small>{notice.agency} · 사업 목적과 과업 확인</small></span></div></div>
    <div className="lws-source-identity"><span>발주기관</span><strong>{notice.agency}</strong><span>공고명</span><strong>{notice.title}</strong></div>
  </div>
}

export function ReviewMemosPreview() {
  return <div className="lws-memos-preview"><div className="lws-memo-list">
    <article>
      <span className="lws-avatar" aria-hidden="true">김</span>
      <div><header><strong>김싸피</strong><time>오전 10:24</time></header>
        <p>연결된 수행 실적을 확인했습니다. 제출 서류를 함께 살펴볼게요.</p>
      </div>
    </article>
  </div></div>
}

export function ChatContextPreview({ notice }: { notice: Notice }) {
  return <div className="lws-chat-context"><div className="lws-context-breadcrumb"><FileText size={14}/>공고 상세</div><AgencyIdentity name={notice.agency} size="compact"/><h3>{notice.title}</h3><div className="lws-context-amount"><span>사업예산</span><strong>{won(notice.budget)}</strong></div><span className="lw-field-label">주요 과업</span><ul>{notice.outline.scope.slice(0, 3).map((task, index) => <li key={task}><span>0{index + 1}</span>{task}</li>)}</ul><div className="lws-context-bottom"><Link2 size={14}/>이 공고를 보며 대화 중</div></div>
}

export function Preparation({ notice, staged = false }: { notice: Notice; staged?: boolean }) {
  const docs = prepItems(notice).filter(item => item.group === '제출 서류' && !item.optional).slice(0, 4)
  const done = docs.filter(item => item.done).length
  const deadline = new Date(`${notice.deadline}T00:00:00Z`)
  const calendarDays = Number.isFinite(deadline.getTime()) ? Array.from({ length: 14 }, (_, index) => {
    const date = new Date(deadline)
    date.setUTCDate(deadline.getUTCDate() - (deadline.getUTCDay() + 6) % 7 - 7 + index)
    return { day: date.getUTCDate(), iso: date.toISOString().slice(0, 10) }
  }) : []
  return <section id={staged ? undefined : 'lp-prepare'} className="lw-section lws-preparation"><div className="lw-container">
    <div className="lws-scene-heading"><div><span className="lw-kicker"><b>05</b>참여 준비</span><h2>찾은 기회를,<br/><em>준비된 다음 단계로.</em></h2></div><p>마감은 일정에서, 서류는 체크리스트에서.<br/>보유 자료를 연결하고 준비한 항목을 확인하세요.</p></div>
    <div className="lws-product-window lw-preparation-stage">
      <header className="lws-product-bar"><BrandMark className="lw-mark"/><span>참여 준비</span><small>서비스 화면 · 예시</small></header>
      <div className="lws-prep-workspace">
        <aside className="lws-scheduler"><div className="lws-schedule-heading"><CalendarDays size={18}/><h3>공고 일정</h3></div><div className="lws-calendar" aria-hidden="true"><div>{['월', '화', '수', '목', '금', '토', '일'].map(day => <span key={day}>{day}</span>)}</div><div>{calendarDays.map(date => <span key={date.iso} className={LANDING_NOTICES.some(item => item.deadline === date.iso) ? 'has-event' : ''}>{date.day}</span>)}</div></div><div className="lws-scheduled-notice">
          <span>{dateKo(notice.deadline)}</span><strong>{notice.title}</strong><small>필수 서류 {done}/{docs.length}</small>
        </div></aside>
        <div className="lws-prep-detail">
          <header><div><span>필수 서류</span><h3>제출 전, 하나씩 확인.</h3></div><strong>{done}<small>/{docs.length}</small></strong></header>
          <div className="lws-check-progress" role="img" aria-label={`필수 서류 ${docs.length}개 중 ${done}개 확인`}>
            <i style={{ width: `${docs.length ? done / docs.length * 100 : 0}%` }}/>
          </div>
          <ul className="lws-checklist">{docs.map(item =>
            <li key={item.id} className="lws-check-row">
              <span>{item.label}</span><small>{item.done ? '준비 완료' : '준비 전'}</small>
            </li>
          )}</ul>
          <footer><FolderOpen size={15}/><span>자료 연결과 준비 완료를 각각 확인합니다.</span></footer>
        </div>
      </div>
    </div>
  </div></section>
}

export function WorkspaceExtras() {
  return <section className="lw-section lws-team"><div className="lw-container">
    <div className="lws-scene-heading"><div><span className="lw-kicker"><b>06</b>팀과 함께</span><h2>검토의 다음도,<br/><em>같은 화면에서 함께.</em></h2></div><p>공고에 남긴 메모와 준비 항목의 담당자.<br/>팀의 검토 내용을 한곳에 모으세요.</p></div>
    <div className="lws-team-grid"><div className="lws-product-window"><header className="lws-product-bar"><MessageCircle size={18}/><span>팀 메모</span><small>예시</small></header><ReviewMemosPreview/></div><div className="lws-team-ownership"><Users size={25}/><h3>누가, 무엇을 준비하는지.</h3><div className="lws-team-members">{MEMBERS.map(member => <span key={member.name}><span className="lws-avatar">{member.name.slice(0, 1)}</span>{member.name}</span>)}</div><div className="lws-assignment"><FileText size={18}/><div><strong>제안서 및 요약서</strong><span>준비 항목 담당자</span></div><strong className="lws-preview-assignee">{MEMBERS[0].name}</strong></div></div></div>
  </div></section>
}
