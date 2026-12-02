import { itemPageRanges } from '../../../shared/lib/pageRanges'
import { useCardCorrection } from '../../notices/components/PendingCorrectionNote'
import { Navigate, useSearchParams } from 'react-router'
import { companyIdOf } from '../../../shared/api/companyScope'
import { exampleCompanyQuestions, useInterestNotices, useTodoNotices } from '../api/homeSources'
import { REQUIRED_TAB, requiredName, useRequiredInformation, type RequiredInformation, type RequiredNoticeRef } from '../../company/api/requiredInformationApi'
import { docTodoName, useAcceptDocTodo, useDocumentTodos, type DocTodo } from '../../documents/model/useDocumentTodos'
import { AnimatePresence } from 'motion/react'
import { ArrowRight, Bookmark, ChevronLeft, ChevronRight, ListFilter } from 'lucide-react'
import { useEffect, useLayoutEffect, useRef, useState, type CSSProperties, type ReactNode } from 'react'
import { Link, useNavigate } from '../../../shared/motion/NavigationMotion'
import Modal from '../../../shared/ui/Modal'
import { useAssistantPage } from '../../chat/components/Assistant'
import { InterestPicker } from '../../company/components/CompanyInterests'
import { QUESTIONS, RECORD_FIELDS, type Notice, type TaskId } from '../../notices/data/notices'
import { EXTRA_PENDING, SW_INDUSTRY_REGISTERED } from '../../company/data/company'
import type { Answer } from '../../chat/model/conversation'
import { daysLeft, dday, isUrgent } from '../../notices/lib/noticeFormat'
import { useStore } from '../../../app/store'
import { useAccess } from '../../auth/components/CompanyAccess'
import { customNotices, fieldSuggestion, GROUP_LABEL, recommendationGroup, recommendationRecords, visibleHomeNotices, type RecommendationGroup } from '../../notices/lib/recommendations'
import { showToast } from '../../../shared/ui/Toast'
import { canShowEvidence } from '../../notices/lib/evidenceAccess'
import { analysisAction, analysisLabel, useAnalysis, useShownNotices } from '../../notices/model/noticeAnalysis'
import { taskFitOf } from '../../notices/lib/taskFit'
import { noticeDetailPath } from '../../notices/lib/noticeDetailPath'
import { fitScore } from '../../notices/lib/fitScore'
import { CardBody, CompactCardBody, InterestCardBody, type CardData, type CardVariant } from '../components/FeaturedCardVariants'
import HomeSceneDeck, { homeSceneFrom, type HomeScene } from '../components/HomeSceneDeck'
import { useHomeViewport } from '../lib/homeViewport'
import { forcedRecommendationState, isWaitingReason, recommendationEmptyReason, usePollWhilePreparing, type RecommendationAnalysisState, type RecommendationEmptyReason } from '../lib/recommendationState'
import { useProfileSyncing, useServerRecommendations } from '../lib/serverRecommendations'
import ApiProblem from '../../../shared/ui/ApiProblem'
import '../styles/home-featured.css'

/*
 * 홈: 추천 카드와 탐색 카드를 고정된 화면에서 전환한다. 진행 중인 작업은 참여 준비에서 이어 간다.
 * 첫 화면은 큰 추천 카드 세 장, 나머지는 화면 크기에 맞춘 작은 카드 묶음으로 넘긴다.
 * 맞춤 공고와 전체 공고는 같은 상세 경로로 이동한다.
 * 필요한 회사 정보는 공고 상세에서 받는다. 공고는 사용자 조작으로만 전환한다.
 */
type Filter = 'qualified' | 'check'
const FILTERS: Filter[] = ['qualified', 'check']
const matchesQualification = (notice: Notice, filter: Filter | 'all') => filter === 'all' || (filter === 'qualified' ? notice.status === 'active' || notice.status === 'conditional' : notice.status === filter)

