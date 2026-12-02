import { ArrowUpRight, CheckCircle2, CircleHelp } from 'lucide-react'
import type { Notice } from '../data/notices'
import { dateKo, dday, isUrgent, won } from '../lib/noticeFormat'
import { SourceText } from './NoticeEvidence'
import NoticeReviewPopover from './NoticeReviewPopover'
import { noticeSkillEvidence } from '../lib/noticeSkillEvidence'
import { conditionsVerifiedNone } from '../lib/recommendations'
import { useStore } from '../../../app/store'

/** The notice's purpose and full task summary are visible in the first panel. */
export default function NoticeSummary({ notice: n, showCompanyReview = true }: { notice: Notice; showCompanyReview?: boolean }) {
  const { user } = useStore()
  const hasCompanyEvidence = showCompanyReview && !!user && user.example !== false
  const purpose = n.outline.purpose || n.summary
  // Preserve the source wording; only separate its first complete sentence visually.
  const sentences = purpose.match(/^([\s\S]+?[.!?。])\s+([\s\S]+)$/)
  return <section id="detail-scope" className="notice-rfp-summary" aria-labelledby="notice-rfp-title" data-reading-scene="사업 목적 · 주요 과업">
    <h2 id="notice-rfp-title" className="sr-only">사업 내용 요약</h2>
    <div className="notice-business-summary">
      <section aria-labelledby="notice-purpose-title">
        <h3 id="notice-purpose-title" className="notice-scene-title">사업 목적</h3>
        <p className="notice-purpose"><SourceText source="purpose">
          <span className="notice-purpose-lead">{sentences?.[1] || purpose}</span>
          {sentences && <> <span className="notice-purpose-context">{sentences[2]}</span></>}
        </SourceText></p>
      </section>
      {n.outline.scope.length > 0 && <section aria-labelledby="notice-tasks-title">
        <h3 id="notice-tasks-title" className="notice-scene-title">주요 과업</h3>
        <ol className="notice-summary-tasks">{n.outline.scope.map((text, index) => <li key={text}><span aria-hidden>{String(index + 1).padStart(2, '0')}</span><SourceText source={'scope-' + index}>{text}</SourceText></li>)}</ol>
      </section>}
    </div>
    {n.outline.skills.length > 0 && <section className="notice-summary-conditions" aria-labelledby="notice-conditions-title" data-reading-scene="기술·수행 조건">
      <h3 id="notice-conditions-title" className="notice-scene-title">기술·수행 조건</h3>
      <ul>{n.outline.skills.map((text, index) => <li key={text}><SkillCondition notice={n} text={text} index={index} hasCompanyEvidence={hasCompanyEvidence} /></li>)}</ul>
    </section>}
  </section>
}

function SkillCondition({ notice, text, index, hasCompanyEvidence }: { notice: Notice; text: string; index: number; hasCompanyEvidence: boolean }) {
  const { confirmed, tasks } = noticeSkillEvidence(notice, index, hasCompanyEvidence)
  const records = [...new Map(tasks.flatMap(task => task.records).map(record => [record.id, record])).values()]
  if (!tasks.length) return <SourceText source={'skill-' + index}>{text}</SourceText>
  const Icon = confirmed ? CheckCircle2 : CircleHelp
  return <span className="notice-skill-condition" data-confirmed={confirmed}>
    <NoticeReviewPopover label={text} className={confirmed ? 'is-experienced' : 'is-unconfirmed'}
      trigger={<><Icon size={16} aria-hidden /><span>{text}</span><span className="sr-only">{confirmed ? ' · 경험 확인' : ' · 확인 전'}</span></>}>
      <div className="notice-skill-evidence">
        <p className={`notice-skill-status ${confirmed ? 'is-confirmed' : ''}`}><Icon size={17} aria-hidden />{confirmed ? '수행 경험 확인' : '조건 확인 전'}</p>
        <SourceText source={'skill-' + index} preview={false} className="notice-popover-source">공고 조건 출처<ArrowUpRight size={13} aria-hidden /></SourceText>
        {records.length > 0 ? <>
          <p className="notice-evidence-label">연결된 실적 {records.length}건</p>
          <ul className="notice-skill-records">{records.map(record => <li key={record.id}>
            <span>{record.year}년 · {record.agency}</span>
            <strong><SourceText source={`record-${record.id}`} preview={false}>{record.title}<ArrowUpRight size={14} aria-hidden /></SourceText></strong>
          </li>)}</ul>
          {!confirmed && <p className="notice-skill-pending">해당 조건의 수행 경험 확인 필요</p>}
        </> : <p className="notice-skill-pending">연결된 회사 근거 없음</p>}
      </div>
    </NoticeReviewPopover>
  </span>
}

