import { Dropdown } from '../../../shared/ui/Dropdown'
import { useState } from 'react'
import { createPortal } from 'react-dom'
import { ArrowRight, ArrowUpRight, Check, CircleHelp } from 'lucide-react'
import { Link } from '../../../shared/motion/NavigationMotion'
import NoticeReviewPopover from './NoticeReviewPopover'
import Modal from '../../../shared/ui/Modal'
import ApiProblem from '../../../shared/ui/ApiProblem'
import type { NoticeApiDetail } from '../api/noticeApi'
import type { AnalysisChangeEvent, AnalysisEligibilityCondition, AnalysisEvaluationItem, NoticeAnalysisDetail } from '../api/noticeAnalysisApi'
import type { useNoticeAnalysis } from '../hooks/useNoticeAnalysis'
import { analysisReview, analysisValue, eligibilityHeadline, eligibilityLabel, isNonComparable, taskCoverageText, taskResultLabel } from '../lib/noticeReviewPresentation'
import { noticeAnalysisState } from '../lib/noticeAnalysisState'
import { AnalysisNote } from '../model/noticeAnalysis'
import { serverAnalysisNote } from '../lib/serverAnalysisNote'
import type { NoticeFitScoreValue } from '../lib/noticeFitScore'
import { NoticeVerdictAnswer, NoticeVerdictHeader, type NoticeVerdict } from './RecommendationMap'
import NoticeAnalysisNotices from './NoticeAnalysisNotices'
import NoticeRestrictions from './NoticeRestrictions'
import NoticeEligibilityConditions from './NoticeEligibilityConditions'
import NoticeTaskText from './NoticeTaskText'
import { displayTaskMatches } from '../lib/noticeTaskText'
import { EVALUATION_GUIDE, NO_ITEM_TITLE, NO_TASK_TITLE, evidenceSourceText, evidenceSourcesText, groupEvaluationItems, lastGroupChange, preparationHint } from '../lib/analysisEvidence'
import { GROUP_LABEL } from '../lib/recommendations'

/**
 * 서버 공고의 참가 조건 탭(11-11): 예시 공고(NoticeCompanyReview)와 같은 틀.
 * 추천 결과 → 참여 자격 → 과업과 실적 → 평가 기준. 값은 분석 API 8.2 응답만 쓴다.
 */
export default function NoticeApiCompanyReview({ notice, model, score, onOpenFiles }: { onOpenFiles: () => void; notice: NoticeApiDetail; model: ReturnType<typeof useNoticeAnalysis>; score: NoticeFitScoreValue | null }) {
  const analysis = model.analysis
  const review = analysis && analysisReview(analysis)
  const state = analysis ? noticeAnalysisState(analysis) : null
  const note = state?.kind === 'failed' && notice.status !== 'CANCELLED' ? serverAnalysisNote(model) : null
  return <>
    {notice.applicationUnits.length > 1 && model.available && <div className="notice-analysis-unit"><span>신청 단위</span>
      <Dropdown label="신청 단위" placeholder="결과를 확인할 신청 단위 선택" value={model.selected} options={notice.applicationUnits.map(unit => ({ value: unit.applicationUnitId, label: `${unit.title || (unit.sourceUnitKey ? '분류 ' + unit.sourceUnitKey : '신청 단위')}${unit.cancelled ? ' · 취소' : ''}` }))} onChange={model.setSelected} />
    </div>}
    {!model.available && <p className="detail-public-note">회사 연결 후 우리 회사 검토 결과를 볼 수 있습니다.</p>}
    {model.loading && <p className="notice-review-empty" role="status">검토 결과를 불러오는 중…</p>}
    <ApiProblem fallbackMessage="분석 결과를 불러오지 못했습니다. 다시 시도해 주세요." error={model.error} retry={model.retry} />
    {analysis && review ? <ReviewScenes onOpenFiles={onOpenFiles} notice={notice} analysis={analysis} stale={model.stale} score={score} changes={model.changes} />
      : <>
        {/* 11-12: 취소된 공고는 분석 상태 대신 취소를 말한다 */}
        {state && <div data-reading-scene="추천 결과"><h3 className="notice-scene-title">추천 결과</h3>
          {note ? <AnalysisNote analysis={note} qualCount={0} /> : <div className="notice-review-empty" role="status"><strong>{notice.status === 'CANCELLED' ? '취소된 공고' : state.label}</strong><p>{notice.status === 'CANCELLED' ? '신규 분석과 참여 준비가 제한됩니다.' : state.kind === 'before' ? '아직 이 공고를 분석하지 않았습니다.' : state.kind === 'processing' ? (model.analysis?.jobStatus === 'QUEUED' ? '분석 요청이 대기 중입니다. 아직 분석을 시작하지 않았습니다.' : '공고를 분석하고 있습니다.') : '분석 결과를 확인해 주세요.'}</p></div>}
        </div>}
        {/* 11-12: 분석 전 · 분석 중에는 공고에 적힌 제한 값이 하나라도 있을 때만 보인다(전부 '확인 필요'면 숨김) */}
        {(notice.restrictions ?? []).some(r => r.items.some(item => item.raw?.trim() || item.name?.trim())) && <PublicRestrictions notice={notice} />}
      </>}
  </>
}