export default function Home() {
  const { user, fields, hidden, seen, markJudged } = useStore()
  const { status: accessStatus } = useAccess()
  // 11-11: 화면은 하나, 데이터만 다르다. 맞춤 공고는 추천 목록 API(8.1). 시연이면 요청이 가짜 서버로 가서 예시 공고가 같은 모양으로 온다
  const recoCompany = accessStatus === 'verified' || accessStatus === 'candidate' ? companyIdOf(user) : null
  const reco = useServerRecommendations(recoCompany)
  const sync = useProfileSyncing(recoCompany)
  const all = reco.notices
  const shownAll = useShownNotices(all)
  const notices = visibleHomeNotices(shownAll, hidden)
  const [params, setParams] = useSearchParams()
  const selectedId = params.get('notice')
  const selected = selectedId ? all.find(n => n.id === selectedId) : undefined
  const scene = homeSceneFrom(params)
  const changeScene = (view: HomeScene) => {
    const next = new URLSearchParams(params)
    next.set('view', view)
    setParams(next, { replace: true, preventScrollReset: true, viewTransition: false })
  }
  useAssistantPage(selected ? null : { key: 'home', label: '맞춤 공고', suggestions: ['오늘 먼저 볼 공고는 무엇입니까?', '마감이 급한 공고를 알려 주십시오', '어떤 정보를 더 확인해야 합니까?'] })
  const capacity = useHomeViewport()
  const interestFit = useInterestListFit(scene === 'interests', capacity.interests)
  const perPage = scene === 'recommended' ? capacity.featured : scene === 'interests' ? interestFit ?? capacity.interestList : capacity.collection
  const [collectionPages, setCollectionPages] = useState({ recommended: 1, interests: 1 })
  const requestedFilter = params.get('filter')
  const rawFilter = requestedFilter === 'active' || requestedFilter === 'conditional' ? 'qualified' : requestedFilter
  const filter = FILTERS.includes(rawFilter as Filter) ? rawFilter as Filter : 'all'
  const interests = fields.filter(f => user?.example === false || !RECORD_FIELDS.includes(f))
  // 추천은 받은 순서 그대로(정렬은 서버가 한다)
  const pool = notices.filter(n => recommendationGroup(n) !== 'EXCLUDED')
  const poolKey = pool.map(n => n.id).join(',')
  useEffect(() => { if (poolKey) markJudged(poolKey.split(',')) }, [poolKey]) // eslint-disable-line react-hooks/exhaustive-deps
  // 11-10 BE3: 추천 목록이 빈 이유(8.1 analysisState + BE1 profileSync). 서버 연결 전이라 시연은 관심 분야 유무 · 그룹 ④ 수로, ?reco=로 다섯 상태를 바로 본다
  const forcedReco = forcedRecommendationState(params.get('reco'))
  const needsInfo = pool.filter(n => recommendationGroup(n) === 'ENRICHMENT_REQUIRED').length
  // 서버: 8.1 analysisState(대기 · 실행 수, 관심 분야 설정 여부). 시연: 관심 분야 유무
  const recoState: RecommendationAnalysisState = forcedReco ?? { ...(reco.progress ?? { queued: 0, processing: 0, interestConfigured: interests.length > 0 }), profileSyncing: sync.syncing, needsInfo }
  // 정보 부족(④)은 공고가 있으니 '먼저 볼 공고'만 비고 전체 맞춤 공고는 그대로 보여 준다
  const recoEmpty = forcedReco ? !forcedReco.needsInfo : pool.length === 0
  const featuredEmpty = recoEmpty || !!forcedReco || pickFeatured(pool).length === 0
  const recoLoading = !!recoCompany && !forcedReco && (!reco.loaded || !sync.loaded)
  const recoReason = recoLoading ? null : recoEmpty ? recommendationEmptyReason({ ...recoState, needsInfo: 0 }) : featuredEmpty && recoState.needsInfo ? 'needs-info' : null
  // 수집 중 · 추천 준비 중이면 20초마다 다시 부른다. 시연에서는 한 번 다시 부르면 끝난 것으로 본다(서버 연결 뒤에는 6.10 · 8.1 다시 조회)
  usePollWhilePreparing(isWaitingReason(recoReason), () => {
    if (!forcedReco) { reco.reload(); sync.reload(); return }
    const next = new URLSearchParams(params)
    next.delete('reco')
    setParams(next, { replace: true, preventScrollReset: true, viewTransition: false })
  })
  const featured = featuredEmpty ? [] : pickFeatured(pool)
  // 관심 분야가 없으면 세 화면 모두 같은 안내(11-11 사용자). 관심 분야 화면은 판정과 상관없이 분야 유무만 본다
  const emptyReason: RecommendationEmptyReason | null = scene === 'interests' ? (recoState.interestConfigured && interests.length ? null : 'no-interest') : recoReason && (scene === 'recommended' || (scene === 'all' && recoEmpty)) ? recoReason : null
  const featuredIds = featured.map(n => n.id)
  const { livePool, todo } = useCompanyTodos()
  const unreadOnly = params.get('unread') === '1'
  const detail = readDetail(params)
  const counted = (unreadOnly ? pool.filter(n => !seen.includes(n.id) || n.id === selectedId) : pool).filter(n => matchDetail(n, detail))
  const list = recoEmpty ? [] : counted.filter(n => matchesQualification(n, filter))
  const applyDetail = (value: DetailValue) => {
    const next = new URLSearchParams(params)
    writeDetail(next, value)
    if (value.qualification === 'all') next.delete('filter')
    else next.set('filter', value.qualification)
    if (value.unread) next.set('unread', '1')
    else next.delete('unread')
    next.delete('page')
    setParams(next, { replace: true, preventScrollReset: true, viewTransition: false })
  }
  const resetFilters = () => {
    const next = new URLSearchParams(params)
    next.delete('filter'); next.delete('unread'); next.delete('page')
    writeDetail(next, EMPTY_DETAIL)
    setParams(next, { replace: true, preventScrollReset: true, viewTransition: false })
  }
  // 11-10 관심 분야: 분야별 묶음 · 캐러셀을 없애고 마감이 가까운 순(D-day)으로 한 목록. 카드마다 어느 관심 분야인지 작은 이름표
  const fieldOf = (n: Notice) => interests.find(f => n.tags.includes(f)) ?? ''
  // 시연 데이터(11-09, 개발 · 시연 모드에서만): 고른 관심 분야마다 정해 둔 개수(5 · 1 · 0 · 3 · 2건 차례로)가 되도록 다른 공고를 분야만 바꿔 채운다.
  // 한 목록에 섞이므로 채우는 공고는 분야끼리 겹치지 않게 차례로 뽑는다. 서버 공고를 쓰면 채우지 않는다
  const interestAll = visibleHomeNotices(useInterestNotices(interests, all), hidden)
  // 11-10 C안: 위 분야 고르기 줄(전체 · 분야별 건수). 고른 분야만 보여도 순서는 마감 순 그대로
  // 11-10: 분야를 여러 개 고를 수 있음(사용자). 누르면 켜고 끄기, '전체'는 고른 것을 모두 풂. 모든 분야를 고르면 '전체'로 돌아감
  const [interestFieldPicks, setInterestFieldPicks] = useState<string[]>([])
  const interestChips = interests.map(field => ({ field, count: interestAll.filter(n => fieldOf(n) === field).length })).filter(c => c.count > 0)
  const pickedFields = interestFieldPicks.filter(field => interestChips.some(c => c.field === field))
  const interestItems = pickedFields.length ? interestAll.filter(n => pickedFields.includes(fieldOf(n))) : interestAll
  const chooseField = (field: string | null) => {
    const next = field === null ? [] : pickedFields.includes(field) ? pickedFields.filter(f => f !== field) : [...pickedFields, field]
    setInterestFieldPicks(next.length === interestChips.length ? [] : next)
    setCollectionPages(previous => ({ ...previous, interests: 1 }))
  }
  const items = scene === 'recommended' ? featured : scene === 'all' ? list : recoState.interestConfigured ? interestItems : []
  const ranges = itemPageRanges(items.length, perPage, scene === 'interests')
  const pageCount = Math.max(1, ranges.length)
  const requestedPage = scene === 'all' ? Number(params.get('page')) || 1 : collectionPages[scene]
  const page = Math.min(pageCount, Math.max(1, Math.floor(requestedPage)))
  const { start, end } = ranges[page - 1] ?? { start: 0, end: 0 }
  const shown = items.slice(start, end)
  const goPage = (to: number) => {
    if (scene !== 'all') { setCollectionPages(previous => ({ ...previous, [scene]: to })); return }
    const next = new URLSearchParams(params)
    next.set('view', 'all')
    if (to <= 1) next.delete('page')
    else next.set('page', String(to))
    setParams(next, { replace: true, preventScrollReset: true, viewTransition: false })
  }
  if (selected) {
    return <Navigate replace to={noticeDetailPath(selected, params.get('tab'))} />
  }

  return <div className="home-viewport"><div className="home-flow home-deck">
    <JudgeChange pool={livePool} featuredIds={featuredIds} />
    <HomeSceneDeck scene={scene} onChange={changeScene}
      page={page} pageCount={pageCount} total={items.length} start={start} end={end} onPageChange={goPage}
      // 관심 분야는 화면에 들어가는 장수를 재서 늘리므로(첫 그림은 어림값) 장수만 바뀌어도 쪽을 넘기는 움직임이 생겼다 → 쪽 번호 · 첫 공고가 같으면 같은 쪽
      resetKey={scene === 'interests' ? pickedFields.join('|') : scene === 'all' ? ['filter', 'unread', 'task', 'budget', 'due'].map(key => params.getAll(key).join(',')).join('|') : ''}
      contentKey={scene === 'interests' ? `${page}:${shown[0]?.id ?? ''}` : `${page}:${shown.map(n => n.id).join(',')}`}
      toolbar={scene === 'all' ? <div className="home-filter-actions">
        {/* 11-09 D안: 전체가 몇 개인지. 지금 몇 쪽인지는 오른쪽 ↑↓ 사이에(쪽 표시 A안) */}
        <p className="home-deck-count">전체 <b>{items.length}</b>건</p>
        <DetailFilter base={pool} isUnread={n => !seen.includes(n.id) || n.id === selectedId} value={{ ...detail, unread: unreadOnly, qualification: filter }} onApply={applyDetail} />
      </div> : null}
      // 11-10: '관심 분야 수정'은 분야 고르기 줄 맨 오른쪽(사용자). 고를 분야가 하나뿐이면 수정 단추만
      filters={scene === 'interests' ? <>{interestChips.length > 1 ? <InterestChips total={interestAll.length} chips={interestChips} picked={pickedFields} onPick={chooseField} /> : <span className="home-interest-chips-wrap" />}<div className="home-interest-edit"><InterestPicker compact /></div></> : undefined}>
      {/* 서버 회원(11-06): 공고 · 추천 API 연결 전이라 빈 칸 + '연결 전' 표시 */}
      {recoLoading ? <div className="home-deck-empty home-inner mx-auto max-w-6xl px-5 sm:px-8"><h2 role="status">맞춤 공고를 불러오는 중입니다</h2></div>
        : reco.error && !reco.notices.length ? <div className="home-deck-empty home-inner mx-auto max-w-6xl px-5 sm:px-8"><ApiProblem fallbackMessage="맞춤 공고를 불러오지 못했습니다. 다시 시도해 주세요." error={reco.error} retry={reco.reload} /></div>
        : shown.length > 0 ? <HomeCards items={shown} scene={scene} capacity={perPage} columns={scene === 'all' ? capacity.collectionColumns : scene === 'interests' ? capacity.interests : undefined} interestFields={interests} featuredIds={featuredIds} /> : emptyReason ? <RecommendationEmpty reason={emptyReason} state={recoState} todo={todo} onAll={() => changeScene('all')} /> : <div className="home-deck-empty home-inner mx-auto max-w-6xl px-5 sm:px-8">
        <h2>{scene === 'all' ? '조건에 맞는 공고가 없습니다' : scene === 'interests' ? '관심 분야 공고를 찾고 있습니다' : '회사에 맞는 기회를 찾아보세요'}</h2>
        {scene === 'all' ? <button type="button" onClick={resetFilters}>필터 초기화<ArrowRight size={16} /></button> : scene === 'recommended' ? <Link to="/company#company-todo">{todo.gain > 0 ? `회사 정보 확인 · 공고 ${todo.gain}건` : '회사 정보 확인'}<ArrowRight size={16} /></Link> : <FieldSuggestion />}
      </div>}
    </HomeSceneDeck>
  </div></div>
}

// '다음에'를 누른 분야: 회사마다 이 브라우저에 남긴다(서버와 연결하면 사용자 설정으로)
const dismissedKey = (bizNo?: string) => `sai42.field-suggestion.dismissed.${bizNo ?? 'none'}`
// 맞춤 공고가 빈 이유별 화면(11-10 BE3 analysisState). 프로필 수집 중 · 정보 부족은 다른 값으로 본다
const TODO_SHOWN = 4
function RecommendationEmpty({ reason, state, todo, onAll }: { reason: RecommendationEmptyReason; state: RecommendationAnalysisState; todo: Todos; onAll: () => void }) {
  const todoList = <>
    <ul className="reco-empty-todo">
      {todo.items.slice(0, TODO_SHOWN).map(item => <li key={item.key}><span>{item.name}</span>{item.gain > 0 && <small>공고 {item.gain}건</small>}</li>)}
    </ul>
    <Link to="/company?tab=todo">판정에 필요한 정보{todo.items.length > TODO_SHOWN ? ` ${todo.items.length}개 모두` : ''} 보기<ArrowRight size={16} /></Link>
  </>
  return <div className="home-deck-empty reco-empty home-inner mx-auto max-w-6xl px-5 sm:px-8" data-reason={reason}>
    {reason === 'collecting' ? <>
      <h2 role="status">회사 정보를 모으고 있습니다</h2>
      <p>공공데이터에서 실적 · 인증 · 재무를 가져오는 중입니다. 끝나면 맞춤 공고를 찾습니다.</p>
      <Link to="/company">모은 회사 정보 보기<ArrowRight size={16} /></Link>
    </> : reason === 'needs-info' ? <>
      <h2>회사 정보가 모자라 판정하지 못한 공고가 {state.needsInfo}건 있습니다</h2>
      {todo.items.length > 0 ? <><p>아래 정보를 채우면 이어서 판정합니다.</p>{todoList}</> : <Link to="/company">회사 정보 확인<ArrowRight size={16} /></Link>}
      <button type="button" className="reco-empty-sub" onClick={onAll}>판정 전 공고 {state.needsInfo}건 보기</button>
    </> : reason === 'no-interest' ? <>
      <h2>관심 분야를 정하면 맞춤 공고를 찾습니다</h2>
      <p>정한 분야의 공고를 우리 회사와 맞춰 봅니다.</p>
      <Link to="/company?tab=fields">관심 분야 정하기<ArrowRight size={16} /></Link>
    </> : reason === 'preparing' ? <>
      <h2 role="status">{state.processing > 0 ? '공고를 분석하고 있습니다' : '분석 대기 중입니다'}</h2>
      <p>분석 대기 {state.queued}건 · 분석 중 {state.processing}건</p>
    </> : <>
      <h2>아직 맞는 공고가 없습니다</h2>
      {todo.items.length > 0 ? <>
        <p>아래 정보를 채우면 판정할 수 있는 공고가 늘어납니다.</p>
        {todoList}
      </> : <>
        <p>관심 분야를 넓히면 더 많은 공고를 맞춰 봅니다.</p>
        <Link to="/company?tab=fields">관심 분야 수정<ArrowRight size={16} /></Link>
      </>}
    </>}
  </div>
}

