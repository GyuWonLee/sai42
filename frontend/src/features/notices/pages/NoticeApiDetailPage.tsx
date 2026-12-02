import { Dropdown } from '../../../shared/ui/Dropdown'
import { ArrowLeft } from 'lucide-react'
import { useEffect, useRef, useState, type ReactNode, type RefObject } from 'react'
import { useLocation, useSearchParams } from 'react-router'
import { useNavigate } from '../../../shared/motion/NavigationMotion'
import { backLabel, lastPath } from '../../../shared/lib/navigation'
import { QA_EXAMPLES } from '../../chat/lib/noticeQuestions'
import NoticeSubmissionDetails from '../components/NoticeSubmissionDetails'
import { scheduleLabel } from '../components/NoticeSchedule'
import NoticeApiCompanyReview from '../components/NoticeApiCompanyReview'
import NoticeTaskText from '../components/NoticeTaskText'
import { displayTaskNames } from '../lib/noticeTaskText'
import { noticeJointContractFacts } from '../lib/noticeJointContract'
import NoticeDetailDeck from '../components/NoticeDetailDeck'
import NoticeDetailToolbar from '../components/NoticeDetailToolbar'
import AgencyIdentity from '../../../shared/brand/AgencyIdentity'
import NoticeDetailHeader, { NOTICE_DETAIL_TABS as DETAIL_TABS, type NoticeDetailTab as DetailTab } from '../components/NoticeDetailHeader'
import { useAssistantPage } from '../../chat/components/Assistant'
import { NoticeAmountText, NoticeQueryError, useNoticeGateway } from '../components/NoticeApiState'
import { nowMs, today } from '../lib/noticeFormat'
import { NOTICE_API_STATUS_LABEL as NOTICE_STATUS_LABEL, NoticeApiError, formatNoticeDate, noticeDeadlineLabel, publishedSummary, type NoticeApiDetail as Detail } from '../api/noticeApi'
import { noticePageHref } from '../api/noticeRuntime'
import { detailTabFrom } from '../lib/noticeDetailNavigation'
import ServerNoticeActions from '../components/ServerNoticeActions'
import ServerNoticeMemos from '../components/ServerNoticeMemos'
import NoticeFiles from '../components/NoticeFiles'
import { NoticePreNoticeLinks, preNoticeScheduleRows, useLinkedPreNotices } from '../components/NoticePreNotices'
import { NoticeReadRecorder } from '../components/NoticeReadState'
import NoticeServiceScope from '../components/NoticeServiceScope'
import type { NoticeAnalysisDetail } from '../api/noticeAnalysisApi'
import { useNoticeAnalysis } from '../hooks/useNoticeAnalysis'
import { validNoticeFitScore, type NoticeFitScoreValue } from '../lib/noticeFitScore'
import { analysisReview, eligibilityHeadline, isJudgedCondition } from '../lib/noticeReviewPresentation'
import { NoticeVerdictAnswer, type NoticeVerdict } from '../components/RecommendationMap'
import { Link } from '../../../shared/motion/NavigationMotion'
import { Button } from '../../../shared/ui/Button'
import { AnalysisNote, type Analysis } from '../model/noticeAnalysis'
import NoticeTopVerdict, { analyzeInTop } from '../components/NoticeTopVerdict'
import { serverAnalysisNote } from '../lib/serverAnalysisNote'
import '../styles/notice-detail.css'
import '../styles/notice-api.css'
import '../styles/notice-detail-cards.css'
import '../styles/notice-review.css'
import '../styles/notice-detail-tables.css'

/**
 * 공고 상세(11-11): 시연(dev:demo)과 서버 모두 이 화면 하나. 데이터는 같은 API 함수로 받고,
 * 시연이면 요청이 가짜 서버(demoNoticeServer)로 가서 예시 데이터가 API 응답 모양으로 온다
 */