export function NoticeFacts({ notice: n }: { notice: Notice }) {
  const budget = won(n.budget)
  const amount = budget.match(/^([\d,.]+)(.*)$/)
  return <dl className="notice-overview-facts">
    <div><dt>사업예산</dt><dd><SourceText source="budget">{amount ? <>{amount[1]}<span className="notice-amount-unit">{amount[2]}</span></> : budget}</SourceText></dd></div>
    <div><dt>마감까지</dt><dd className="notice-deadline-value"><SourceText source="deadline" className={isUrgent(n.deadline) ? 'is-urgent' : ''}>{dday(n.deadline)}</SourceText></dd></div>
    <div><dt>{n.stage === '사전규격' ? '의견등록 마감' : '입찰 마감'}</dt><dd><SourceText source="deadline">{dateKo(n.deadline)}</SourceText></dd></div>
  </dl>
}

export function NoticeBasicInfo({ notice: n, analysisNotice = n, publicOnly = false }: { notice: Notice; analysisNotice?: Notice; publicOnly?: boolean }) {
  const qualifications = analysisNotice.quals.filter(qual => qual.state !== '해당 없음')
  const qualification = publicOnly ? `전체 ${qualifications.length}개 조건` : conditionsVerifiedNone(analysisNotice) ? '충족 · 참가 조건 없음' : qualifications.some(qual => qual.state === '미충족') ? '미충족'
    : !qualifications.length || qualifications.some(qual => qual.state !== '충족') ? '확인 필요' : '충족'
  const price = n.evals.find(item => item.item === '입찰 가격')
  const totalPoints = n.evals.reduce((total, item) => total + item.points, 0)
  const splitEvaluation = price && totalPoints === 100
  const evaluation = splitEvaluation ? `기술제안 ${totalPoints - price.points}점 · 입찰가격 ${price.points}점` : `총 ${totalPoints}점`
  return <section className="notice-basic-info" aria-labelledby="notice-basic-title" data-reading-scene="기본 정보">
    <h2 id="notice-basic-title" className="notice-scene-title">기본 정보</h2>
    <div className="notice-basic-panel">
      <dl className="notice-basic-grid">
        <div><dt>사업 기간</dt><dd><SourceText source="period">{n.period || '확인 전'}</SourceText></dd></div>
        <div><dt>낙찰자 결정</dt><dd><SourceText source="contract">{n.contract || '확인 전'}</SourceText></dd></div>
        <div><dt>공동수급</dt><dd><SourceText source="joint">{n.joint || '확인 전'}</SourceText></dd></div>
        <div><dt>참가자격</dt><dd><a href="#detail-quals" className={qualification === '충족' ? 'text-teal' : qualification === '미충족' ? 'text-hot' : 'text-amber'} aria-label={`참가자격 ${qualification} · 상세 내역 보기`}>{qualification}</a></dd></div>
        <div><dt>입찰 평가 배점</dt><dd>{n.evals.length ? <><a href="#detail-evals" className="notice-evaluation-summary" aria-label={evaluation}>
          {splitEvaluation ? <span className="notice-score-parts">
            <span className="notice-score-pair"><span>기술제안</span>{' '}<strong>{totalPoints - price.points}<span>점</span></strong></span>{' '}
            <span className="notice-score-pair"><span>입찰가격</span>{' '}<strong>{price.points}<span>점</span></strong></span>
          </span> : evaluation}<ArrowUpRight size={14} aria-hidden />
        </a><span className="notice-field-source"><SourceText source="evaluation">공고 평가표 보기</SourceText></span></> : '확인 전'}</dd></div>
        <div><dt>공고 게시일</dt><dd>{n.posted ? <time dateTime={n.posted}>{dateKo(n.posted)}</time> : '확인 전'}<span className="notice-field-source"><SourceText source="posted">출처 보기</SourceText></span></dd></div>
      </dl>
    </div>
  </section>
}