function readDismissed(bizNo?: string): string[] {
  try { return JSON.parse(localStorage.getItem(dismissedKey(bizNo)) ?? '[]') } catch { return [] }
}

/**
 * 관심 분야 추가 제안(10-30 FE 요청): 과거 계약을 많이 해 본 분야가 관심 분야에 없을 때 한 번 묻는다.
 * 얻는 것(맞춤 공고 +N건)을 크게, 근거(지난 계약 N건)를 함께. [추가하기]는 관심 분야에 넣고 추천 목록을 바로 다시 그린다.
 * [다음에]는 닫고 같은 분야는 다시 묻지 않는다. 관심 분야는 확인을 마친 기업 관리자만 바꾼다(CMP-006): 그 밖에는 관리자에게 요청하라는 안내만
 */
function FieldSuggestion() {
  const { user, notices, fields, setFields } = useStore()
  const { status } = useAccess()
  const [dismissed, setDismissed] = useState(() => readDismissed(user?.bizNo))
  const suggestion = fieldSuggestion(fields, dismissed, !!user && user.example !== false)
  if (!suggestion) return null
  const { field, count } = suggestion
  const pool = notices.filter(n => n.stage !== '사전규격')
  const gain = customNotices(pool, user, [...fields, field]).length - customNotices(pool, user, fields).length
  // 관심 분야는 회사에 연결된 회원이면 바꾼다(11-05 BE: 일반 회원도 변경). 이 제안은 예시 회사에만 뜬다
  const canEdit = status === 'verified'
  const later = () => {
    const next = [...dismissed, field]
    setDismissed(next)
    try { localStorage.setItem(dismissedKey(user?.bizNo), JSON.stringify(next)) } catch { /* 저장이 막혀도 이번에는 닫힌다 */ }
  }
  const add = () => {
    setFields([...fields, field])
    showToast(`${field} 분야를 관심 분야에 추가했습니다`, () => setFields(fields))
  }
  return (
    <section className="field-suggest" aria-label="관심 분야 추가 제안">
      {gain > 0 && <p className="field-suggest-gain"><b>+{gain}건</b><span>맞춤 공고</span></p>}
      <div className="field-suggest-body">
        <p className="field-suggest-title">지난 계약 중 {field} 사업이 {count}건입니다. 이 분야도 관심 분야에 추가할까요?</p>
        <p className="field-suggest-note">{canEdit ? (gain > 0 ? `추가하면 맞춤 공고에 ${field} 공고 ${gain}건이 더 나옵니다.` : '추가하면 이 분야 공고도 맞춤 공고에서 찾습니다.') : '관심 분야는 기업 관리자만 바꿀 수 있습니다. 관리자에게 요청해 주세요.'}</p>
      </div>
      <div className="field-suggest-actions">
        {canEdit && <button type="button" className="field-suggest-add" onClick={add}>추가하기</button>}
        <button type="button" className="field-suggest-later" onClick={later}>다음에</button>
      </div>
    </section>
  )
}

/**
 * 왜 먼저 보는지(10-30): 카드 맨 위에 크게 한 줄, 두 가지까지. 마감 임박(빨강) · 사흘 안에 올라옴 · 사흘 안에 정정 · 아직 안 봄.
 * 어느 것도 아니면 남은 날만. 먼저 볼 공고를 고르는 기준을 그대로 보여 준다
 */
const ago = (iso: string) => {
  const n = -daysLeft(iso)
  return n <= 0 ? '오늘' : n === 1 ? '어제' : n <= 3 ? `${n}일 전` : null
}
function whyFirst(n: Notice, seen: string[]) {
  const why: { text: string; hot?: boolean }[] = []
  const left = n.deadline ? daysLeft(n.deadline) : null
  if (left !== null && left >= 0 && isUrgent(n.deadline)) why.push({ text: left === 0 ? '오늘 마감' : `마감 ${left}일 전`, hot: true })
  const fix = n.corrections?.at(-1)
  if (fix && ago(fix.date)) why.push({ text: `${ago(fix.date)} 정정됨` })
  else if (ago(n.posted)) why.push({ text: `${ago(n.posted)} 올라온 공고` })
  if (!seen.includes(n.id)) why.push({ text: '아직 안 본 공고' })
  if (!why.length && left !== null && left >= 0) why.push({ text: `마감 ${left}일 남음` })
  return why.slice(0, 2)
}

/*
 * 먼저 볼 공고 카드: 바깥 틀(눌러서 상세 · 저장)만 여기서, 안쪽 구성은 시안(CardBody)마다 다르다(11-02 라디오 비교).
 * 카드를 누르면 전체 공고와 같은 상세 화면으로 이동한다
 */
function TodayCard({ notice: item, variant, why, compact = false, interestFields, featured = false }: { notice: Notice; variant: CardVariant; why?: { text: string; hot?: boolean }[]; compact?: boolean; interestFields?: string[]; featured?: boolean }) {
  const { user, saved, toggleSave } = useStore()
  const { locked, note } = useAccess()
  const a = useAnalysis(item, { auto: true })
  const correction = useCardCorrection(item)
  const action = analysisAction(a)
  const records = recommendationRecords(item, !!user && user.example !== false)
  const isSaved = saved.includes(item.id)
  // 과업에 연결된 실적을 먼저(그 공고의 일을 해 본 근거), 없으면 첫 실적
  const done = records.find(r => item.tasks.some(t => t.recordIds?.includes(r.id))) ?? records[0]
  const quals = item.quals.filter(q => q.state !== '해당 없음')
  const blocked = quals.find(q => q.state === '미충족') ?? quals.find(q => q.state !== '충족')
  const data: CardData = {
    notice: item,
    title: <h3 className="fv-title"><Link to={noticeDetailPath(item)} draggable={false} className="today-link">{item.title}</Link></h3>,
    save: <button type="button" className="fv-save" aria-pressed={isSaved} aria-label={isSaved ? '저장 해제' : '공고 저장'} onClick={() => toggleSave(item.id)} title={locked ? note : isSaved ? '저장 해제' : '공고 저장'}>
      <Bookmark className="size-5" strokeWidth={2} fill={isSaved ? 'currentColor' : 'none'} />
    </button>,
    group: GROUP_LABEL[recommendationGroup(item)],
    records, done, quals, blocked,
    met: quals.filter(q => q.state === '충족').length,
    qualAction: blocked?.state === '정보 부족' && blocked.pending ? <Link to="/company#company-todo" className="fv-ask" draggable={false}>{blocked.name} 확인 필요<ArrowRight className="size-3.5" /></Link> : undefined,
    score: fitScore(item),
    why,
    hasResult: a.hasResult,
    correction,
    // 공고 상세와 같은 규칙: 분석 요청 · 다시 시도는 단추, 정보 보완 · 원문 보기는 링크(원문 보기는 잠긴 사용자도)
    pending: <>{analysisLabel(a)}{action && (action.to
      ? (a.kind === 'blocked' || !a.note) && <Link to={action.to} className="fv-retry" draggable={false}>{action.label}</Link>
      : a.canRequest && <button type="button" className="fv-retry" onClick={a.request}>{action.label}</button>)}</>,
  }
  return (
    <article className={`today-card fv-card is-${variant}${interestFields ? ' is-interest' : compact ? ' is-compact' : ''}`} data-status={item.status} data-group={recommendationGroup(item)} data-pending={!a.hasResult || undefined} data-fit={compact && !a.hasResult ? 'pending' : undefined}>
      {interestFields ? <InterestCardBody d={data} fields={item.tags.filter(tag => interestFields.includes(tag))} /> : compact ? <CompactCardBody d={data} featured={featured} /> : <CardBody variant={variant} d={data} />}
    </article>
  )
}

/** 카드 시안(11-03 확정): 16-E 사실 네 칸 하나로 고정. 다른 시안과 시안 막대는 화면에서 뺐다(코드는 FeaturedCardVariants에 남김) */
const CARD_VARIANT: CardVariant = 'b-facts'

/*
 * 먼저 볼 공고: 적합도 높은 순으로 세 건(실서비스는 BE 랭킹, 여기서는 fitScore).
 * 자격 확인 필요 · 정보 보완 필요는 조건으로 뺀다: 아직 낼 수 있는지 모르는 공고라 '먼저 볼' 자리에 맞지 않고, 할 일 띠에서 다룬다.
 * 점수가 같으면 마감이 가까운 순. 세 건이 안 되면 있는 만큼만
 */
const FEATURED_GROUPS = ['PRIORITY_REVIEW', 'FIT_REVIEW']
const FEATURED_COUNT = 3
function pickFeatured(pool: Notice[]) {
  // 받은 순서(서버 정렬)에서 ① · ② 앞 세 건
  return pool.filter(n => FEATURED_GROUPS.includes(recommendationGroup(n))).slice(0, FEATURED_COUNT)
}