/** 회사 판정이 없을 때: 공고에 적힌 참가 제한만(예시 공고의 PublicQualifications 자리) */
function PublicRestrictions({ notice }: { notice: NoticeApiDetail }) {
  return <section id="detail-quals" className="notice-public-quals" data-reading-scene="참가 자격">
    <h2 className="notice-scene-title">참가 자격</h2>
    <NoticeRestrictions restrictions={notice.restrictions ?? []} originalUrl={notice.originalUrl} showOriginalLink={false} />
  </section>
}

function ReviewScenes({ notice, analysis, stale, score, changes, onOpenFiles }: { onOpenFiles: () => void; notice: NoticeApiDetail; analysis: NoticeAnalysisDetail; stale: boolean; score: NoticeFitScoreValue | null; changes: AnalysisChangeEvent[] }) {
  const review = analysisReview(analysis)!
  const r = analysis.recommendation
  const [opened, setOpened] = useState<AnalysisEligibilityCondition | null>(null)
  const headline = eligibilityHeadline(analysis)
  const verdict: NoticeVerdict = {
    group: (r?.group ?? 'ENRICHMENT_REQUIRED') as NoticeVerdict['group'],
    score,
    representativeReason: review.reason,
    needsCompanyInput: r?.eligibilityStatus === 'COMPANY_INFO_REQUIRED',
    needsSourceReview: r?.eligibilityStatus === 'SOURCE_REVIEW_REQUIRED',
    dataBasis: analysis.dataBasis ?? 'COMPANY_SHARED',
  }
  const tasks = displayTaskMatches(analysis.taskMatches)
  const coverage = taskCoverageText(r?.taskFitCoverage, tasks.length)
  const evaluations = groupEvaluationItems(analysis.evaluationItems ?? [])
  const maxPoints = Math.max(0, ...evaluations.groups.flatMap(group => group.items.map(item => typeof item.points === 'number' ? item.points : 0)))
  const groupChange = lastGroupChange(changes)
  const changed = stale || analysis.currentValidity === 'REVIEW_REQUIRED'
  return <section id="company-review" className="company-review" aria-labelledby="company-review-title">
    <h2 id="company-review-title" className="sr-only">우리 회사 검토</h2>
    <div className="company-review-body">
      {/* 11-11: 추천 결과와 참여 자격은 한 장. 충족한 조건을 펼쳐 길어져도 나뉘지 않고 그 장 안에서 스크롤한다 */}
      {/* 11-11 A안: 소제목 줄 오른쪽에 그 영역의 답. 소제목만 훑어도 결론이 읽히게 */}
      <div className="company-review-lead" data-reading-scene="추천 결과 · 참가 자격">
      <div className="review-row">
        <div className="scene-head"><h3 className="notice-scene-title">추천 결과</h3><NoticeVerdictAnswer verdict={verdict} /></div>
        <div className="review-row-body">
        <NoticeAnalysisNotices analysis={analysis} showNoTasks={false} />
        {changed && <p className="notice-review-caution">공고가 바뀌어 검토 결과를 다시 확인하고 있습니다.</p>}
        <NoticeVerdictHeader noticeId={notice.noticeId} verdict={verdict} hideHead />
        {/* 8.3 변경 이력: 가장 최근에 그룹이 바뀐 때만 한 줄 */}
        {groupChange && <p className="notice-verdict-change">{changeDate(groupChange.at)}{groupChange.trigger && ` ${groupChange.trigger} 뒤`} 판정이 바뀌었습니다 · {groupName(groupChange.before)} → {groupName(groupChange.after)}</p>}
        {!!analysis.requiredActions?.length && <section className="notice-matrix-notes"><h4>확인할 사항</h4><ul>{analysis.requiredActions.map((action, i) => <li key={`${action.code}:${i}`}><CircleHelp size={14} aria-hidden /><span>{action.text}</span></li>)}</ul></section>}
        {!!analysis.companyStrengths?.length && <section className="notice-matrix-notes"><h4>활용할 경험</h4><ul>{analysis.companyStrengths.map((strength, i) => <li key={`${strength.code}:${i}`}><Check size={14} aria-hidden /><span>{strength.text}</span></li>)}</ul></section>}
        </div>
      </div>
      <section id="detail-quals" className="company-review-eligibility review-row" aria-labelledby="company-qualifications-title">
        <h3 id="company-qualifications-title" className="notice-scene-title">참가 자격</h3>
        {/* 11-12: 결론은 소제목 아래(다른 영역과 같은 순서) */}
        <p className={`company-qualification-result is-${headline.status}`}>{headline.text}</p>
        <div className="review-row-body">
        {headline.count && <p className="company-review-note">{headline.count}</p>}
        <NoticeEligibilityConditions conditions={analysis.eligibilityConditions ?? []} groups={analysis.eligibilityGroups} onOpen={setOpened} originalUrl={notice.originalUrl} onOpenFiles={onOpenFiles} />
        {analysis.dataBasis === 'PUBLIC_ONLY' && <p className="company-review-note">공공 정보 기준</p>}
        </div>
      </section>
      </div>
      <section id="detail-records" className="company-task-review" aria-labelledby="company-records-title" data-reading-scene="과업 적합성">
        <header className="scene-head"><h3 id="company-records-title" className="notice-scene-title">과업 적합성</h3><span className="scene-answer">적합성 {review.taskFit}</span></header>
        {coverage && <p className="company-task-fit">{coverage}</p>}
        {!tasks.length && <p className="company-record-empty">{review.restricted ? '참가 제한 공고라 과업 비교를 하지 않았습니다.' : review.noCoreTasks ? '핵심 과업이 없는 공고라 과업 적합도를 판단하지 않았습니다.' : '표시할 과업별 검토 내용이 없습니다.'}</p>}
        {/* 11-12: 평가 기준과 같은 표(과업 | 우리 실적 근거). 8.2가 고른 '핵심 과업' 목록 — 공고 요약의 주요 과업(7.1)과는 다른 목록 */}
        {tasks.length > 0 && <table className="notice-evaluation-table company-task-table">
          <caption className="sr-only">핵심 과업별 우리 실적 근거</caption>
          <thead><tr><th scope="col">핵심 과업</th><th scope="col">판정</th><th scope="col">우리 실적 근거</th></tr></thead>
          <tbody>{tasks.map(task => {
            const sources = evidenceSourcesText(task.companyEvidence)
            // 11-12: 관련 실적 없음은 결과가 확실한 판단이라 진하게, 비교 불가는 아직 모르는 것이라 옅게(이유는 reason)
            const unknown = isNonComparable(task)
            return <tr key={task.requirementId} className={unknown ? 'is-noncomparable' : undefined}>
              <th scope="row" className={`notice-evaluation-item${task.title ? '' : ' is-missing'}`}>{task.title ? <NoticeTaskText text={task.title} label="과업명" /> : NO_TASK_TITLE}</th>
              {/* 11-12: 판정은 평가 기준의 배점처럼 한 열 */}
              <td className="company-task-judge" data-label="판정"><span className={`notice-evaluation-state${!unknown && task.relevance === 'DIRECT' ? ' is-confirmed' : !unknown && task.relevance === 'NO_EVIDENCE' ? ' is-absent' : ' is-neutral'}`}>{taskResultLabel(task)}</span></td>
              <td className="notice-evaluation-evidence" data-label="우리 실적 근거">
                {task.reason && <p className="notice-evaluation-why"><NoticeTaskText text={task.reason} label="실적 근거" /></p>}
                {sources && <p className="server-evidence-sources">{sources}</p>}
              </td>
            </tr>
          })}</tbody>
        </table>}
      </section>
      <section id="detail-evals" className="notice-detail-extra" data-reading-scene="평가 기준">
        <div className="scene-head"><h2 className="notice-scene-title">평가 기준</h2>{evaluations.groups.length > 0 && evaluations.total > 0 && <span className="scene-answer">합계 {evaluations.total}점{evaluations.incomplete && ' 이상'}</span>}</div>
        {/* 11-12 I안: 배점 숫자 아래 막대. 길이는 가장 큰 배점에 맞춤(합계 계산 없음), 색은 준비 상태 */}
        {evaluations.groups.length ? <table className="notice-evaluation-table">
          <caption className="sr-only">평가 항목별 배점과 회사 근거</caption>
          <thead><tr><th scope="col">평가 항목</th><th scope="col">배점</th><th scope="col">회사 근거</th></tr></thead>
          {evaluations.groups.map(group => <tbody key={group.head?.evaluationCriterionId ?? 'top'}>
            {/* 상위 항목(leaf=false)은 묶음 제목. 합계는 아래 leaf 배점만 */}
            {group.head && <tr className="notice-evaluation-group"><th scope="rowgroup" colSpan={3}>{group.head.title || NO_ITEM_TITLE}<span className="notice-evaluation-group-sum">{group.sum}점{group.incomplete && ' 이상'}</span></th></tr>}
            {group.items.map(item => {
              const sources = evidenceSourcesText(item.companyEvidence)
              const neutral = ['NOT_APPLICABLE', 'NOT_EVALUATED'].includes(item.preparationStatus)
              const summary = evaluationSummary(item, neutral)
              return <tr key={item.evaluationCriterionId} className={neutral ? 'is-neutral' : item.preparationStatus === 'COMPANY_INFO_REQUIRED' ? 'is-todo' : undefined}>
                <th scope="row" className={`notice-evaluation-item${item.title ? '' : ' is-missing'}`}>{item.title || NO_ITEM_TITLE}</th>
                <td className="notice-evaluation-points" data-label="배점">{typeof item.points === 'number' ? <>{item.points}<span>점</span>{maxPoints > 0 && <span className="notice-evaluation-bar" aria-hidden><i data-state={neutral ? 'none' : item.preparationStatus === 'READY' ? 'ready' : 'todo'} style={{ width: `${Math.max(0, item.points) / maxPoints * 100}%` }} /></span>}</> : <span aria-label="배점 미제공">–</span>}</td>
                <td className="notice-evaluation-evidence" data-label="회사 근거"><div className="notice-evaluation-evidence-summary">
                  <span className={`notice-evaluation-state ${item.preparationStatus === 'READY' ? 'is-confirmed' : ['NOT_APPLICABLE', 'NOT_EVALUATED'].includes(item.preparationStatus) ? 'is-neutral' : 'is-pending'}`}>{evaluationLabel(item.preparationStatus)}</span>
                </div>
                  {/* 본문은 요약 한 줄만(11-17). 판정 문구 전체·준비 서류·발급 위치·출처는 근거 상세보기 팝업에서 본다 */}
                  {summary && <p className="notice-evaluation-why">{summary}</p>}
                  {neutral && sources && <p className="server-evidence-sources">{sources}</p>}
                  {!neutral && <EvaluationEvidence item={item} />}
                </td>
              </tr>
            })}
          </tbody>)}
        </table> : <p className="notice-entry-empty">평가 기준 확인 전</p>}
      </section>
    </div>
    {opened && createPortal(<Modal title="자격 검토 내용" onClose={() => setOpened(null)}><div className="notice-condition-detail">
      <span className="notice-condition-status" data-attention={!opened.notApplicable && opened.status !== 'SATISFIED'}>{opened.notApplicable ? '해당 없음' : eligibilityLabel(opened.status)}</span><h3>{opened.requirement}</h3>
      <dl>{analysisValue(opened.requiredValue) && <div><dt>공고 조건</dt><dd>{analysisValue(opened.requiredValue)}</dd></div>}
        {analysisValue(opened.companyValue) && <div><dt>등록된 회사 정보</dt><dd>{analysisValue(opened.companyValue)}</dd></div>}
        {opened.reason && <div><dt>판정 설명</dt><dd>{opened.reason}</dd></div>}
        {opened.referenceDate && <div><dt>판정 기준일</dt><dd>{opened.referenceDate}</dd></div>}
      </dl>
    </div></Modal>, document.body)}
  </section>
}

