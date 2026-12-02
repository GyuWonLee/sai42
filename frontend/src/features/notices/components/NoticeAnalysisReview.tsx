import { useState, type ReactNode } from 'react'
import { createPortal } from 'react-dom'
import { ArrowRight, Check, ChevronRight, CircleHelp, Minus } from 'lucide-react'
import Modal from '../../../shared/ui/Modal'
import type { AnalysisEligibilityCondition, NoticeAnalysisDetail } from '../api/noticeAnalysisApi'
import { analysisReview, analysisValue, eligibilityLabel, groupEligibility, isNonComparable, taskCoverageText, taskResultLabel } from '../lib/noticeReviewPresentation'
import { noticeAnalysisState } from '../lib/noticeAnalysisState'
import NoticeAnalysisNotices from './NoticeAnalysisNotices'
import NoticeEligibilityConditions from './NoticeEligibilityConditions'
import NoticeTaskText from './NoticeTaskText'
import { displayTaskMatches } from '../lib/noticeTaskText'
import NoticeFitScore from './NoticeFitScore'
import { validNoticeFitScore, type NoticeFitScoreValue } from '../lib/noticeFitScore'

export function NoticeReviewSummary({ analysis, onReview, onCompany, onSource, score, exampleScore = false, stale = false }: { analysis: NoticeAnalysisDetail; onReview: () => void; onCompany?: () => void; onSource?: () => void; score?: NoticeFitScoreValue | null; exampleScore?: boolean; stale?: boolean }) {
  const review = analysisReview(analysis)
  const state = noticeAnalysisState(analysis)
  const references = analysis.eligibilityConditions?.filter(condition => condition.referenceOnly).length ?? 0
  const showScore = !!review && validNoticeFitScore(score)
  return <section className={`notice-review-summary${showScore ? ' has-score' : ''}`} aria-label="우리 회사 검토 요약" data-reading-block>
    <div className="notice-review-summary-copy">
      <header><span>우리 회사 적합도 요약{analysis.dataBasis === 'PUBLIC_ONLY' && <small> · 공공 정보 기준</small>}</span><button type="button" onClick={onReview}>검토 근거<ArrowRight size={14} aria-hidden /></button></header>
      <div className="notice-summary-verdict"><strong data-group={review ? analysis.recommendation?.group : undefined}>{review?.group ?? state.label}</strong>
        {review && <dl className="notice-review-summary-status"><div><dt>참여 자격</dt><dd data-eligibility={analysis.recommendation?.eligibilityStatus}>{review.eligibility}{references > 0 && <small> · 원문 참고 {references}건</small>}</dd></div><div><dt>과업 적합도</dt><dd data-task-fit={analysis.recommendation?.taskFit}>{review.taskFit}</dd></div></dl>}
      </div>
      {review?.reason && <p>{review.reason}</p>}
      {/* 할 일(11-10): 판정을 막고 있는 것 하나와 바로 갈 곳. 서버의 참여 자격 상태로 정한다 */}
      {review && analysis.recommendation?.eligibilityStatus === 'COMPANY_INFO_REQUIRED' && onCompany && <ul className="notice-verdict-todos"><li><span>회사 정보를 채우면 바로 다시 판정합니다</span><button type="button" onClick={onCompany}>회사 정보 채우기</button></li></ul>}
      {review && analysis.recommendation?.eligibilityStatus === 'SOURCE_REVIEW_REQUIRED' && onSource && <ul className="notice-verdict-todos"><li><span>원문에서 확인할 조건이 있습니다</span><button type="button" onClick={onSource}>원문 보기</button></li></ul>}
      {analysis.pendingNoticeCorrection ? <small className="notice-review-summary-caution">정정 공고 확인 중 · 정정 전 분석 기준</small> : (stale || analysis.currentValidity === 'REVIEW_REQUIRED') && <small className="notice-review-summary-caution">변경된 공고 기준으로 재확인 중</small>}
    </div>
    {showScore && <NoticeFitScore score={score} example={exampleScore} />}
  </section>
}