/** Main recommendations, comparison cards, and field-led discovery have distinct layouts. */
function HomeCards({ items, scene, capacity, columns: collectionColumns, interestFields = [], featuredIds = [] }: { items: Notice[]; scene: HomeScene; capacity: number; columns?: number; interestFields?: string[]; featuredIds?: string[] }) {
  const { seen } = useStore()
  const featured = scene === 'recommended'
  // 11-10 관심 분야: 마감 순 한 목록(두 열 · 휴대폰 한 열). 카드 위 줄에 어느 관심 분야인지 작은 이름표
  if (scene === 'interests') return <div className="home-interest-list home-inner mx-auto max-w-6xl px-5 sm:px-8" data-count={items.length} style={{ '--interest-columns': collectionColumns ?? 2 } as CSSProperties}>
    {items.map(n => <div key={n.id} className="today-main-slot today-trio-item">
      <TodayCard notice={n} variant={CARD_VARIANT} why={whyFirst(n, seen)} interestFields={interestFields.filter(f => n.tags.includes(f)).slice(0, 1)} />
    </div>)}
  </div>
  const columns = featured ? capacity : collectionColumns ?? (capacity >= 4 ? 2 : 1)
  return <div className={`${featured ? 'home-card-grid today-trio' : 'home-browse-grid'} home-inner mx-auto max-w-6xl px-5 sm:px-8`} data-count={items.length} data-capacity={capacity}
    style={featured ? undefined : { '--browse-columns': columns, '--browse-rows': capacity / columns } as CSSProperties}>
    {items.map(n => <div key={n.id} className="today-main-slot today-trio-item">
      <TodayCard notice={n} variant={CARD_VARIANT} why={whyFirst(n, seen)} compact={scene === 'all'} featured={featuredIds.includes(n.id)} />
    </div>)}
  </div>
}

/**
 * 관심 분야 고르기 줄(11-10 C안): 전체 · 분야별 건수. 한 줄로 두고, 넘치면(반쪽 창 등) 양 끝에 ‹ › 단추로 옆으로 민다.
 * 단추는 넘쳐서 가려진 쪽에만 보인다(회사 정보 탭 줄과 같은 방식). 고른 단추는 보이는 곳으로 당겨 온다
 */
function InterestChips({ total, chips, picked, onPick }: { total: number; chips: { field: string; count: number }[]; picked: string[]; onPick: (field: string | null) => void }) {
  const strip = useRef<HTMLDivElement>(null)
  const [edge, setEdge] = useState({ left: false, right: false })
  useEffect(() => {
    const el = strip.current
    if (!el) return
    const update = () => setEdge({ left: el.scrollLeft > 1, right: el.scrollLeft + el.clientWidth < el.scrollWidth - 1 })
    update()
    const observer = new ResizeObserver(update)
    observer.observe(el)
    el.addEventListener('scroll', update, { passive: true })
    return () => { observer.disconnect(); el.removeEventListener('scroll', update) }
  }, [chips.length])
  const nudge = (dir: 1 | -1) => strip.current?.scrollBy({ left: dir * strip.current.clientWidth * 0.6, behavior: 'smooth' })
  return <div className="home-interest-chips-wrap">
    {edge.left && <button type="button" className="home-interest-chips-arrow is-left" aria-label="앞 분야 보기" onClick={() => nudge(-1)}><ChevronLeft size={16} strokeWidth={2.25} aria-hidden /></button>}
    <div ref={strip} className="home-interest-chips" role="group" aria-label="관심 분야로 좁히기(여러 개 선택 가능)">
      <button type="button" aria-pressed={picked.length === 0} onClick={() => onPick(null)}>전체<b>{total}</b></button>
      {/* 누른 단추가 반쯤 가려져 있으면 보이는 곳으로 당겨 옴 */}
      {chips.map(c => <button key={c.field} type="button" aria-pressed={picked.includes(c.field)} onClick={event => { event.currentTarget.scrollIntoView({ block: 'nearest', inline: 'nearest' }); onPick(c.field) }}>{c.field}<b>{c.count}</b></button>)}
    </div>
    {edge.right && <button type="button" className="home-interest-chips-arrow is-right" aria-label="뒤 분야 보기" onClick={() => nudge(1)}><ChevronRight size={16} strokeWidth={2.25} aria-hidden /></button>}
  </div>
}

/**
 * 관심 분야 한 화면 카드 수(11-10 마감 순 목록): 실제 카드 칸 높이와 카드 하나의 높이를 재서 들어가는 줄 수 × 열 수.
 * 어림값(homeViewport)으로는 창 높이에 따라 맨 아래 카드가 잘렸다. 재기 전 첫 그림은 어림값
 */
function useInterestListFit(active: boolean, columns: number) {
  const [fit, setFit] = useState<number | null>(null)
  useLayoutEffect(() => {
    if (!active) return
    const stage = document.querySelector<HTMLElement>('.home-scene-stage')
    if (!stage) return
    const body = stage.closest<HTMLElement>('main.route-content')
    const read = () => {
      const panel = stage.querySelector<HTMLElement>('.home-scene-panel:not([inert])') ?? stage
      const card = panel.querySelector<HTMLElement>('.home-interest-list .today-card')
      if (!card) return
      // 줄 사이 12 · 위 여백 4. 11-10: 아래 여백(4)까지 넣어 세면 카드가 딱 들어가는 높이에서 한 줄이 빠져 밑이 비었음(사용자) → 카드 끝이 칸 안에 들어오면 그 줄까지 보여 줌
      // 분야 고르기 줄 아래 카드 칸 높이(없으면 칸 전체)
      const room = panel.querySelector<HTMLElement>('.home-scene-card-page:not([inert])')?.clientHeight ?? stage.clientHeight
      // 줄 사이는 CSS 값을 그대로 읽음(반쪽 창 10 · 그 밖 12)
      const gap = parseFloat(getComputedStyle(card.closest('.home-interest-list') ?? card).rowGap) || 12
      const overflow = body ? Math.max(0, body.scrollHeight - body.clientHeight) : 0
      const rows = Math.max(1, Math.floor((room - overflow - 4 + gap) / (card.offsetHeight + gap)))
      const next = rows * columns
      setFit(previous => previous === next ? previous : next)
    }
    read()
    const observer = new ResizeObserver(read)
    observer.observe(stage)
    if (body) observer.observe(body)
    return () => observer.disconnect()
  }, [active, columns])
  return active ? fit : null
}

/**
 * 답하면 바뀐 판정 알림(11-02): 회사 정보 답변 · 기관 회신이 바뀌어 맞춤 공고의 추천 그룹이 달라지면 창으로 알린다.
 * 공고마다 '이전 → 새 판정'과 '공고 보기'. 먼저 볼 공고에 올라온 공고는 그렇다고 적는다. 답한 보람을 바로 보여 다음 질문에도 답하게 한다
 */
function JudgeChange({ pool, featuredIds }: { pool: Notice[]; featuredIds: string[] }) {
  const { answers, inquiries } = useStore()
  const navigate = useNavigate()
  const key = JSON.stringify([answers, inquiries])
  const before = useRef<{ key: string; groups: Map<string, RecommendationGroup> } | null>(null)
  const [changed, setChanged] = useState<{ notice: Notice; from: RecommendationGroup; to: RecommendationGroup }[]>([])
  useEffect(() => {
    const now = new Map(pool.map(n => [n.id, recommendationGroup(n)] as const))
    const prev = before.current
    if (prev && prev.key !== key) {
      const list = pool.flatMap(n => { const from = prev.groups.get(n.id), to = now.get(n.id)!; return from && from !== to ? [{ notice: n, from, to }] : [] })
      if (list.length) setChanged(list)
    }
    before.current = { key, groups: now }
  }, [key]) // eslint-disable-line react-hooks/exhaustive-deps
  const open = (notice: Notice) => {
    setChanged([])
    navigate(noticeDetailPath(notice))
  }
  return (
    <AnimatePresence>
      {changed.length > 0 && (
        <Modal compact title="판정이 바뀌었습니다" onClose={() => setChanged([])}>
          <p className="judge-change-lead">답변을 반영해 공고 {changed.length}건을 다시 판정했습니다.</p>
          <ul className="judge-change-list">
            {changed.map(({ notice: n, from, to }) => (
              <li key={n.id}>
                {/* 칸 전체를 누르면 그 공고로(넓은 화면은 홈 안 2단 상세, 휴대폰은 상세 화면) */}
                <button type="button" onClick={() => open(n)} className="judge-change-item">
                  <span className="judge-change-groups"><span>{GROUP_LABEL[from]}</span><ArrowRight aria-label="에서" className="size-3" /><b data-group={to}>{GROUP_LABEL[to]}</b>{featuredIds.includes(n.id) && <span className="judge-change-note">· 먼저 볼 공고</span>}</span>
                  <span className="judge-change-title">{n.title}</span>
                  <span className="judge-change-open">공고 보기<ArrowRight className="size-3.5" /></span>
                </button>
              </li>
            ))}
          </ul>
        </Modal>
      )}
    </AnimatePresence>
  )
}

/**
 * 할 일 띠(회사 정보 화면 맨 위, 11-02 홈에서 옮김): 홈과 같은 실제 판정으로 질문을 고르고, 답해서 판정이 바뀌면 같은 창으로 알린다
 */
export function TodoPanel({ source, showQuestions, patents, onPatents }: {
  source: ReturnType<typeof useCompanyTodos>; showQuestions: boolean; patents: number; onPatents: () => void
}) {
  const { livePool, todo } = source
  return <><JudgeChange pool={livePool} featuredIds={pickFeatured(livePool).map(n => n.id)} />
    {showQuestions && <div className="ask-box"><TodoBar todo={todo} questionList patents={patents} onPatents={onPatents} /></div>}
  </>
}

/**
 * 판정을 막고 있는 할 일(회사 정보 탭 숫자 · 탭 안 남색 표시가 같이 쓴다, 11-02).
 * keys: 할 일 열쇠(질문 id · 'finance' · 문의 공고 id), questionGain: 질문마다 그 답이 필요한 공고 수, finance: 재무 정보가 필요한 공고 수
 * (재무 조건 때문에 판정이 멈춘 공고가 없으면 평가표 '기업 신용도'에 근거가 없는 공고 수 — 질문판의 재무 줄과 같은 기준)
 */
