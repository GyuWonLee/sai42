import { ArrowRight, ArrowUpRight, Check, ChevronDown, CircleHelp, Minus } from 'lucide-react'
import { useState } from 'react'
import type { Notice, Qual } from '../data/notices'
import { conditionsVerifiedNone, noConditionsFound, recommendationRecords, showsSingleBidNote } from '../lib/recommendations'
import { dateKo, qualificationLabel, taskMatchLabel } from '../lib/noticeFormat'
import { useStore } from '../../../app/store'
import { Link } from '../../../shared/motion/NavigationMotion'
import { SourceText } from './NoticeEvidence'
import NoticeReviewPopover from './NoticeReviewPopover'
import GuidedReview from '../../chat/components/GuidedReview'
import PreparationAction from './NoticePreparationAction'
import { useAccess } from '../../auth/components/CompanyAccess'
import { contractAmount } from '../../company/data/company'
import { canOpenSource, evidenceAccessOf, HIDDEN_EVIDENCE_TEXT } from '../lib/evidenceAccess'
import { conditionReferenceDate, representativeReferenceDate } from '../lib/referenceDate'
import { showVerifyPrompt } from '../../auth/lib/verificationPrompt'
import { taskFitOf, TASK_FIT_LABEL } from '../lib/taskFit'
import CopyButton from '../../../shared/ui/CopyButton'
import { NoticeVerdictHeader, useNoticeVerdict } from './RecommendationMap'
import NoticeText from './NoticeText'
import { inquiryText, qualificationDocumentPath } from '../lib/qualificationGuide'

const QUAL_ORDER: Qual['state'][] = ['미충족', '정보 부족', '확인 필요', '충족', '해당 없음']