export default function NoticeAnalysisReview({ analysis, stale = false, originalUrl }: { analysis: NoticeAnalysisDetail; stale?: boolean; originalUrl?: string | null }) {
  const review = analysisReview(analysis)
  const [opened, setOpened] = useState<AnalysisEligibilityCondition | null>(null)
  if (!review) return null
  const conditions = groupEligibility(analysis.eligibilityConditions ?? [])
  const orderedConditions = [...conditions.attention, ...conditions.satisfied, ...conditions.notApplicable]
  const tasks = displayTaskMatches(analysis.taskMatches)
  const coverage = taskCoverageText(analysis.recommendation?.taskFitCoverage, tasks.length) ?? undefined
  const evaluations = analysis.evaluationItems ?? []
  const conditionCounts = [conditions.attention.length ? `확인 ${conditions.attention.length}` : '', `충족 ${conditions.satisfied.length}`, conditions.notApplicable.length ? `해당 없음 ${conditions.notApplicable.length}` : ''].filter(Boolean).join(' · ')
  return <div className="notice-company-review notice-review-matrix-scene">
    {analysis.dataBasis === 'PUBLIC_ONLY' && <div className="notice-review-eyebrow">공공 정보 기준</div>}
    <div data-reading-block><NoticeAnalysisNotices analysis={analysis} showNoTasks={false} />
      {(stale || analysis.currentValidity === 'REVIEW_REQUIRED') && <p className="notice-review-caution">공고가 바뀌어 검토 결과를 다시 확인하고 있습니다.</p>}
    </div>
    <table className="notice-reading-table notice-review-matrix" aria-label="참여 자격·과업 연관성·평가 준비 종합 비교">
      <colgroup><col /><col /><col /></colgroup>
      <thead><tr><th scope="col">검토 영역</th><th scope="col">조건 · 회사 근거</th><th scope="col">검토 결과</th></tr></thead>
      <tbody aria-label="참여 자격">
        {(analysis.eligibilityGroups?.length || conditions.references.length) ? <tr>
          <ReviewGroup label="참여 자격" summary={review.eligibility} />
          <td colSpan={2}><NoticeEligibilityConditions conditions={analysis.eligibilityConditions ?? []} groups={analysis.eligibilityGroups} onOpen={setOpened} originalUrl={originalUrl} /></td>
        </tr> : orderedConditions.length ? orderedConditions.map((condition, index) => <ConditionRow key={condition.conditionId} condition={condition} onClick={() => setOpened(condition)}
          group={index === 0 && <ReviewGroup label="참여 자격" rows={orderedConditions.length} summary={conditionCounts} />} />)
          : <tr data-reading-block><ReviewGroup label="참여 자격" /><td className="notice-matrix-empty">세부 자격 조건은 아직 제공되지 않았습니다.</td><td><ReviewResult label="확인 필요" tone="muted" /></td></tr>}
      </tbody>
      <tbody aria-label="과업 연관성">
        {tasks.length ? tasks.map((task, index) => <tr key={task.requirementId} data-reading-block>
          {index === 0 && <ReviewGroup label="과업 연관성" rows={tasks.length} summary={`적합도 ${review.taskFit}`} detail={coverage} />}
          <td className="notice-matrix-evidence"><div className="notice-matrix-numbered"><span className="notice-matrix-number"><span className="sr-only">과업 </span>{String(index + 1).padStart(2, '0')}</span><p>{task.reason ? <NoticeTaskText text={task.reason} label="실적 근거" /> : <span className="notice-table-missing" aria-label="연관 근거 미제공">—</span>}</p></div></td>
          <td className="notice-matrix-result"><ReviewResult label={taskResultLabel(task)} tone={isNonComparable(task) ? 'muted' : task.relevance === 'DIRECT' ? 'positive' : task.relevance === 'PARTIAL' || task.relevance === 'NO_EVIDENCE' ? 'attention' : 'muted'} partial={task.relevance === 'PARTIAL'} /></td>
        </tr>) : <tr data-reading-block><ReviewGroup label="과업 연관성" detail={coverage} /><td className="notice-matrix-empty">{review.restricted ? '참가 제한 공고라 과업 비교를 하지 않았습니다.' : review.noCoreTasks ? '핵심 과업이 없는 공고라 과업 적합도를 판단하지 않았습니다.' : '표시할 과업별 검토 내용이 없습니다.'}</td><td className="notice-matrix-result"><ReviewResult label={review.noCoreTasks ? '판단 보류' : '확인 필요'} tone="muted" partial={review.noCoreTasks} /></td></tr>}
      </tbody>
      <tbody aria-label="평가 준비">
        {evaluations.length ? evaluations.map((item, index) => <tr data-reading-block key={item.evaluationCriterionId}>
          {index === 0 && <ReviewGroup label="평가 준비" rows={evaluations.length} summary={`${evaluations.length}개 항목`} />}
          <td className="notice-matrix-evidence"><div className="notice-matrix-numbered"><span className="notice-matrix-number"><span className="sr-only">평가 항목 </span>{String(index + 1).padStart(2, '0')}</span><p>{item.reason || <span className="notice-table-missing" aria-label="평가 준비 근거 미제공">—</span>}</p></div></td>
          <td className="notice-matrix-result"><ReviewResult label={evaluationReadinessLabel(item.preparationStatus)} tone={item.preparationStatus === 'READY' ? 'positive' : ['NOT_APPLICABLE', 'NOT_EVALUATED'].includes(item.preparationStatus) ? 'muted' : 'attention'} partial={item.preparationStatus === 'NOT_APPLICABLE'} /></td>
        </tr>) : <tr data-reading-block><ReviewGroup label="평가 준비" /><td className="notice-matrix-empty">평가 준비 근거는 아직 제공되지 않았습니다.</td><td className="notice-matrix-result"><ReviewResult label="확인 필요" tone="muted" /></td></tr>}
      </tbody>
    </table>
    {!!analysis.requiredActions?.length && <section className="notice-matrix-notes" data-reading-block><h4>확인할 사항</h4><ul>{analysis.requiredActions.map((action, i) => <li key={`${action.code}:${i}`}><CircleHelp size={14} aria-hidden /><span>{action.text}</span></li>)}</ul></section>}
    {!!analysis.companyStrengths?.length && <section className="notice-matrix-notes" data-reading-block><h4>활용할 경험</h4><ul>{analysis.companyStrengths.map((strength, i) => <li key={`${strength.code}:${i}`}><Check size={14} aria-hidden /><span>{strength.text}</span></li>)}</ul></section>}
    {opened && createPortal(<Modal title="자격 검토 내용" onClose={() => setOpened(null)}><div className="notice-condition-detail">
      <span className="notice-condition-status" data-attention={!opened.notApplicable && opened.status !== 'SATISFIED'}>{opened.notApplicable ? '해당 없음' : eligibilityLabel(opened.status)}</span><h3>{opened.requirement}</h3>
      <dl>{analysisValue(opened.requiredValue) && <div><dt>공고 조건</dt><dd>{analysisValue(opened.requiredValue)}</dd></div>}
        {analysisValue(opened.companyValue) && <div><dt>등록된 회사 정보</dt><dd>{analysisValue(opened.companyValue)}</dd></div>}
        {opened.reason && <div><dt>판정 설명</dt><dd>{opened.reason}</dd></div>}
        {opened.referenceDate && <div><dt>판정 기준일</dt><dd>{opened.referenceDate}</dd></div>}
      </dl>
    </div></Modal>, document.body)}
  </div>
}