export function useBlocking() {
  const { todo } = useCompanyTodos()
  const { notices, questions, financeNeeded, financeSaved } = todo
  const questionGain: Record<string, number> = Object.fromEntries(questions.map((q) => [q.id, notices.filter((n) => n.pending === q.id || n.quals.some((x) => x.pending === q.id && x.state === '정보 부족')).length]))
  const creditEval = notices.filter((n) => n.evals.some((e) => e.item === '기업 신용도' && !e.links.length))
  return { keys: todo.items.map((item) => item.key), questionGain, finance: financeSaved ? 0 : financeNeeded.length || creditEval.length }
}

export function useCompanyTodos() {
  const { user, fields } = useStore()
  // 할 일 출처(homeSources): 먼저 채울 정보 API가 오기 전이라 예시 저장소의 공고로 계산(서버 회원은 빈 목록 → 재무 · 자료 확인만)
  const livePool = customNotices(useTodoNotices(), user, fields)
  const inquiry = livePool.filter((n) => n.status === 'check' && n.quals.some((q) => q.state === '확인 필요'))
  return { livePool, todo: useTodos(inquiry, livePool, useRequiredInformation()) }
}

// 질문을 막대 안에서 짧게 부르는 이름
const TODO_NAME: Record<string, string> = { isms: 'ISMS 인증 여부', small: '소기업인지' }

/**
 * 할 일 막대(홈 맨 위): 접힌 한 줄에는 '할 일 N개 · 무엇을' 과 '+M건 더 판정'만. 누르면 펼쳐져 할 일마다 그 자리에서 바로 한다.
 * 할 일 = 아직 답하지 않은 회사 정보 질문(답 버튼) + 재무 정보 입력(회사 정보로 이동) + 발주기관 확인이 필요한 공고(문의 문장 복사 · 보냈습니다).
 * 재무는 공공 자료에서 가져오지 않아(DART 미사용, 10-28 BE1) 넣기 전까지 남는다. 재무 조건이 '정보 부족'인 공고 수를 +N건으로 보여 준다
 * 할 일이 여러 개여도 접힌 높이는 그대로다
 */
/**
 * 할 일 계산(할 일 막대와 먼저 볼 공고 마지막 장이 같이 쓴다): 안 답한 회사 정보 질문 · 재무 정보 · 발주기관 문의,
 * 그리고 다 하면 새로 판정되는 공고 수(gain)
 */
export function useTodos(inquiry: Notice[], pool: Notice[], required: RequiredInformation | null = null) {
  const { answers, inquiries } = useStore()
  const notices = pool
  // '모름'은 11-02에 뺐다(판정에 도움이 안 되고 질문만 목록에서 치워 버림). 예전에 모름으로 둔 질문도 다시 묻는다
  // 나라장터 등록 업종에 소프트웨어사업자(1468)가 있으면 '소프트웨어사업자 신고' 질문은 묻지 않는다(11-03)
  // 11-09: 자료에서 나온 할 일(인증서 · 실적 증빙 확인)도 여기 모은다(자료함 남색 카드와 같은 목록). 같은 정보를 묻는 질문은 숨기고 자료 확인으로 묻는다(예: ISMS-P 인증서를 올렸으면 'ISMS 있습니까?' 대신)
  const docs = useDocumentTodos(pool)
  const docConfirms = docs.items.filter(t => t.type === 'confirm')
  const covered = new Set(docConfirms.map(t => t.question).filter(Boolean))
  const questions = QUESTIONS.filter(q => !answers[q.id] && !covered.has(q.id) && !(q.id === 'software' && SW_INDUSTRY_REGISTERED) && notices.some(n => n.quals.some(qual => qual.pending === q.id && qual.state === '정보 부족')))
  // 문의는 '보냈습니다'를 눌러도 사라지지 않고 '답을 기다리는 중'이 된다. 답을 받았다고 알려 줘야 할 일이 끝난다
  const asks = inquiry.filter((n) => inquiries[n.id] !== 'yes' && inquiries[n.id] !== 'no')
  // 재무 정보: 회사 정보에서 저장했는지(시연은 저장 값, 서버는 프로필 6.9의 최근 해 매출액 — 자료함 · 재무 탭과 같은 기준)와, 재무 조건 때문에 판정하지 못한 공고
  const financeSaved = docs.financeSaved
  const financeNeeded = financeSaved ? [] : notices.filter(n => n.quals.some(q => q.state === '정보 부족' && /매출|신용평가|재무|자본|부채/.test(q.name)))
  // 서버 필요 정보(BE3 §14, 11-12): 서버 줄을 함께 묻는다. 서버가 매출액을 물으면 FE가 짐작한 '재무 정보' 줄은 겹쳐서 뺀다
  // (FE 짐작 줄 자체는 'FE 계산 빼기' 때 정리)
  const serverRequired = required?.items ?? []
  const showFinance = !financeSaved && !serverRequired.some((r) => r.category === 'ANNUAL_REVENUE')
  const items = [
    ...questions.map((q) => ({ key: q.id, name: TODO_NAME[q.id] ?? q.question, gain: notices.filter((n) => n.pending === q.id).length })),
    ...docConfirms.map((t) => ({ key: t.key, name: `${docTodoName(t)} 확인`, gain: t.notices.length })),
    ...serverRequired.map((r) => ({ key: `req:${r.key}`, name: requiredName(r), gain: r.noticeCount })),
    ...(showFinance ? [{ key: 'finance', name: '재무 정보', gain: financeNeeded.length }] : []),
    ...asks.map((n) => ({ key: n.id, name: inquiries[n.id] === 'sent' ? `${n.agency} 답 확인` : `${n.agency} 문의`, gain: 1 })),
  ]
  const gain = new Set([...notices.filter(n => questions.some(q => n.quals.some(qual => qual.pending === q.id))).map(n => n.id), ...financeNeeded.map(n => n.id), ...asks.map(n => n.id), ...docConfirms.flatMap(t => t.notices.map(n => n.id))]).size
  // 이 화면에서 방금 답한 항목: 바로 사라지지 않고 그 자리에 '무엇을 답했고 몇 건이 판정됐는지'와 바꾸기를 남긴다.
  // 질문판 두 곳(캐러셀 마지막 장 · 아래 원래 자리)이 같이 쓴다. 화면을 나갔다 오면 없어진다(할 일 목록에서는 이미 빠져 있다)
  const [done, setDone] = useState<Record<string, { result: string; judged: number }>>({})
  return { notices, inquiry, questions, asks, financeSaved, financeNeeded, items, gain, done, setDone, docConfirms, serverRequired, showFinance, unclassified: required?.unclassified ?? [] }
}
type Todos = ReturnType<typeof useTodos>

// 질문판에서 방금 답한 항목: 질문은 흐리게, 그 아래 고른 답과 새로 판정한 건수, 오른쪽에 바꾸기(답을 되돌려 다시 묻는다)
function DoneItem({ title, result, judged, onUndo }: { title: string; result: string; judged: number; onUndo: () => void }) {
  return (
    <li className="ask-item is-done">
      <div className="ask-q">
        <p className="ask-q-title">{title}</p>
        <p role="status" className="ask-done"><span>{result}{judged > 0 && <> · 공고 <b>{judged}</b>건 판정</>}</span></p>
      </div>
      <div className="ask-actions"><button type="button" onClick={onUndo} className="ask-skip">바꾸기</button></div>
    </li>
  )
}

// 할 일마다 관련 공고(11-02 개정): 제목 옆 '+N건'과 아래 '공고 이름 외 N건'으로 나뉘어 흩어져 보여서 한 줄로 합쳤다.
// '공고 N건에 필요'(회사 정보 다른 탭의 남색 표시와 같은 말)에 마우스를 올리면 작은 창에 관련 공고 전체(이름 · 마감)가 나온다(11-02: 클릭 대신 hover).
// 마우스가 작은 창으로 옮겨 가는 동안 닫히지 않게 조금 늦게 닫는다. 터치 · 키보드는 누르면(Enter) 열고 닫는다
// 마감이 가까우면(임박) 가장 가까운 마감만 옆에 붙인다 — 급함이 답할 이유가 될 때
type NoticeLink = Pick<Notice, 'id' | 'parentNoticeId' | 'title' | 'deadline'>
// 필요 정보 API의 공고(마감은 시각) → 판의 공고 줄(마감은 한국 날짜)
const noticeLinks = (refs: RequiredNoticeRef[]): NoticeLink[] => refs.map(r => ({ id: r.noticeId, parentNoticeId: r.parentNoticeId, title: r.title, deadline: r.deadline ? new Date(r.deadline).toLocaleDateString('sv-SE', { timeZone: 'Asia/Seoul' }) : null }))
function OpensNotices({ notices, label, total }: { notices: NoticeLink[]; label?: string; total?: number }) {
  const [open, setOpen] = useState(false)
  const box = useRef<HTMLDivElement>(null)
  useEffect(() => {
    if (!open) return
    const close = (event: Event) => { if (!box.current?.contains(event.target as Node)) setOpen(false) }
    const esc = (event: globalThis.KeyboardEvent) => { if (event.key === 'Escape') setOpen(false) }
    document.addEventListener('pointerdown', close)
    document.addEventListener('keydown', esc)
    return () => { document.removeEventListener('pointerdown', close); document.removeEventListener('keydown', esc) }
  }, [open])
  const leave = useRef<number | undefined>(undefined)
  useEffect(() => () => window.clearTimeout(leave.current), [])
  if (!notices.length) return null
  const due = (x: NoticeLink) => x.deadline ? <b className={isUrgent(x.deadline) ? 'is-urgent' : ''}>{dday(x.deadline)}</b> : <b>마감 미확정</b>
  const soonest = notices.filter((x) => x.deadline).sort((a, b) => a.deadline!.localeCompare(b.deadline!))[0]
  const show = () => { window.clearTimeout(leave.current); setOpen(true) }
  const hide = () => { window.clearTimeout(leave.current); leave.current = window.setTimeout(() => setOpen(false), 150) }
  return (
    // hover는 '공고 N건에 필요' 글자와 열린 창에만(11-02: 줄 전체에 올려도 열려서 거슬림). 글자 → 창으로 옮기는 동안은 늦게 닫혀 유지된다
    <div ref={box} className="ask-opens-box">
      <p className="ask-opens">
        <button type="button" className="ask-opens-more" aria-expanded={open} onClick={() => setOpen(v => !v)} onPointerEnter={(e) => { if (e.pointerType === 'mouse') show() }} onPointerLeave={(e) => { if (e.pointerType === 'mouse') hide() }}>{label ?? <>공고 <b className="ask-opens-n">{notices.length}건</b>에 필요</>}</button>
        {soonest && isUrgent(soonest.deadline) && <b className="ask-opens-due">가장 가까운 마감 {dday(soonest.deadline)}</b>}
      </p>
      {open && (
        <div className="ask-opens-pop" role="dialog" aria-label={`관련 공고 ${notices.length}건`} onPointerEnter={(e) => { if (e.pointerType === 'mouse') show() }} onPointerLeave={(e) => { if (e.pointerType === 'mouse') hide() }}>
          <p className="ask-opens-pop-head">관련 공고 {total ?? notices.length}건{total && total > notices.length ? ` 중 마감이 가까운 ${notices.length}건` : ''}</p>
          <ul>{notices.map(x => <li key={x.id}><Link to={noticeDetailPath(x)}><span>{x.title}</span>{due(x)}</Link></li>)}</ul>
        </div>
      )}
    </div>
  )
}