const groupName = (group: string) => Object.hasOwn(GROUP_LABEL, group) ? GROUP_LABEL[group as keyof typeof GROUP_LABEL] : group === 'EXCLUDED_ELIGIBILITY' || group === 'EXCLUDED_TASK_FIT' ? '추천 제외' : '다른 판정'
const changeDate = (iso: string) => new Intl.DateTimeFormat('ko-KR', { timeZone: 'Asia/Seoul', month: 'long', day: 'numeric' }).format(new Date(iso))

const EVALUATION_STATUS: Record<string, string> = { READY: '근거 있음', PREPARATION_REQUIRED: '준비 필요', COMPANY_INFO_REQUIRED: '회사 정보 필요', SOURCE_REVIEW_REQUIRED: '원문 확인 필요', NOT_APPLICABLE: '해당 없음', NOT_EVALUATED: '검토 전' }
const evaluationLabel = (status: string) => Object.hasOwn(EVALUATION_STATUS, status) ? EVALUATION_STATUS[status] : '확인 필요'

/**
 * 근거 목록(본문 요약과 상세보기가 같이 쓴다): 근거마다 "이름 · 출처 · 기준일" 한 줄, 이름 없는 근거는 출처만.
 * 이름 있는 근거(특허명·과제명)를 앞에 둔다. 백엔드는 근거 ID 순이라 이름 있는 근거가 뒤로 밀릴 수 있다
 */