/** Keep unresolved conditions visible; only met conditions need expanding. */
/** showScore: 분석 결과가 있을 때만 적합도를 보인다(분석 전 · 처리 중에는 위 안내의 [분석하기]가 그 자리를 맡는다) */
export default function NoticeCompanyReview({ notice, showScore = false }: { notice: Notice; showScore?: boolean }) {
  const { user } = useStore()
  const { locked } = useAccess()
  const [expanded, setExpanded] = useState(false)
  const hasCompanyEvidence = !!user && user.example !== false
  const quals = notice.quals.map((qual, index) => ({ qual, index }))
    .filter(({ qual }) => qual.state !== '해당 없음')
    .sort((a, b) => QUAL_ORDER.indexOf(a.qual.state) - QUAL_ORDER.indexOf(b.qual.state))
  const met = quals.filter(({ qual }) => qual.state === '충족')
  const unresolved = quals.filter(({ qual }) => qual.state !== '충족').sort((a, b) => Number(b.qual.state === '미충족') - Number(a.qual.state === '미충족'))
  const unmet = unresolved.filter(({ qual }) => qual.state === '미충족')
  const unknown = unresolved.length - unmet.length
  const records = recommendationRecords(notice, hasCompanyEvidence)
  const status = unmet.length ? 'blocked' : unresolved.length || noConditionsFound(notice) ? 'pending' : 'ready'
  const conclusion = unmet.length ? '미충족 조건 확인' : unresolved.length ? '참여 조건 확인 필요' : quals.length || conditionsVerifiedNone(notice) ? '자격 충족' : '자격 확인 전'

  const reference = representativeReferenceDate(notice)
  const fit = taskFitOf(notice)
  const verdict = useNoticeVerdict(notice)

  return <section id="company-review" className="company-review" aria-labelledby="company-review-title">
    <h2 id="company-review-title" className="sr-only">우리 회사 검토</h2>
    <div className="company-review-body">
      {/* 판정(11-10 A안): 그룹 색 이름 · 적합도 · 대표 사유 · 할 일. 판정 지도 대신 한 줄기로 */}
      {/* 장 이름 '우리 회사 판정'(11-10): 화면 안 소제목과 같게 */}
      <div data-reading-scene="우리 회사 판정"><h3 className="notice-scene-title">우리 회사 판정</h3><NoticeVerdictHeader noticeId={notice.id} verdict={showScore ? verdict : { ...verdict, score: null }} /></div>
      <section id="detail-quals" className="company-review-eligibility" aria-labelledby="company-qualifications-title" data-reading-scene="참여 자격">
        <header>
          <div className="company-qualification-heading">
            <h3 id="company-qualifications-title" className="notice-scene-title">참여 자격</h3>
            {unresolved.length > 0 && <span className="company-qualification-counts">
              {unmet.length > 0 && <span className="is-unmet">미충족 <strong>{unmet.length}</strong></span>}
              {unknown > 0 && <span className="is-unknown">확인 필요 <strong>{unknown}</strong></span>}
            </span>}
          </div>
          {status === 'ready' && !notice.cancelled ? <PreparationAction notice={notice} /> : <p className={`company-review-verdict is-${status}`}><CircleHelp size={20} aria-hidden />{conclusion}</p>}
          {met.length > 0 && <button type="button" className="company-qualification-toggle" aria-expanded={expanded} aria-controls="detail-met-quals" onClick={() => setExpanded(value => !value)}>
            <span>충족 조건 <strong>{met.length}개</strong> {expanded ? '접기' : '보기'}</span>
            <ChevronDown size={18} className="company-qualification-chevron" aria-hidden />
          </button>}
        </header>
        <div id="fix"><div id="detail-panel-quals">
          {unresolved.length > 0 && <ul className="company-qualification-list" aria-label="확인이 필요한 참여 자격">{unresolved.map(({ qual, index }) => <Qualification key={qual.name} notice={notice} qual={qual} index={index} />)}</ul>}
          {met.length > 0 && <div className="company-met-qualifications">
            <div id="detail-met-quals" hidden={!expanded} role="region" aria-label="충족된 참여 자격">
              {expanded && <ul className="company-qualification-list" aria-label="충족 조건과 근거">{met.map(({ qual, index }) => <Qualification key={qual.name} notice={notice} qual={qual} index={index} />)}</ul>}
            </div>
          </div>}
          {!quals.length && <p className="company-record-empty">{conditionsVerifiedNone(notice) ? '공고에 별도 참가 조건 없음' : <>참가자격 원문 확인 필요{canOpenSource(notice) && <a href="#detail-files">원문 보기</a>}</>}</p>}
          <p className="company-review-note">기준일 · {reference.label} · {dateKo(reference.date)}{reference.provisional ? ' · 잠정' : ''}</p>
          {notice.quals.some(qual => qual.source.includes('증빙 확인')) && <p className="company-review-note">회사 답변 기준 · 증빙 확인 필요</p>}
          {showsSingleBidNote(notice) && <p className="company-review-note">단독 참여 기준 · 공동수급 조건은 원문에서 확인</p>}
          {notice.stage === '사전규격' && <p className="company-review-note">사전규격 기준 · 본공고에서 최종 조건 확인</p>}
        </div></div>
      </section>
      {status !== 'ready' && !notice.cancelled && <GuidedReview key={notice.id} notice={notice} />}
      <section id="detail-records" className="company-task-review" aria-labelledby="company-records-title" data-reading-scene="과업과 실적">
        <header><h3 id="company-records-title" className="notice-scene-title">과업과 실적</h3><span className="company-review-count">유사 실적 <strong>{records.length}건</strong></span></header>
        <p className="company-task-fit">과업 적합성 <strong>{TASK_FIT_LABEL[fit.fit]}</strong><span>핵심 과업 {fit.total}개 중 {fit.comparable}개 실적 근거 있음</span></p>
        {!records.length && <p className="company-record-empty">{hasCompanyEvidence ? '유사 실적 없음' : '등록 실적 없음'}{locked ? <button type="button" onClick={() => showVerifyPrompt('자료 올리기')}>회사 확인<ArrowRight size={14} /></button> : <Link to={`/documents?notice=${notice.id}&kind=performance`}>실적 자료 등록<ArrowRight size={14} /></Link>}</p>}
        <div className="company-task-list">{notice.tasks.map((task, index) => {
          const linked = records.filter(record => task.recordIds?.includes(record.id))
          const confirmed = linked.length > 0 && task.strength === '공공 기록' && task.result === '대응 확인'
          return <article key={task.task} className="company-task-match">
            <header><h4 className="company-task-name">{task.task}</h4><span className={`company-task-state ${confirmed ? 'is-confirmed' : ''}`}><SourceText source={`task-evidence-${index}`} preview={false}>{taskMatchLabel(task.result, task.strength)}</SourceText></span></header>
            {linked.length > 0 && <div className="company-task-evidence">
              <ul className="company-record-list">{linked.map(record => <li key={record.id}>
                <p className="company-record-title"><SourceText source={`record-${record.id}`}>{record.title}</SourceText></p>
                <div className="company-record-details">
                  <p className="company-record-meta"><span>{record.year}년</span><span>{record.agency}</span></p>
                  <p className="company-record-facts">{record.note && <span>{record.note}</span>}<span className="company-record-amount">{Object.values(contractAmount(record)).join(' · ')}</span></p>
                </div>
              </li>)}</ul>
            </div>}
          </article>
        })}</div>
      </section>
    </div>
  </section>
}