export default function NoticeApiDetail({ noticeId }: { noticeId: string }) {
  const { gateway, preview } = useNoticeGateway()
  const [params, setParams] = useSearchParams()
  const scenario = params.get('scenario') ?? ''
  const reviewPreview = preview && scenario.startsWith('review-')
  const root = useRef<HTMLDivElement>(null)
  const [attempt, retry] = useState(0)
  const [result, setResult] = useState<{ id: string; data: Detail | null; example: NoticeAnalysisDetail | null; score: NoticeFitScoreValue | null; error: Error | null }>({ id: noticeId, data: null, example: null, score: null, error: null })
  const navigate = useNavigate()
  // 돌아가기: 홈 · 자료함 등에서 왔으면 그곳으로, 아니면 전체 공고
  const { key: entryKey } = useLocation()
  const [from] = useState<string>(() => window.history.state?.noticeFrom ?? (lastPath().startsWith('/notices/') ? '' : lastPath()))
  useEffect(() => {
    window.history.replaceState({ ...window.history.state, noticeFrom: from }, '')
  }, [entryKey, from])
  useEffect(() => {
    const controller = new AbortController()
    let active = true
    setResult({ id: noticeId, data: null, example: null, score: null, error: null })
    gateway.detail(noticeId, controller.signal).then(async data => {
      const unit = data.applicationUnits[0]
      const fixture = reviewPreview && import.meta.env.DEV ? await import('../data/noticeReviewPreview') : null
      const example = fixture?.createReviewPreview(scenario, unit?.applicationUnitId ?? data.noticeId, unit?.currentVersionId ?? data.currentVersionId) ?? null
      const score = fixture?.createReviewScorePreview(scenario) ?? null
      if (active) setResult({ id: noticeId, data, example, score, error: null })
    }).catch(error => {
      if (active) setResult({ id: noticeId, data: null, example: null, score: null, error: error instanceof NoticeApiError ? error : new NoticeApiError(0) })
    })
    return () => { active = false; controller.abort() }
  }, [gateway, noticeId, attempt, reviewPreview, scenario])
  const data = result.id === noticeId ? result.data : null
  const error = result.id === noticeId ? result.error : null
  // 대화 기능은 공고 ID만 넘긴다. 답을 낼 수 있는지는 대화 쪽이 정한다
  useAssistantPage({ key: `notice-${noticeId}`, label: data?.title ? `공고 · ${data.title}` : '공고 상세', noticeId, noticeTitle: data?.title ?? '공고 대화', suggestions: [...QA_EXAMPLES, '이 공고를 준비하려면 무엇부터 해야 합니까?'], ...(preview ? { disabledReason: '예시 공고는 서버 대화와 연결되지 않습니다' } : {}) })
  // 11-11: 맨 위 공고명 옆 판정은 분석 상태를 아는 본문(NoticeApiContent)이 채운다
  const toolbar = (verdict?: ReactNode) => <NoticeDetailToolbar verdict={verdict} title={data ? data.title?.trim() || '공고명 확인 필요' : '공고 상세'} preview={preview}
      controls={reviewPreview ? <div className="notice-review-preview-select"><span>예시 데이터</span><Dropdown label="검토 예시 선택" value={scenario} options={[['review-priority', '우선 검토'], ['review-groups', '참가 자격 묶음'], ['review-info', '회사 정보 확인 필요'], ['review-correction', '정정 대기'], ['review-public', '공공 정보 기준'], ['review-no-tasks', '핵심 과업 없음'], ['review-before', '분석 전']].map(([value, label]) => ({ value, label }))} onChange={value => { const next = new URLSearchParams(params); next.set('scenario', value); setParams(next, { replace: true, preventScrollReset: true }) }} /></div>
        // 11-11 B안: 저장 · 숨기기 · 참여 준비는 맨 위 공고명 줄에(모든 탭에서 보이게)
        : data && !preview && <ServerNoticeActions noticeId={data.noticeId} notice={data} />}
      showTitle={!!data /* 11-10: 공고 요약에서도 맨 위에 공고명 */} back={
      <button type="button" className="notice-api-back" onClick={() => from && backLabel(from) ? navigate(-1) : navigate(noticePageHref('/notices', params))}><ArrowLeft size={16} aria-hidden />{from && backLabel(from) || '전체 공고'}</button>
    } />
  return <div ref={root} className="workspace-page notice-detail-design notice-api-detail notice-card-page mx-auto max-w-6xl">
    {!data && toolbar()}
    {error ? <NoticeQueryError error={error} retry={() => retry(value => value + 1)} /> : data ? <NoticeApiContent key={`${noticeId}:${data.currentVersionId}:${scenario}`} notice={data} root={root} preview={preview} example={result.example} score={result.score} toolbar={toolbar} /> : <div role="status" className="notice-api-state">공고를 불러오는 중</div>}
  </div>
}