// slide: 먼저 볼 공고의 마지막 장(공고 카드와 같은 높이, 다 넘겨 본 뒤라는 안내). 아니면 아래 원래 자리
// prepare: 참여 준비 화면 맨 위(준비 중인 공고 범위). 문구만 준비에 맞게 바꾼다
// empty: 먼저 볼 공고가 없어서 그 자리에 띄울 때(이유를 먼저 말한다)
export function TodoBar({ todo, questionList = false, slide = false, empty = false, prepare = false, patents = 0, onPatents }: { todo: Todos; questionList?: boolean; slide?: boolean; empty?: boolean; prepare?: boolean; patents?: number; onPatents?: () => void }) {
  const { answer, inquiries, setInquiry, edits, editInfo, notices: allNotices } = useStore()
  // 기타 질문(11-02): 항목 사전에 없는 조건. 답하면 edits['other:키']에 남아 답한 정보의 '기타'로 옮겨 간다
  // 예시 회사 질문이라 답을 받을 API가 없다. 출처(homeSources)가 시연에서만 준다
  const otherPending = exampleCompanyQuestions().filter((x) => !edits[`other:${x.otherKey}`])
  // 인증을 묻는 것(GS · CSAP)은 기타가 아니라 자격·인증 묶음에(11-03: 회사 정보 자격·인증 탭과 같은 자리)
  const certPending = otherPending.filter((x) => x.cert)
  const restPending = otherPending.filter((x) => !x.cert)
  const otherItem = (x: (typeof EXTRA_PENDING)[number]) => (
    <li key={x.otherKey} className="ask-item">
      {/* 11-03 C-3: 묻는 공고가 홈 목록 범위 밖(불가 등)이어도 '공고 n건에 필요'가 나오게 전체 공고에서 찾는다(GS · CSAP에만 빠져 있었음) */}
      <div className="ask-q"><p className="ask-q-title">{x.question}</p><OpensNotices notices={allNotices.filter((n) => x.noticeIds.includes(n.id))} /></div>
      <div className="ask-actions">
        {x.options.map((o, k) => <button key={o} type="button" onClick={() => editInfo(`other:${x.otherKey}`, o)} className={k === 0 ? 'ask-btn is-primary' : 'ask-btn'}>{o}</button>)}
      </div>
    </li>
  )
  const { locked } = useAccess()
  const [copied, setCopied] = useState<string | null>(null)
  const { notices, inquiry, questions, asks, financeNeeded, items, gain, done, setDone, docConfirms, serverRequired, showFinance, unclassified } = todo
  const acceptDoc = useAcceptDocTodo()
  // 자료 확인 줄(11-09): 시연 자료는 '맞습니다'로 바로 마치고, 값을 고치거나 서버 자료(값을 상세에서 봐야 함)면 자료함으로
  const docItem = (t: DocTodo) => (
    <li key={t.key} className="ask-item">
      <div className="ask-q"><p className="ask-q-title">올린 {t.file.kind === 'CERTIFICATE' ? '인증서' : '실적 증빙'}에서 {docTodoName(t)}을 찾았습니다. 맞습니까?</p><OpensNotices notices={t.notices} /></div>
      <div className="ask-actions">
        {t.file.remote ? <Link to="/documents" className="ask-btn is-primary">확인하기</Link> : <>
          <button type="button" onClick={() => void acceptDoc(t).then(ok => { if (ok) markDone(t.key, docTodoName(t), t.notices.length) })} className="ask-btn is-primary">맞습니다</button>
          <Link to="/documents" className="ask-btn">자료함에서 고치기</Link>
        </>}
      </div>
    </li>
  )
  // 방금 확인한 자료: 목록에서는 이미 빠졌으니(확인을 마친 자료) 그 자리에 결과만 남긴다. 되돌리기는 자료함 삭제 · 회사 정보에서
  const docDone = (kind: 'cert' | 'record') => Object.entries(done).filter(([key, d]) => key.startsWith('doc:') && (kind === 'cert') === /인증/.test(d.result)).map(([key, d]) => (
    <li key={key} className="ask-item is-done"><div className="ask-q"><p className="ask-q-title">{d.result}을 확인했습니다</p><p role="status" className="ask-done"><span>회사 정보에 넣었습니다{d.judged > 0 && <> · 공고 <b>{d.judged}</b>건 판정</>}</span></p></div></li>
  ))
  const docCerts = docConfirms.filter(t => t.file.kind === 'CERTIFICATE')
  const docRecords = docConfirms.filter(t => t.file.kind !== 'CERTIFICATE')
  const doneList = Object.values(done)
  // 원래 자리는 할 일도 방금 답한 것도 없으면 숨긴다(캐러셀 장은 한 번 보이면 남는다)
  if (!questionList && !slide && items.length === 0 && doneList.length === 0 && !patents && !otherPending.length && !unclassified.length) return null
  // 서버 필요 정보 줄(BE3 §14): 무엇이 필요한지 · 조건 원문 · 공고 수(서버 값), 채울 회사 정보 탭으로 보낸다
  const requiredRows = (group: string) => serverRequired.filter((r) => (REQUIRED_TAB[r.category]?.group ?? '기타') === group).map((r) => (
    <li key={r.key} className="ask-item">
      <div className="ask-q">
        <p className="ask-q-title">{requiredName(r)}</p>
        {r.requirement && <p className="ask-q-sub">{r.requirement}</p>}
        {r.notices.length ? <OpensNotices notices={noticeLinks(r.notices)} total={r.noticeCount} label={requiredCount(r)} /> : <p className="ask-opens">{requiredCount(r)}</p>}
      </div>
      <div className="ask-actions"><Link to={`/company?tab=${REQUIRED_TAB[r.category]?.tab ?? 'basic'}`} className="ask-btn is-primary">입력하기</Link></div>
    </li>
  ))
  const requiredCount = (r: { noticeCount: number; resolvesNoticeCount: number }) => `공고 ${r.noticeCount}건에 필요${r.resolvesNoticeCount > 0 ? ` · ${r.resolvesNoticeCount}건은 이것만 채우면 판정` : ''}`
  const hasRequired = (group: string) => serverRequired.some((r) => (REQUIRED_TAB[r.category]?.group ?? '기타') === group)
  const judgedNow = doneList.reduce((sum, d) => sum + d.judged, 0)
  const shownQuestions = QUESTIONS.filter(q => questions.includes(q) || done[q.id])
  const shownAsks = inquiry.filter(n => asks.includes(n) || done[n.id])
  const markDone = (key: string, result: string, judged: number) => setDone(d => ({ ...d, [key]: { result, judged } }))
  const undo = (key: string, revert: () => void) => { revert(); setDone(d => { const { [key]: _, ...rest } = d; return rest }) }
  const answerQuestion = (id: TaskId, value: Answer | 'unknown', label: string) => {
    const judged = value === 'unknown' ? 0 : notices.filter(n => n.quals.some(qual => qual.pending === id && qual.state === '정보 부족')).length
    answer(id, value)
    markDone(id, value === 'unknown' ? '모름으로 두었습니다' : label, judged)
  }
  // 쓸 수 없는 근거면 원문 조항 대신 조건 이름으로 묻는다(API 3.12)
  const inquiryText = (n: Notice) => {
    const q = n.quals.find((x) => x.state === '확인 필요')
    return `[${n.title}] 입찰 참가자격 중 “${q ? (canShowEvidence(q) ? q.clause : q.name) : ''}”에서 인정 범위를 확인 부탁드립니다. 우리 회사의 상담·질의응답 시스템 구축 실적도 해당되는지 알려 주시면 감사하겠습니다.`
  }

  // 질문마다 답하면 판정되는 공고(11-02 가안): 'N건' 대신 공고 이름과 마감을 직접 보여 준다. 마감이 가까운 순
  const relatedOf = (id: string) => notices
    .filter(x => x.pending === id || x.quals.some(q => q.pending === id && q.state === '정보 부족'))
    .sort((a, b) => (a.deadline ?? '9').localeCompare(b.deadline ?? '9'))
  // 재무 정보가 판정을 막은 공고가 없으면: 평가표의 '기업 신용도'에 근거가 없는 공고(재무를 넣으면 평가 근거가 생긴다)
  const creditEval = notices.filter(n => n.evals.some(e => e.item === '기업 신용도' && !e.links.length))
    .sort((a, b) => (a.deadline ?? '9').localeCompare(b.deadline ?? '9'))

  // 묶음(11-02): 답이 들어갈 회사 정보 탭 이름으로 나눈다(자격·인증 · 재무 · 특허 · 실적). 행동 이름(바로 답하기 · 입력하기 …)은 단추와 겹쳐 바꿨다
  // 자격·인증 질문은 판정이 많이 풀리는 것부터
  const gainOf = (id: string) => relatedOf(id).length
  const sortedQuestions = [...shownQuestions].sort((a, b) => gainOf(b.id) - gainOf(a.id))
  // 특허를 확인하면 근거가 생기는 공고: 언어 AI 분야(챗봇 · 문서 검색) 공고 중 평가표 '기술 구현 방안'에 근거가 아직 없는 것(data/notices.ts 평가표 규칙과 같음)
  const patentEval = notices.filter((n) => n.tags.some((t) => ['AI 챗봇·상담', '문서 인식·검색'].includes(t)) && n.evals.some((e) => e.item === '기술 구현 방안' && !e.links.length))
    .sort((a, b) => (a.deadline ?? '9').localeCompare(b.deadline ?? '9'))
  // 남은 일: 답할 정보 + 원문에서 확인할 조건(unclassified). 둘 다 없을 때만 '모두 답했습니다'(11-13)
  const remaining = items.length + unclassified.length
  const groups = [
    ...[{ title: '기본 정보', list: sortedQuestions.filter((q) => q.id === 'small') }, { title: '등록·인증', list: sortedQuestions.filter((q) => q.id !== 'small') }].filter((g) => g.list.length > 0 || hasRequired(g.title) || (g.title === '등록·인증' && (certPending.length > 0 || docCerts.length > 0 || docDone('cert').length > 0))).map((g) => (
        <AskGroup key={g.title} title={g.title}>
          {g.list.map((q) => done[q.id] ? (
            <DoneItem key={q.id} title={q.question} {...done[q.id]} onUndo={() => undo(q.id, () => answer(q.id, null))} />
          ) : (
            <li key={q.id} className="ask-item">
              <div className="ask-q"><p className="ask-q-title">{q.question}</p><OpensNotices notices={relatedOf(q.id)} /></div>
              <div className="ask-actions">
                {/* 있다 · 없다 질문도 단추 이름만 읽어 뜻이 통하게 '있음 · 없음'(11-02, 예전 O · X) */}
                {q.options.map((o, k) => <button key={o.value} type="button" onClick={() => answerQuestion(q.id, o.value, o.label)} className={k === 0 ? 'ask-btn is-primary' : 'ask-btn'}>{q.yesNo ? (o.value === 'yes' ? '있음' : '없음') : o.label}</button>)}
              </div>
            </li>
          ))}
          {g.title === '등록·인증' && <>{docCerts.map(docItem)}{docDone('cert')}</>}
          {g.title === '등록·인증' && certPending.map(otherItem)}
          {requiredRows(g.title)}
        </AskGroup>
    )),
    (showFinance || hasRequired('재무')) && (
        <AskGroup key="재무" title="재무">
          {requiredRows('재무')}
          {showFinance && <>
          {/* 재무 정보: 답 버튼 대신 회사 정보의 재무 칸으로(직접 입력하거나 재무제표를 올려 값 읽기) */}
          <li className="ask-item">
            <div className="ask-q"><p className="ask-q-title">재무 정보</p>{financeNeeded.length ? <OpensNotices notices={financeNeeded} /> : creditEval.length ? <OpensNotices notices={creditEval} /> : <p className="ask-q-sub">매출액 · 신용평가 같은 재무 조건</p>}</div>
            <div className="ask-actions"><Link to="/company?tab=finance" className="ask-btn is-primary">입력하기</Link></div>
          </li>
          </>}
        </AskGroup>
    ),
    patents > 0 && (
        <AskGroup key="특허" title="특허">
          {/* 특허 후보(11-02 상자 안으로): 회사명으로 찾은 결과라 우리 회사 것인지 확인해야 기술 근거로 쓴다 */}
          <li className="ask-item">
            {/* 확인하면 무엇이 좋아지는지(11-02): 우리 특허로 확인한 등록 특허는 평가표 '기술 구현 방안'의 근거로 붙는다. 그 근거가 비어 있는 공고를 보여 준다 */}
            <div className="ask-q"><p className="ask-q-title">특허 후보 {patents}건이 우리 것인지 확인</p>{patentEval.length ? <OpensNotices notices={patentEval} label={`공고 ${patentEval.length}건의 기술 평가 근거가 됩니다`} /> : <p className="ask-q-sub">기술 평가의 근거로 씁니다</p>}</div>
            <div className="ask-actions"><button type="button" onClick={onPatents} className="ask-btn is-primary">확인하기</button></div>
          </li>
        </AskGroup>
    ),
    (shownAsks.length > 0 || docRecords.length > 0 || docDone('record').length > 0 || hasRequired('실적')) && (
        <AskGroup key="실적" title="실적">
          {requiredRows('실적')}
          {docRecords.map(docItem)}{docDone('record')}
          {shownAsks.map((n) => done[n.id] ? (
            <DoneItem key={n.id} title={`${n.agency} 회신 확인`} {...done[n.id]} onUndo={() => undo(n.id, () => setInquiry(n.id, 'sent'))} />
          ) : (
            <li key={n.id} className="ask-item">
              {inquiries[n.id] === 'sent' ? <>
                {/* 보낸 뒤: 기관 회신 결과를 받는다(실적 인정 · 인정 불가). 받은 결과대로 판정이 바로 바뀐다 */}
                <div className="ask-q"><p className="ask-q-title">{n.agency}의 회신 결과를 알려 주십시오</p><OpensNotices notices={[n]} /></div>
                <div className="ask-actions">
                  <button type="button" onClick={() => { setInquiry(n.id, 'yes'); markDone(n.id, '실적 인정으로 회신받았습니다', 1) }} className="ask-btn is-primary">실적 인정</button>
                  <button type="button" onClick={() => { setInquiry(n.id, 'no'); markDone(n.id, '실적 불인정으로 회신받았습니다', 1) }} className="ask-btn">인정 불가</button>
                  <button type="button" onClick={() => setInquiry(n.id, null)} className="ask-skip">다시 보내기</button>
                </div>
              </> : <>
                <div className="ask-q"><p className="ask-q-title">{n.agency}에 실적 인정 범위 묻기</p><OpensNotices notices={[n]} /></div>
                <div className="ask-actions">
                  <button type="button" title={inquiryText(n)} onClick={() => { navigator.clipboard?.writeText(inquiryText(n)).then(() => setCopied(n.id)).catch(() => setCopied(null)) }} className="ask-btn is-primary">{copied === n.id ? '복사 완료' : '문의 복사'}</button>
                  <button type="button" onClick={() => setInquiry(n.id, 'sent')} className="ask-btn">보냈습니다</button>
                </div>
              </>}
            </li>
          ))}
        </AskGroup>
    ),
    (restPending.length > 0 || hasRequired('기타')) && <AskGroup key="기타" title="기타">{restPending.map(otherItem)}{requiredRows('기타')}</AskGroup>,
    unclassified.length > 0 && (
        <AskGroup key="공고 원문 확인" title="공고 원문 확인">
          {unclassified.map((u, i) => (
            <li key={`${u.requirement}-${i}`} className="ask-item">
              <div className="ask-q"><p className="ask-q-title">{u.requirement ?? '조건 원문 확인 필요'}</p>{u.notices.length ? <OpensNotices notices={noticeLinks(u.notices)} total={u.noticeCount} /> : <p className="ask-opens">공고 {u.noticeCount}건</p>}</div>
            </li>
          ))}
        </AskGroup>
    ),
  ]
  if (questionList && !groups.some(Boolean)) return <p className="company-check-empty">현재 확인할 질문이 없습니다.</p>
  return (
    // 질문판: 짙은 남색 판 하나. 맨 위는 이득(답하면 몇 건이 더 판정되는지)만, 아래는 하는 일별 묶음. 개수는 탭이 이미 말한다
    <section aria-label="판정을 늘리는 질문" className={`ask-panel${slide ? ' is-slide' : ''}${prepare ? ' is-prepare' : ''}`}>
      {/* 11-03: 오른쪽 위 '채운 정보 n개 보기'는 뺐다(사용자 요청). 답한 내용은 회사 정보의 '채운 정보' 탭에 그대로 모인다 */}
      {!questionList && <div className="ask-lead">
        {(empty || slide) && <p className="ask-eyebrow">{empty ? '먼저 볼 공고를 찾으려면' : '먼저 볼 공고를 모두 보셨습니다'}</p>}
        {prepare ? (
          <p className="ask-title">{remaining > 0 ? <>판정에 필요한 정보 {remaining}개{gain > 0 && <> · 답하면 공고 <b className="ask-gain">{gain}</b>건 판정</>}</>
            : judgedNow > 0 ? <>모두 답했습니다 · 공고 <b className="ask-gain">{judgedNow}</b>건 판정</>
            : <>모두 답했습니다</>}</p>
        ) : <p className="ask-title">{gain > 0 ? <>답하면 공고 <b className="ask-gain">{gain}</b>건을 더 판정합니다</>
          : remaining === 0 && judgedNow > 0 ? <>모두 답했습니다. 공고 <b className="ask-gain">{judgedNow}</b>건을 새로 판정했습니다</>
          : remaining === 0 && !patents ? <>모두 답했습니다. 추천에 반영했습니다</>
          : <>답할수록 추천이 정확해집니다</>}</p>}
        {/* 기준 한 줄(11-02): 왜 이 칸들이 '먼저'인지. 다른 탭의 빈 칸은 판정을 막지 않아 여기 없다 */}
        {/* 11-03 C-3: 두 번째 안내 문장('지금 공고 판정을 막고 있는 정보만 모았습니다 …')은 뺐다. 제목만으로 뜻이 통해서 */}
        {locked && <p className="ask-note">회사 확인을 마치면 바로 답할 수 있습니다.</p>}
      </div>}
      {groups}
    </section>
  )
}