const EVALUATION_STATUS: Record<string, string> = { READY: '준비됨', PREPARATION_REQUIRED: '준비 필요', COMPANY_INFO_REQUIRED: '회사 정보 확인 필요', SOURCE_REVIEW_REQUIRED: '원문 확인 필요', NOT_APPLICABLE: '해당 없음', NOT_EVALUATED: '검토 전' }
function evaluationReadinessLabel(status: string) { return Object.hasOwn(EVALUATION_STATUS, status) ? EVALUATION_STATUS[status] : '확인 필요' }

function ConditionRow({ condition, onClick, group }: { condition: AnalysisEligibilityCondition; onClick: () => void; group?: ReactNode }) {
  const company = analysisValue(condition.companyValue)
  const status = condition.notApplicable ? '해당 없음' : eligibilityLabel(condition.status)
  return <tr data-reading-block>
    {group}
    <th scope="row" className="notice-matrix-evidence"><button className="notice-matrix-condition" type="button" onClick={onClick} aria-label={`${condition.requirement} · ${status} · 검토 내용 보기`}><span><strong>{condition.requirement}</strong><small>{company || <span className="notice-table-missing" aria-label="회사 정보 미제공">—</span>}</small></span><ChevronRight size={14} aria-hidden /></button></th>
    <td className="notice-matrix-result"><ReviewResult label={status} tone={condition.notApplicable ? 'muted' : condition.status === 'SATISFIED' ? 'positive' : condition.status === 'PARTICIPATION_RESTRICTED' ? 'negative' : 'attention'} partial={condition.notApplicable} /></td>
  </tr>
}

function ReviewGroup({ label, rows = 1, summary, detail }: { label: string; rows?: number; summary?: string; detail?: string }) {
  return <th scope="rowgroup" rowSpan={rows} className="notice-matrix-group"><strong>{label}</strong>{summary && <span>{summary}</span>}{detail && <small>{detail}</small>}</th>
}

function ReviewResult({ label, tone, partial = false }: { label: string; tone: 'positive' | 'attention' | 'negative' | 'muted'; partial?: boolean }) {
  return <span className="notice-matrix-status" data-tone={tone}>{partial ? <Minus size={14} aria-hidden /> : tone === 'positive' ? <Check size={14} aria-hidden /> : <CircleHelp size={14} aria-hidden />}{label}</span>
}