function Qualification({ notice, qual, index }: { notice: Notice; qual: Qual; index: number }) {
  const { locked } = useAccess()
  const access = evidenceAccessOf(qual)
  const reference = conditionReferenceDate(notice, qual)
  const met = qual.state === '충족'
  const unmet = qual.state === '미충족'
  const Icon = met ? Check : unmet ? Minus : CircleHelp
  return <li className={met ? 'is-met' : unmet ? 'is-unmet' : 'is-unresolved'}>
    <NoticeReviewPopover label={qual.name} activation="click" className="qualification-trigger" trigger={<>
      <span className="qualification-trigger-name">{qual.name}</span>
      <span className="company-qualification-state"><Icon size={15} aria-hidden />{qualificationLabel(qual.state)}</span>
      <ArrowUpRight size={15} className="qualification-trigger-arrow" aria-hidden />
    </>}>
    <p className={`qualification-popover-state ${met ? 'is-met' : unmet ? 'is-unmet' : 'is-unresolved'}`}><Icon size={16} aria-hidden />{qualificationLabel(qual.state)}</p>
    <div className="qualification-comparison">
      <div>
        <p className="notice-evidence-label">공고 조건</p>
        {access === 'AVAILABLE' ? <><p className="qualification-clause"><NoticeText text={qual.clause} /></p>
        <SourceText source={`qual-${index}`} preview={false} className="notice-popover-source">공고 조건 출처<ArrowUpRight size={13} aria-hidden /></SourceText></> : <p>{HIDDEN_EVIDENCE_TEXT[access]}</p>}
        <p className="qualification-evidence-source">기준일 · {reference.label} · {dateKo(reference.date)}{reference.provisional ? ' · 잠정' : ''}</p>
      </div>
      <div className="qualification-company-evidence">
        <p className="notice-evidence-label">회사 근거</p>
        {access === 'AVAILABLE' ? <><p><EvidenceText text={qual.evidence} /></p>
        {qual.source && <p className="qualification-evidence-source">{qual.source}</p>}
        <SourceText source={`company-qual-${index}`} preview={false} className="notice-popover-source">회사 근거 출처<ArrowUpRight size={13} aria-hidden /></SourceText></> : <p>{HIDDEN_EVIDENCE_TEXT[access]}</p>}
        {access === 'AVAILABLE' && qual.state === '확인 필요' && <div className="qualification-action"><CopyButton text={inquiryText(notice, qual)} /></div>}
        {qual.state === '정보 부족' && (locked ? <button type="button" onClick={() => showVerifyPrompt('자료 올리기')} className="qualification-action">회사 확인<ArrowRight size={14} /></button> : <Link to={qualificationDocumentPath(notice, qual)} className="qualification-action">확인 자료 등록<ArrowRight size={14} aria-hidden /></Link>)}
      </div>
    </div>
    </NoticeReviewPopover>
  </li>
}

/** Keep the existing count and titles; a delimited evidence list should read as separate lines. */
function EvidenceText({ text }: { text: string }) {
  const summary = text.match(/^(관련 계약 (\d+)건):\s*(.+)$/)
  const entries = summary?.[3].split(' / ')
  if (!summary || !entries || entries.length !== Number(summary[2])) return <>{text}</>
  return <><strong className="qualification-evidence-lead">{summary[1]}</strong>{entries.map((entry, index) => <span className="qualification-evidence-entry" key={index}>{' '}{entry}</span>)}</>
}