function NoticeApiContent({ notice: n, root, preview, example, score, toolbar }: { notice: Detail; root: RefObject<HTMLDivElement | null>; preview: boolean; example: NoticeAnalysisDetail | null; score: NoticeFitScoreValue | null; toolbar: (verdict?: ReactNode) => ReactNode }) {
  const [params, setParams] = useSearchParams()
  const analysisModel = useNoticeAnalysis(n, preview, example)
  const linked = useLinkedPreNotices(n.noticeId)
  // 11-11: 예시 공고와 같은 탭 이름 · 순서(전체 요약 / 공고 요약 / 참가 조건 / 원문·첨부 / 팀 메모). 서버 미리보기에는 메모 API가 없어 메모 탭만 뺀다
  // 11-16: 팀 메모 옆에 메모 수(메모 목록 응답의 건수)
  const [memoCount, setMemoCount] = useState<number | null>(null)
  const tabs = preview ? DETAIL_TABS.filter(tab => tab.value !== 'memos') : DETAIL_TABS.map(tab => tab.value === 'memos' ? { ...tab, count: memoCount ?? undefined } : tab)
  const requestedTab = detailTabFrom(params.get('tab'))
  const activeTab = preview && requestedTab === 'memos' ? 'summary' : requestedTab
  // 11-12: 전체 요약에서 누른 칸은 그 탭의 해당 자리(id)로 바로 넘긴다
  const [reveal, setReveal] = useState<string | null>(null)
  function selectTab(tab: DetailTab, revealId?: string) {
    setReveal(revealId ?? null)
    if (tab === activeTab) return
    setParams(current => {
      const next = new URLSearchParams(current)
      if (tab === 'summary') next.delete('tab')
      else next.set('tab', tab)
      return next
    }, { replace: true, preventScrollReset: true })
  }
  const deadline = n.representativeDeadline
  // 적합도: 시연 · 미리보기는 따로 받은 값, 서버는 8.2 recommendation.score
  const reviewed = analysisModel.analysis && analysisReview(analysisModel.analysis)
  const serverScore = analysisModel.analysis?.recommendation?.score
  const visibleScore = !reviewed ? null : validNoticeFitScore(score) ? score : validNoticeFitScore(serverScore) ? serverScore : null
  const serverNote = preview ? null : serverAnalysisNote(analysisModel)
  const topState = serverNote
  const topGroup = reviewed ? analysisModel.analysis?.recommendation?.group ?? null : null
  // 머리(11-11): 기관 로고 · 공고명은 그대로, 아래 칸 = 추정가격 · 마감(D-n). 발주기관은 로고 줄에 있어 칸에서는 뺀다.
  // 공고 상태는 '진행 중'이 아닐 때만 마감 칸에 붙인다. 판정 · 적합도는 참가 조건 탭의 '추천 결과'에
  const deadlineAt = deadline?.at ? Date.parse(deadline.at) : NaN
  const daysLeft = Number.isNaN(deadlineAt) ? null : Math.floor((deadlineAt - today().getTime()) / 86_400_000)
  const overviewHeader = <><NoticeDetailHeader title={n.title || '공고명 확인 필요'} lead={/* 11-12: 한 줄 요약(oneLineSummary). 없을 때만 사업 목적으로 대신 */ publishedSummary(n) || n.basicSummary?.purpose?.trim()} identity={<>
      {n.organization ? <div className="notice-detail-issuer"><AgencyIdentity name={n.organization} size="compact" /></div> : <span className="notice-api-missing">발주기관 확인 필요</span>}
      {n.corrected === true && !n.schedules.some(s => s.raw?.includes('정정')) && <span className="notice-id-line">정정 공고</span>}
    </>}
    facts={null} />
    <NoticeReadRecorder noticeId={n.noticeId} versionId={n.currentVersionId} disabled={preview} /></>
  // 11-12: 금액 · 마감 칸은 전체 요약의 근거 줄(자격 · 과업 옆)로 옮긴다
  const noticeFacts = <>
      <div><dt>추정가격</dt><dd><NoticeAmountText amount={n.amount} /></dd></div>
      {/* 11-12: 진행 중이고 남은 날이 있으면 D-n을 크게, 날짜 · 시간은 아래 작게 */}
      <div><dt>{noticeDeadlineLabel(deadline)}{deadline?.provisional && ' · 잠정'}</dt>{n.status === 'OPEN' && daysLeft !== null && daysLeft >= 0
        ? <dd className="notice-api-date is-dday"><span className="notice-facts-dday-big">{daysLeft === 0 ? '오늘 마감' : `D-${daysLeft}`}</span><span className="notice-facts-date-small">{formatNoticeDate(deadline?.at ?? null)}{deadline?.provisional && ' · 잠정'}</span></dd>
        : <dd className={`notice-api-date${!deadline ? ' is-missing' : ''}`}>{formatNoticeDate(deadline?.at ?? null)}{n.status !== 'OPEN' && <em className="notice-facts-state" data-state={n.status}>{NOTICE_STATUS_LABEL[n.status]}</em>}</dd>}</div>
  </>
  return <>{toolbar(<NoticeTopVerdict group={topGroup} state={topState} onOpen={() => selectTab('restrictions')} />)}<NoticeDetailDeck tabs={tabs} active={activeTab} onChange={tab => selectTab(tab)} revealId={reveal} root={root}
    slidePages rememberReadingPage overviewHeader={overviewHeader} panels={{
      summary: <ApiOverallSummary model={analysisModel} score={visibleScore} onOpen={selectTab} noticeFacts={noticeFacts} status={n.status} scope={n.serviceScope} analyze={topState} />,
      // 11-12: 공고 요약 스타일은 '.notice-card-summary' 안에서 걸린다. 전체 요약이 첫 탭이 된 뒤에도 같은 모양이 되게 감싼다
      overview: <div className="notice-card-summary is-overview">
        <ApiNoticeSummary notice={n} />
        <NoticeServiceScope scope={n.serviceScope} detailed />
        <ApiBasicInfo notice={n} />
        <ApiSchedule notice={n} extra={preNoticeScheduleRows(linked)} />
      </div>,
      restrictions: <>{/* 11-12: 분석 결과가 있을 때만 위 안내 상자(없으면 '추천 결과' 자리가 같은 상태를 말한다) */}{reviewed && serverNote && !analyzeInTop(serverNote) && <AnalysisNote analysis={serverNote} qualCount={analysisModel.analysis?.eligibilityConditions?.filter(isJudgedCondition).length ?? 0} />}<NoticeApiCompanyReview onOpenFiles={() => selectTab('files')} notice={n} model={analysisModel} score={visibleScore} /></>,
      files: <>
        <NoticeFiles notice={n} preview={preview} />
        <NoticeSubmissionDetails items={analysisModel.analysis?.submissionItems} />
        <NoticePreNoticeLinks linked={linked} />
      </>,
      memos: preview ? null : <ServerNoticeMemos noticeId={n.noticeId} onCount={setMemoCount} />,
    }} /></>
}