/** 질문판 안 묶음(11-02): 왼쪽 묶음 이름, 오른쪽 할 일 목록. 회사 정보 다른 탭의 묶음 틀과 같은 모양을 남색 위에 */
export function AskGroup({ title, children }: { title: string; children: ReactNode }) {
  return (
    <div className="ask-group">
      <p className="ask-group-name">{title}</p>
      <ul className="ask-list">{children}</ul>
    </div>
  )
}

/*
 * 상세 필터: 참가자격 상태와 나머지 조건을 한 패널에서 고른다.
 * 과업은 과업 적합성(높음 / 보통 · 확인 불가). 11-12 '할 일'(회사 정보 입력 · 원문 확인 필요)은 뺌(사용자: 참가자격 '확인 필요'와 겹치고 FE가 세던 값),
 * 예산은 세 구간, 마감은 7일 이내 · 사전규격만, 그리고 안 읽은 공고만. 패널에서 고르는 동안은 목록을 바꾸지 않고
 * '○건 보기'를 눌러야 적용한다. 단추 옆 숫자는 켜 둔 조건 묶음 수
 */
type TaskPick = 'high' | 'mid'
type BudgetPick = 'small' | 'mid' | 'large'
type DuePick = 'week' | 'pre'
type Detail = { task: TaskPick | null; budget: BudgetPick | null; due: DuePick | null }
type DetailValue = Detail & { unread: boolean; qualification: Filter | 'all' }
const EMPTY_DETAIL: DetailValue = { task: null, budget: null, due: null, unread: false, qualification: 'all' }
const EOK = 100_000_000