function evidenceEntries(item: AnalysisEvaluationItem): { lines: string[]; lead: string | null } {
  const named: string[] = [], unnamed: string[] = []
  let lead: string | null = null
  for (const source of item.companyEvidence ?? []) {
    const name = source.name?.trim()
    const line = name ? `${name} · ${evidenceSourceText(source)}` : evidenceSourceText(source)
    const list = name ? named : unnamed
    if (!list.includes(line)) list.push(line)
    if (name && !lead) lead = name
  }
  const lines = [...named, ...unnamed]
  return { lines, lead: lead ?? (unnamed[0]?.split(' · ')[0] ?? null) }
}

/**
 * 평가 항목 본문 요약 한 줄(11-17): 근거 있음은 대표 근거 이름(나머지는 상세보기 목록의 줄 수), 준비 필요는 준비할 서류의 첫 문장,
 * 그 밖은 서버 판정 문구(뒤에 붙은 근거 이름은 상세보기에 있으므로 뺀다). 자세한 내용은 근거 상세보기 팝업에서 본다.
 * 해당 없음·검토 전은 상세보기 팝업이 없으므로 서버 문구를 근거 이름까지 그대로 보인다.
 */
function evaluationSummary(item: AnalysisEvaluationItem, neutral: boolean): string | null {
  if (neutral) {
    const full = item.reason?.trim()
    return full && full !== '해당 없음' ? full : null
  }
  const evidence = item.companyEvidence ?? []
  if (item.preparationStatus === 'READY' && evidence.length) {
    // 나머지 개수는 상세보기 목록의 줄 수(이름·출처·기준일이 같은 근거는 한 줄)로 센다. 근거 건수가 아니라 자료 줄 수라 "개"로 쓴다
    const { lines, lead } = evidenceEntries(item)
    if (lead) return `근거: ${lead}${lines.length > 1 ? ` 외 자료 ${lines.length - 1}개` : ''}`
  }
  if (item.preparationStatus === 'PREPARATION_REQUIRED') {
    const hint = preparationHint(item.title)
    if (hint) return `준비할 것: ${hint.what.split('. ')[0].replace(/\.$/, '')}`
  }
  const reason = item.reason?.replace(/\s*근거:.*$/, '').trim()
  return reason && reason !== '해당 없음' ? reason : null
}