/**
 * 전체 요약(11-11): 공고 상세 첫 장. 무슨 사업인지 한 문장 + 참가 조건 탭의 결론만 모은다.
 * 값은 7.1 · 8.2에 있는 것만 쓴다(점수 합계 · 유사 실적 건수처럼 응답에 없는 값은 넣지 않음)
 */
function ApiOverallSummary({ model, score, onOpen, noticeFacts, status, scope, analyze }: { model: ReturnType<typeof useNoticeAnalysis>; score: NoticeFitScoreValue | null; onOpen: (tab: DetailTab, revealId?: string) => void; noticeFacts: ReactNode; status: Detail['status']; scope: Detail['serviceScope']; analyze?: Analysis | null }) {
  const cancelled = status === 'CANCELLED', closed = status === 'CLOSED'
  const analysis = model.analysis
  const analysisPending = analyze?.job === 'QUEUED' || analyze?.job === 'PROCESSING'
  const showAnalysisStatus = !!analyze && !cancelled && (analyze.kind === 'failed' || analysisPending)
  const review = analysis && analysisReview(analysis)
  const r = analysis?.recommendation
  const headline = analysis ? eligibilityHeadline(analysis) : null
  const verdict: NoticeVerdict | null = review && r ? {
    group: (r.group ?? 'ENRICHMENT_REQUIRED') as NoticeVerdict['group'], score, representativeReason: review.reason,
    needsCompanyInput: r.eligibilityStatus === 'COMPANY_INFO_REQUIRED', needsSourceReview: r.eligibilityStatus === 'SOURCE_REVIEW_REQUIRED',
    dataBasis: analysis?.dataBasis ?? 'COMPANY_SHARED',
  } : null
  return <section id="detail-overall" className="notice-overall" aria-labelledby="notice-overall-title" data-reading-scene="전체 요약">
    <h2 id="notice-overall-title" className="sr-only">전체 요약</h2>
    {/* 11-12: 판정 위 짧은 알림 줄(정정 확인 중 · 결과 다시 확인 중 · 서비스 범위) */}
    {(() => {
      const notes: string[] = []
      if (!cancelled && analysis?.pendingNoticeCorrection) notes.push(`정정 공고 확인 중${analysis.pendingNoticeCorrection.order ? ` · ${analysis.pendingNoticeCorrection.order}차` : ''} · 지금 결과는 정정 전 공고 기준입니다.`)
      else if (verdict && review && !showAnalysisStatus && (model.stale || analysis?.currentValidity === 'REVIEW_REQUIRED')) notes.push('공고가 바뀌어 검토 결과를 다시 확인하고 있습니다.')
      if (scope?.status === 'OUT_OF_SERVICE_SCOPE') notes.push(`서비스 범위 밖 공고${scope.reason ? ` · ${scope.reason}` : ''}`)
      else if (scope?.status === 'REVIEW_REQUIRED') notes.push(`서비스 범위 확인 필요${scope.reason ? ` · ${scope.reason}` : ''}`)
      return notes.length ? <ul className="notice-overall-notes">{notes.map(note => <li key={note}>{note}</li>)}</ul> : null
    })()}
    {/* 11-12: 결론 → 이유 → 근거. 판정과 이유를 맨 위 한 덩어리로, 자격 · 과업 · 금액 · 마감은 아래 한 줄 */}
    {/* 11-12: 취소된 공고는 판정 자리에 바로 알린다(상자 없이 판정과 같은 모양) */}
    {showAnalysisStatus && <AnalysisNote analysis={analyze} qualCount={analysis?.eligibilityConditions?.length ?? 0} />}
    {cancelled ? <div className="notice-overall-verdict is-cancelled" role="status">
      <p className="notice-overall-headline">취소된 공고</p>
      <p className="notice-overall-reason">신규 분석과 참여 준비가 제한됩니다.</p>
    </div> : closed ? <div className="notice-overall-verdict is-closed" role="status">
      <p className="notice-overall-headline">마감된 공고</p>
      <p className="notice-overall-reason">입찰서 제출 마감이 지났습니다.</p>
    </div> : verdict && review && r?.group?.startsWith('EXCLUDED') ? <div className="notice-overall-verdict is-excluded" data-group={r.group}>
      {/* 추천에서 빠진 공고: 그룹 이름(참여 자격 제한 · 과업 연관성 낮음)을 판정 자리에 */}
      <p className="notice-overall-headline">{review.group}</p>
      {review.reason && <p className="notice-overall-reason">{review.reason}</p>}
    </div> : verdict && review ? <div className="notice-overall-verdict">
      <p className="notice-overall-headline"><NoticeVerdictAnswer verdict={verdict} /></p>
      {review.reason && <p className="notice-overall-reason">{review.reason}</p>}
      {analysis?.dataBasis === 'PUBLIC_ONLY' && <p className="notice-overall-basis">공개 정보 기준 결과입니다.</p>}
      {(verdict.needsCompanyInput || verdict.needsSourceReview) && <p className="notice-overall-todos">
        {verdict.needsCompanyInput && <Link to="/company">회사 정보 채우기</Link>}
        {verdict.needsSourceReview && <button type="button" onClick={() => onOpen('files')}>원문에서 조건 확인</button>}
      </p>}
    </div> : showAnalysisStatus ? null
      : <p className="notice-overall-empty" role="status">{model.loading ? '분석 결과를 불러오는 중입니다.' : !model.available ? '회사 연결 후 우리 회사 기준 결과를 볼 수 있습니다.' : '아직 우리 회사 기준으로 분석하지 않은 공고입니다.'}{analyze?.kind === 'none' && analyze.canRequest && <Button variant="line" size="sm" className="notice-overall-analyze" disabled={analyze.submitting} onClick={analyze.request}>분석하기</Button>}</p>}
    <dl className={`notice-overview-facts notice-overall-facts${verdict && review ? '' : ' is-notice-only'}`}>
      {verdict && review && <>
        {/* 누르면 참가 조건 탭의 해당 자리로. 평소엔 그대로, 마우스를 올리면 밑줄 · 옅은 배경 */}
        {headline && <div className="notice-overall-jump"><dt>참가 자격</dt><dd>
          <button type="button" onClick={() => onOpen('restrictions', 'detail-quals')}>
            <span className="sr-only">참가 자격 </span><span className={`notice-overall-answer is-${headline.status}`}>{headline.text}</span>
            {headline.count && <span className="notice-overall-meta"> {headline.count}</span>}
            <span className="sr-only"> · 판정 상세에서 보기</span>
          </button>
        </dd></div>}
        <div className="notice-overall-jump"><dt>과업</dt><dd><button type="button" onClick={() => onOpen('restrictions', 'detail-records')} aria-label={`과업 적합성 ${review.taskFit} · 과업 적합성에서 보기`}><span className="notice-overall-answer">적합성 {review.taskFit}</span>{review.total != null && review.comparable != null && <span className="notice-overall-meta">핵심 과업 {review.total}개 중 {review.comparable}개 실적 근거 있음{!!review.nonComparable && ` · ${review.nonComparable}개 비교 불가`}</span>}</button></dd></div>
      </>}
      {noticeFacts}
    </dl>
  </section>
}