function readDetail(params: URLSearchParams): Detail {
  const pick = <T extends string>(key: string, allowed: readonly T[]) => { const v = params.get(key); return allowed.includes(v as T) ? v as T : null }
  return {
    task: pick('task', ['high', 'mid'] as const),
    budget: pick('budget', ['small', 'mid', 'large'] as const),
    due: pick('due', ['week', 'pre'] as const),
  }
}
function writeDetail(next: URLSearchParams, d: Detail) {
  const put = (key: string, v: string | null) => { if (v) next.set(key, v); else next.delete(key) }
  put('task', d.task)
  put('budget', d.budget)
  put('due', d.due)
}
const detailCount = (d: Detail) => [d.task, d.budget, d.due].filter(Boolean).length

function matchDetail(n: Notice, d: Detail) {
  if (d.task) {
    // 11-12: 카드 그룹(recommendationGroup)처럼 서버 값이 있으면 그것을 쓴다. FE 계산만 쓰면 서버 공고는 과업 목록이 비어 전부 '확인 불가'로 셌다
    const fit = n.server?.taskFit ?? taskFitOf(n).fit
    if (d.task === 'high' ? fit !== 'HIGH' : fit !== 'MEDIUM' && fit !== 'UNDETERMINED') return false
  }
  if (d.budget && !(d.budget === 'small' ? n.budget < 5 * EOK : d.budget === 'mid' ? n.budget >= 5 * EOK && n.budget < 20 * EOK : n.budget >= 20 * EOK)) return false
  if (d.due === 'week' && !(n.deadline !== null && daysLeft(n.deadline) >= 0 && daysLeft(n.deadline) <= 7)) return false
  if (d.due === 'pre' && n.stage !== '사전규격') return false
  return true
}

function DetailFilter({ base, isUnread, value, onApply }: { base: Notice[]; isUnread: (n: Notice) => boolean; value: DetailValue; onApply: (v: DetailValue) => void }) {
  const [open, setOpen] = useState(false)
  const [draft, setDraft] = useState<DetailValue>(value)
  const box = useRef<HTMLDivElement>(null)
  const applied = detailCount(value) + (value.unread ? 1 : 0) + (value.qualification !== 'all' ? 1 : 0)
  // 열 때마다 지금 적용된 조건에서 시작한다
  const toggle = () => { if (!open) setDraft(value); setOpen(!open) }
  useEffect(() => {
    if (!open) return
    const onDown = (e: PointerEvent) => { if (!box.current?.contains(e.target as Node)) setOpen(false) }
    const onKey = (e: globalThis.KeyboardEvent) => { if (e.key === 'Escape') setOpen(false) }
    document.addEventListener('pointerdown', onDown)
    document.addEventListener('keydown', onKey)
    return () => { document.removeEventListener('pointerdown', onDown); document.removeEventListener('keydown', onKey) }
  }, [open])
  const matchingOtherFilters = base.filter((n) => matchDetail(n, draft) && (!draft.unread || isUnread(n)))
  const result = matchingOtherFilters.filter(n => matchesQualification(n, draft.qualification))
  // 11-12 과업 · 예산 · 마감 줄 개수(사용자): 참가자격 줄처럼, 그 줄만 빼고 나머지 조건을 건 목록에서 센다.
  // FE가 세는 임시 값 — BE3에 8.1 필터별 개수(facets) 요청함. 오면 그 값으로 바꾸고 이 계산은 뺀다
  const countWith = (patch: Partial<Detail>) => base.filter((n) => matchDetail(n, { ...draft, ...patch }) && (!draft.unread || isUnread(n)) && matchesQualification(n, draft.qualification)).length
  const set = (patch: Partial<DetailValue>) => setDraft({ ...draft, ...patch })
  // 11-12 A안: 칩 안 개수는 이름과 구분되게 옅은 색 · 보통 굵기(사용자 '5억 미만 6'이 한 이름처럼 읽혀 어색함)
  const counted = (label: string, count: number) => <>{label} <span className="detail-chip-count">{count}</span></>
  const chip = (on: boolean, label: ReactNode, onClick: () => void, title?: string) => <button type="button" className="detail-chip" aria-pressed={on} title={title} onClick={onClick}>{label}</button>

  return (
    <div ref={box} className="detail-filter">
      <button type="button" className="detail-filter-button" aria-expanded={open} aria-haspopup="dialog" onClick={toggle}>
        <ListFilter className="size-4" aria-hidden />상세 필터{applied > 0 && <span className="detail-filter-count">{applied}</span>}
      </button>
      {open && (
        <div className="detail-filter-panel" role="dialog" aria-label="상세 필터">
          <div className="detail-filter-rows">
            <span>참가자격</span>
            <div role="group" aria-label="참가자격별 공고">
              {chip(draft.qualification === 'all', counted('전체', matchingOtherFilters.length), () => set({ qualification: 'all' }))}
              {FILTERS.map(f => <button key={f} type="button" className="detail-chip" aria-pressed={draft.qualification === f} onClick={() => set({ qualification: f })}>{counted(f === 'check' ? '확인 필요' : '자격 충족', matchingOtherFilters.filter(n => matchesQualification(n, f)).length)}</button>)}
            </div>
            <span>과업</span>
            <div>
              {chip(!draft.task, counted('전체', countWith({ task: null })), () => set({ task: null }))}
              {chip(draft.task === 'high', counted('높음', countWith({ task: 'high' })), () => set({ task: 'high' }))}
              {chip(draft.task === 'mid', counted('보통 · 확인 불가', countWith({ task: 'mid' })), () => set({ task: 'mid' }))}
            </div>
            <span>예산</span>
            <div>
              {chip(!draft.budget, counted('전체', countWith({ budget: null })), () => set({ budget: null }))}
              {chip(draft.budget === 'small', counted('5억 미만', countWith({ budget: 'small' })), () => set({ budget: 'small' }))}
              {chip(draft.budget === 'mid', counted('5억~20억', countWith({ budget: 'mid' })), () => set({ budget: 'mid' }))}
              {chip(draft.budget === 'large', counted('20억 이상', countWith({ budget: 'large' })), () => set({ budget: 'large' }))}
            </div>
            <span>마감</span>
            <div>
              {chip(!draft.due, counted('전체', countWith({ due: null })), () => set({ due: null }))}
              {chip(draft.due === 'week', counted('7일 이내', countWith({ due: 'week' })), () => set({ due: 'week' }))}
              {chip(draft.due === 'pre', counted('사전규격만', countWith({ due: 'pre' })), () => set({ due: 'pre' }))}
            </div>
            <span>읽음</span>
            <div>
              {chip(draft.unread, counted('안 읽은 공고만', base.filter(isUnread).length), () => set({ unread: !draft.unread }))}
            </div>
          </div>
          <div className="detail-filter-foot">
            <button type="button" className="detail-filter-reset" onClick={() => setDraft(EMPTY_DETAIL)}>초기화</button>
            <button type="button" className="detail-filter-apply" onClick={() => { onApply(draft); setOpen(false) }}>{result.length}건 보기</button>
          </div>
        </div>
      )}
    </div>
  )
}