/** 평가 항목 근거 상세보기(11-17): 클릭하면 연결된 회사 근거, 부족하면 왜 부족한지와 보완할 점을 보여 준다(참가 자격 팝업과 같은 틀) */
function EvaluationEvidence({ item }: { item: AnalysisEvaluationItem }) {
  const evidence = item.companyEvidence ?? []
  const ready = item.preparationStatus === 'READY'
  const guide = Object.hasOwn(EVALUATION_GUIDE, item.preparationStatus) ? EVALUATION_GUIDE[item.preparationStatus] : null
  if (!ready && !guide && !evidence.length) return null
  // 상세보기는 근거를 전부 보인다(본문은 요약 한 줄). 길어지면 팝업 본문이 스크롤된다
  const entries = evidenceEntries(item).lines
  // 왜 부족한지: 서버 판정 문구를 먼저 쓴다(뒤에 붙은 근거 이름은 위 목록과 겹치므로 뺀다). 없을 때만 상태별 안내
  const serverWhy = item.reason?.replace(/\s*근거:.*$/, '').trim()
  const why = serverWhy && serverWhy !== '해당 없음' ? serverWhy : guide?.why
  const Icon = ready ? Check : CircleHelp
  return <NoticeReviewPopover label={item.title || NO_ITEM_TITLE} activation="click" className="qualification-action" trigger={<>근거 상세보기<ArrowUpRight size={13} aria-hidden /></>}>
    <p className={`qualification-popover-state ${ready ? 'is-met' : 'is-unresolved'}`}><Icon size={16} aria-hidden />{evaluationLabel(item.preparationStatus)}</p>
    <div className="qualification-comparison">
      <div className="qualification-company-evidence">
        <p className="notice-evidence-label">회사 근거</p>
        {/* 빈 배열은 근거가 없다는 뜻이 아니다. 백엔드는 상세 근거를 볼 수 없는 사용자에게 판정 상태와 관계없이 빈 배열을 준다 */}
        {entries.length ? <p>{entries.map(line => <span key={line} className="qualification-evidence-entry">{line}</span>)}</p>
          : <p>표시할 수 있는 상세 근거가 없습니다.</p>}
      </div>
      {ready && why && <div>
        <p className="notice-evidence-label">판정 설명</p>
        <p>{why}</p>
      </div>}
      {guide && <div>
        <p className="notice-evidence-label">왜 부족한가요</p>
        <p>{why}</p>
        <p className="notice-evidence-label">보완할 점</p>
        {item.preparationStatus === 'PREPARATION_REQUIRED' && preparationHint(item.title) ? <PreparationHintText title={item.title} /> : <p>{guide.todo}</p>}
        {item.preparationStatus !== 'SOURCE_REVIEW_REQUIRED' && <Link to="/company" className="qualification-action">회사 정보 보완<ArrowRight size={14} aria-hidden /></Link>}
      </div>}
    </div>
  </NoticeReviewPopover>
}

/** 준비 필요 항목의 준비물: "준비할 것"과 "발급·작성 위치"를 한 줄씩. 맞는 규칙이 없으면 그리지 않는다 */
function PreparationHintText({ title }: { title: string | null | undefined }) {
  const hint = preparationHint(title)
  if (!hint) return null
  return <>
    <p className="notice-evaluation-why">준비할 것: {hint.what}</p>
    <p className="notice-evaluation-why">발급·작성 위치: {hint.where}</p>
  </>
}