/** 주요 과업(공고 요약 탭 첫 장) */
function ApiNoticeSummary({ notice: n }: { notice: Detail }) {
  // 11-12: 사업 목적 다시(사용자 요청). basicSummary.purpose, 비었을 때만 한 줄 요약으로 대신. 둘 다 없으면 칸을 숨긴다
  const purpose = n.basicSummary?.purpose?.trim() || publishedSummary(n)
  const tasks = displayTaskNames(n.basicSummary?.majorTasks)
  if (!purpose && !tasks.length) return null
  return <section id="detail-scope" className="notice-rfp-summary" aria-labelledby="notice-rfp-title" data-reading-scene="사업 개요 · 주요 과업">
    <h2 id="notice-rfp-title" className="sr-only">사업 내용 요약</h2>
    <div className={`notice-business-summary${!purpose || !tasks.length ? ' is-single' : ''}`}>
      {purpose && <section aria-labelledby="notice-purpose-title">
        <h3 id="notice-purpose-title" className="notice-scene-title">사업 개요</h3>
        <p className="notice-purpose"><span className="notice-purpose-lead">{purpose}</span></p>
      </section>}
      {tasks.length > 0 && <section aria-labelledby="notice-tasks-title">
        <h3 id="notice-tasks-title" className="notice-scene-title">주요 과업</h3>
        <ol className="notice-summary-tasks is-numbered">{tasks.map((task, index) => <li key={`${index}:${task}`}><span className="notice-task-no" aria-hidden>{index + 1}</span><NoticeTaskText text={task} label="주요 과업" /></li>)}</ol>
      </section>}
    </div>
  </section>
}

/** 기본 정보: 예시 공고의 NoticeBasicInfo와 같은 칸 모양. 서버가 주는 값만, 없으면 '확인 전' */
function ApiBasicInfo({ notice: n }: { notice: Detail }) {
  const joint = noticeJointContractFacts(n.jointContract)
  const method = joint.find(fact => fact.label === '공동수급 방식')?.value
  const base = n.baseAmounts?.find(item => item.amount)
  // 11-11: 상자 · 3열 칸 대신 '이름 — 값' 목록. 값이 있는 줄을 앞에, '확인 전' 줄은 그 뒤에 흐리게(같은 줄 모양), 공고번호는 맨 뒤
  const rows: { label: string; value: ReactNode }[] = [
    { label: '계약 방법', value: n.basicSummary?.contractMethod?.trim() },
    { label: '공동수급', value: method && <span className="whitespace-pre-wrap">{method}</span> },
    ...joint.filter(fact => fact.label !== '공동수급 방식').map(fact => ({ label: fact.label, value: fact.value })),
    { label: '제출 방식', value: n.basicSummary?.submissionMethod?.trim() },
    { label: '기초금액', value: base ? <NoticeAmountText amount={base.amount} /> : null },
  ]
  const id = rows.pop()!
  const ordered = [...rows.filter(row => row.value), ...rows.filter(row => !row.value), id]
  return <section className="notice-basic-info" aria-labelledby="notice-basic-title" data-reading-scene="계약·입찰 방식">
    <h2 id="notice-basic-title" className="notice-scene-title">계약·입찰 방식</h2>
    <dl className="notice-basic-list">
      {ordered.map(row => <div key={row.label} className={row.value ? undefined : 'is-missing'}><dt>{row.label}</dt><dd>{row.value || '확인 전'}</dd></div>)}
    </dl>
  </section>
}

const scheduleDate = (value: string) => new Intl.DateTimeFormat('ko-KR', { timeZone: 'Asia/Seoul', month: 'long', day: 'numeric', hour: '2-digit', minute: '2-digit', hour12: false }).format(new Date(value))

/** 공고 일정(11-11): 세로 타임라인. 지난 일정은 흐리게, 다음 일정은 진하게, 마감은 빨강 + D-n */
function ApiSchedule({ notice: n, extra }: { notice: Detail; extra: { key: string; at: string; label: string }[] }) {
  // 시연은 고정된 오늘(noticeFormat.today), 서버 화면은 지금 시각
  const now = nowMs(), midnight = today().getTime()
  // 11-12: 앞 단계(발주계획 · 사전규격) 날짜 줄을 공고 일정 앞에 더한다. 날짜 순으로, 공고 일정끼리는 서버 순서 그대로
  const timeOf = (row: { at: string | null }) => row.at ? Date.parse(row.at) : NaN
  const rows = n.schedules.map((schedule, index) => {
    const at = schedule.endsAt ?? schedule.startsAt
    return { key: schedule.itemId || String(index), at, deadline: schedule.role === 'DEADLINE_CANDIDATE', label: `${schedule.type === 'OTHER' && schedule.raw ? schedule.raw : scheduleLabel(schedule)}${!at && schedule.raw && schedule.type !== 'OTHER' ? ` · ${schedule.raw}` : ''}` }
  })
  for (const row of [...extra].sort((a, b) => Date.parse(a.at) - Date.parse(b.at))) {
    const index = rows.findIndex(other => timeOf(other) > Date.parse(row.at))
    rows.splice(index < 0 ? rows.length : index, 0, { ...row, deadline: false })
  }
  const nextIndex = rows.findIndex(row => timeOf(row) >= now)
  return <section id="detail-schedule" className="notice-detail-extra" data-reading-scene="일정">
    <h2 className="notice-scene-title">일정</h2>
    {rows.length ? <ol className="notice-schedule-list notice-timeline has-time">{rows.map((row, index) => {
      const time = timeOf(row)
      const state = Number.isNaN(time) ? 'unknown' : time < now ? 'past' : index === nextIndex ? 'next' : 'later'
      const days = !Number.isNaN(time) && time >= now ? Math.floor((time - midnight) / 86_400_000) : null
      return <li key={row.key} data-state={state} className={row.deadline ? 'is-deadline' : undefined}>
        <span className={row.deadline ? 'is-urgent' : ''}>{row.at ? <time dateTime={row.at}>{scheduleDate(row.at)}</time> : '확인 필요'}</span>
        <i className="notice-timeline-node" aria-hidden />
        <p>{row.label}
          {row.deadline && days !== null && <em className="notice-timeline-dday">{days === 0 ? '오늘 마감' : `D-${days}`}</em>}
          {state === 'past' && <span className="sr-only"> (지난 일정)</span>}</p>
      </li>
    })}</ol> : <p className="notice-entry-empty">세부 일정이 제공되지 않았습니다. 대표 마감과 원문을 확인해 주세요.</p>}
  </section>
}
