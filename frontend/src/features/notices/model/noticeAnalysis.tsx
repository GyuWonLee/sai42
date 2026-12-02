import { useSyncExternalStore } from 'react'
import { useSearchParams } from 'react-router'
import type { Notice } from '../data/notices'
import { useStore } from '../../../app/store'
import { useAccess } from '../../auth/components/CompanyAccess'
import { Link } from '../../../shared/motion/NavigationMotion'
import { Button, buttonClass } from '../../../shared/ui/Button'
import { dateKo, retryText } from '../lib/noticeFormat'
import { showVerifyPrompt } from '../../auth/lib/verificationPrompt'
import { canOpenSource } from '../lib/evidenceAccess'
import { recommendationGroup } from '../lib/recommendations'

/*
 * 분석 상태(API v3 4.6 · 4.7 · 8.2 · 8.4). 백엔드가 없어서 이 파일이 BE3 분석 작업을 흉내 낸다.
 * 결과 유효성(currentValidity): NO_RESULT 분석 전 · CURRENT 결과 · REVIEW_REQUIRED 근거가 바뀌어 다시 분석(이전 결과를 흐리게)
 *   · INVALIDATED 근거 삭제 · 공고 취소로 결과를 쓰지 않음(사유만 보인다)
 * 작업 상태(jobStatus): QUEUED 접수 → PROCESSING 확인 중 → SUCCEEDED | FAILED.
 * 회사 정보에 답하면 바뀐 공고는 재분석 전달을 기다렸다가(REANALYSIS_PENDING, 대기) 다시 분석하고, 약 2.6초 뒤 새 결과로 바뀐다.
 * 상태 이름(분석 전 · 다시 분석 중 · 분석 실패 · 결과 무효)은 팀 확정 전 잠정안이다.
 * 차단(blocked): 공고문을 읽을 수 없어 분석하지 못함. 다시 시도하지 않고 원문을 직접 보게 한다.
 * 상태 문구 · 버튼은 BE 결정(11-03 C23-B): 차단 [원문 보기] · 무효화 [정보 보완] · 실패 [다시 시도].
 * 11-05 BE3 DB 잔여 계약 회신: 다시 분석 이유를 공고 변경(DB-09 채택 변경)과 회사 정보 변경으로 나누고,
 *   공고 정리 중(DB-10·15 분류 미준비) · 판정 확인 중(DB-14 사람 검토 대기)은 결과 없이 기다리는 상태로 보인다. 서버 상태 값이 정해지면 그 값으로 바꾼다.
 * 시연: 주소에 ?analysis=none|running|waiting|pending|notice-changed|preparing|reviewing|failed|invalid|blocked. 뒤에 ':n3'처럼 공고 id를 붙이면 그 공고만 바꾼다
 */
export type Validity = 'NO_RESULT' | 'CURRENT' | 'REVIEW_REQUIRED' | 'INVALIDATED'
export type JobStatus = 'NOT_REQUESTED' | 'QUEUED' | 'PROCESSING' | 'SUCCEEDED' | 'FAILED'
/** stopped: 회사 정보가 없어 채점 전에 판정을 멈춤(API 8.2 pendingEligibility, 11-10 BE3 합의). 결과 대신 멈춘 조건을 보인다 */
export type AnalysisKind = 'current' | 'none' | 'running' | 'rerunning' | 'preparing' | 'reviewing' | 'stopped' | 'failed' | 'invalid' | 'blocked'
/** 다시 분석하는 이유: 회사 정보가 바뀜(기본) · 공고 내용이 바뀜(정정 · 채택 변경, DB-09) */
export type RerunCause = 'COMPANY' | 'NOTICE'

export type Analysis = {
  kind: AnalysisKind
  validity: Validity
  job: JobStatus
  /** 진행 단계: 0 접수 · 재분석 대기, 1 확인 중 */
  step: 0 | 1
  /** 화면에 그릴 공고: 다시 분석하는 동안은 이전 결과 */
  shown: Notice
  /** 이전 결과를 흐리게 그린다(다시 분석 중 · 다시 분석 실패) */
  stale: boolean
  /** 판정 결과를 보여 줄 수 있는지(현재 결과 또는 흐린 이전 결과) */
  hasResult: boolean
  /** 결과 무효 사유: 공고 취소일 때만 있다. 없으면 회사 자료가 바뀐 무효화 */
  reason?: string
  /** 다시 분석하는 이유(rerunning일 때) */
  cause: RerunCause
  /** 분석 요청 · 다시 시도를 누를 수 있는지: 관리자 후보 · 승인 대기는 못 한다(API 8.4 403), 취소 공고는 다시 분석하지 않는다 */
  canRequest: boolean
  submitting?: boolean
  /** 다시 시도할 수 있는지(API 8.3 failure.error.retryable): true · false · null(서버가 알려 주지 않음). 취소 공고는 false */
  retryable: boolean | null
  /** 누를 수 없을 때 이유 */
  note: string
  request: () => void
}

/** retryable: 실패했을 때 서버가 다시 시도할 수 있다고 했는지. 시연에서 비워 두면 true, null은 서버가 알려 주지 않은 경우(BE3 FE-04) */
// hold: 판정 전에 기다리는 일. PREPARING 공고 정리(분류 · 대표 마감) 미준비, REVIEW 사람이 판정을 검토 중. 둘 다 결과를 보이지 않는다
type Entry = { validity: Validity; job: JobStatus; pending?: boolean; held?: Notice; reason?: string; retryable?: boolean | null; blocked?: boolean; cause?: RerunCause; hold?: 'PREPARING' | 'REVIEW' | 'ELIGIBILITY' }

const QUEUE_MS = 900
const DONE_MS = 2600
const reducedMotion = () => typeof window !== 'undefined' && !!window.matchMedia?.('(prefers-reduced-motion: reduce)').matches

// 이 화면을 연 동안만 기억한다(새로 고치면 모두 현재 결과)
const entries = new Map<string, Entry>()
const timers = new Map<string, number[]>()
const last = new Map<string, { sig: string; notice: Notice }>()
// 분석 요청 · 다시 시도를 누른 공고: 주소의 시연 상태로 더는 덮지 않는다
const touched = new Set<string>()
let scope: string | null = null
let version = 0
const listeners = new Set<() => void>()
const emit = () => {
  version++
  listeners.forEach((l) => l())
}
const subscribe = (l: () => void) => {
  listeners.add(l)
  return () => {
    listeners.delete(l)
  }
}
const snapshot = () => version

function stop(id: string) {
  timers.get(id)?.forEach(clearTimeout)
  timers.delete(id)
}

/** 작업 하나: 접수(QUEUED) → 0.9초 뒤 확인 중(PROCESSING) → 2.6초에 끝(SUCCEEDED, 새 결과). 움직임 줄이기 설정이면 바로 끝 */
function run(id: string, start: Entry, done?: () => void, silent = false) {
  stop(id)
  if (reducedMotion()) {
    entries.delete(id)
    done?.()
    if (!silent) emit()
    return
  }
  entries.set(id, start)
  timers.set(id, [
    window.setTimeout(() => {
      const e = entries.get(id)
      if (e) entries.set(id, { ...e, pending: false, job: 'PROCESSING' })
      emit()
    }, QUEUE_MS),
    window.setTimeout(() => {
      entries.delete(id)
      timers.delete(id)
      done?.()
      emit()
    }, DONE_MS),
  ])
  if (!silent) emit()
}

const signature = (n: Notice) => `${n.status}|${n.quals.map((q) => q.state).join(',')}`

/**
 * 회사 정보가 바뀌어 판정이 달라진 공고를 찾는다(4.7 근거 수정 → REVIEW_REQUIRED). 그리는 중에 부르지만 알림은 보내지 않는다:
 * 같은 렌더에서 다른 화면도 이 값을 그대로 읽는다. 계정이 바뀌면 처음부터
 */
function sync(notices: Notice[], key: string) {
  if (key !== scope) {
    if (scope !== null) {
      timers.forEach((ts) => ts.forEach(clearTimeout))
      timers.clear()
      entries.clear()
    }
    scope = key
    last.clear()
    touched.clear()
    notices.forEach((n) => last.set(n.id, { sig: signature(n), notice: n }))
    return
  }
  for (const n of notices) {
    const sig = signature(n)
    const prev = last.get(n.id)
    last.set(n.id, { sig, notice: n })
    if (!prev || prev.sig === sig) continue
    // 이전 결과는 그대로 붙잡아 두고(다시 바뀌어도 처음 결과), 재분석 전달 대기 → 다시 분석
    const held = entries.get(n.id)?.held ?? prev.notice
    run(n.id, { validity: 'REVIEW_REQUIRED', job: 'QUEUED', pending: true, held }, undefined, true)
  }
}

const scopeKey = (user: { bizNo?: string; id?: string; example?: boolean } | null) => `${user?.bizNo}:${user?.id}:${user?.example}`

type Forced = 'none' | 'running' | 'waiting' | 'pending' | 'notice-changed' | 'preparing' | 'reviewing' | 'reviewing-previous' | 'stopped' | 'failed' | 'failed-fixed' | 'failed-unknown' | 'failed-current' | 'invalid' | 'blocked'
const FORCED: Forced[] = ['none', 'running', 'waiting', 'pending', 'notice-changed', 'preparing', 'reviewing', 'reviewing-previous', 'stopped', 'failed', 'failed-fixed', 'failed-unknown', 'failed-current', 'invalid', 'blocked']
function forcedEntry(param: string | null, n: Notice): Entry | undefined {
  if (!param) return undefined
  const [kind, only] = param.split(':') as [Forced, string | undefined]
  if (!FORCED.includes(kind) || (only && only !== n.id) || touched.has(n.id)) return undefined
  return ({
    none: { validity: 'NO_RESULT', job: 'NOT_REQUESTED' },
    running: { validity: 'NO_RESULT', job: 'PROCESSING' },
    waiting: { validity: 'REVIEW_REQUIRED', job: 'QUEUED', pending: true, held: n },
    pending: { validity: 'REVIEW_REQUIRED', job: 'PROCESSING', held: n },
    // 공고 내용이 바뀌어(정정 · 채택 변경) 다시 분석: 이전 결과는 흐리게(API 3.14 REVIEW_REQUIRED), 이유만 공고 쪽으로
    'notice-changed': { validity: 'REVIEW_REQUIRED', job: 'PROCESSING', held: n, cause: 'NOTICE' },
    // 공고 정리(분류 · 대표 마감)가 끝나지 않아 아직 판정하지 않음
    preparing: { validity: 'NO_RESULT', job: 'QUEUED', hold: 'PREPARING' },
    // AI 판단을 사람이 검토하는 중: 끝나기 전에는 결과를 보여 주지 않는다
    reviewing: { validity: 'NO_RESULT', job: 'PROCESSING', hold: 'REVIEW' },
    // 검토 중인데 이전에 확정된 결과가 있음(11-06 BE3 회신): 이전 결과를 흐리게 보이고 확인 중 안내를 눈에 띄게
    'reviewing-previous': { validity: 'REVIEW_REQUIRED', job: 'PROCESSING', hold: 'REVIEW', held: n },
    // 회사 정보가 없어 채점 전에 멈춤(pendingEligibility): 게시 결과 없음, 멈춘 조건만
    stopped: { validity: 'NO_RESULT', job: 'SUCCEEDED', hold: 'ELIGIBILITY' },
    failed: { validity: 'REVIEW_REQUIRED', job: 'FAILED', held: n },
    // 서버가 다시 시도할 수 없다고 한 실패(retryable=false)와, 알려 주지 않은 실패(null). 둘 다 [다시 시도]를 숨긴다
    'failed-fixed': { validity: 'NO_RESULT', job: 'FAILED', retryable: false },
    'failed-unknown': { validity: 'NO_RESULT', job: 'FAILED', retryable: null },
    // 다시 분석은 실패했지만 기존 결과가 여전히 유효(CURRENT): 결과를 그대로 보이고 실패는 변경 이력에만 남긴다(예시 화면에는 변경 이력 화면이 아직 없다)
    'failed-current': { validity: 'CURRENT', job: 'FAILED' },
    // 회사 자료가 바뀌어 이전 결과를 쓸 수 없음(예: 판정에 쓴 실적증명서를 자료함에서 삭제). reason은 공고 취소 때만 쓴다
    invalid: { validity: 'INVALIDATED', job: 'NOT_REQUESTED' },
    // 공고문을 읽을 수 없음: 다시 시도해도 같아서 [다시 시도] 대신 [원문 보기]
    blocked: { validity: 'NO_RESULT', job: 'FAILED', blocked: true, retryable: false },
  } satisfies Record<Forced, Entry>)[kind]
}

/** 관심 분야 안 공고는 시스템이 알아서 분석한다. 밖은 요청해야 분석한다(API 8.2 OUTSIDE_CURRENT_INTEREST_SCOPE) */
const inInterestScope = (n: Notice, fields: string[]) => n.tags.some((t) => fields.includes(t))

/** 분석 흉내의 입력: 예시 저장소의 공고 · 계정 · 판정한 공고 · 관심 분야, 주소의 시연 상태(?analysis=) */
export type AnalysisSource = { notices: Notice[]; user: { bizNo?: string; id?: string; example?: boolean } | null; judged: readonly string[]; fields: readonly string[]; forced: string | null }

/** 공고 하나의 분석 상태 계산(화면 훅 useAnalysis와 시연 가짜 서버가 같이 쓴다) */
function analysisCore(notice: Notice, src: AnalysisSource, auto = false) {
  sync(src.notices, scopeKey(src.user))
  const current = src.notices.find((n) => n.id === notice.id) ?? notice
  const analysed = !current.awaitingAnalysis && (auto || src.judged.includes(current.id) || inInterestScope(current, [...src.fields]))
  let e: Entry = current.awaitingAnalysis ? { validity: 'NO_RESULT', job: 'NOT_REQUESTED' } : entries.get(current.id) ?? forcedEntry(src.forced, current) ?? (analysed ? { validity: 'CURRENT', job: 'SUCCEEDED' } : { validity: 'NO_RESULT', job: 'NOT_REQUESTED' })
  // 취소된 공고: 결과를 현재 판정으로 쓰지 않고 다시 분석하지도 않는다(API 7.8 NOTICE_CANCELLED)
  if (current.cancelled) e = { validity: 'INVALIDATED', job: 'NOT_REQUESTED', reason: `${dateKo(current.cancelled.date)}에 공고가 취소되었습니다. 취소된 공고는 다시 분석하지 않습니다.` }
  // 아직 분석하지 않은 공고는 근거가 바뀌어도 보여 줄 이전 결과가 없다
  else if (!analysed && e.validity === 'REVIEW_REQUIRED') e = { validity: 'NO_RESULT', job: e.job === 'FAILED' ? 'FAILED' : 'NOT_REQUESTED' }
  const active = e.job === 'QUEUED' || e.job === 'PROCESSING'
  const kind: AnalysisKind =
    e.blocked && !current.cancelled ? 'blocked'
    : e.hold && !current.cancelled ? (e.hold === 'PREPARING' ? 'preparing' : e.hold === 'ELIGIBILITY' ? 'stopped' : 'reviewing')
    : e.validity === 'INVALIDATED' ? (active ? 'running' : 'invalid')
    // 실패만으로 유효한 결과를 숨기거나 흐리게 하지 않는다(BE3 회신: CURRENT + FAILED는 정상 표시)
    : e.job === 'FAILED' && e.validity !== 'CURRENT' ? 'failed'
    : e.validity === 'REVIEW_REQUIRED' ? 'rerunning'
    : e.validity === 'NO_RESULT' ? (active ? 'running' : 'none')
    : 'current'
  const stale = e.validity === 'REVIEW_REQUIRED' && (kind === 'rerunning' || kind === 'failed' || kind === 'reviewing')
  const shown = stale ? e.held ?? current : current
  return { current, e, kind, stale, shown }
}

/** 분석 요청(API 8.4 흉내). 끝나면 done(판정한 공고에 넣기) */
function requestCore(core: ReturnType<typeof analysisCore>, done: () => void) {
  const { current, kind, stale, shown } = core
  touched.add(current.id)
  if (kind === 'invalid') run(current.id, { validity: 'INVALIDATED', job: 'QUEUED' }, done)
  else if (stale) run(current.id, { validity: 'REVIEW_REQUIRED', job: 'QUEUED', held: shown }, done)
  else if (kind === 'none' || kind === 'failed') run(current.id, { validity: 'NO_RESULT', job: 'QUEUED' }, done)
}

/** 시연 가짜 서버용(11-11): 화면이 아니라 데이터 통로에서 같은 분석 흉내를 쓴다 */
export const demoAnalysis = {
  state: (notice: Notice, src: AnalysisSource) => {
    const core = analysisCore(notice, src)
    return { ...core, job: (core.e.pending ? 'QUEUED' : core.e.job) as JobStatus, validity: core.e.validity, hasResult: core.kind === 'current' || core.stale }
  },
  request: (notice: Notice, src: AnalysisSource, done: () => void) => requestCore(analysisCore(notice, src), done),
}

/** 분석 요약(요약 일괄 조회와 같은 모양) */
export function demoAnalysisSummary(n: Notice, src: AnalysisSource) {
  const s = demoAnalysis.state(n, src)
  const group = recommendationGroup(s.shown)
  return {
    noticeId: n.id, jobStatus: s.job, currentValidity: s.validity,
    recommendationGroup: !s.hasResult ? null : group !== 'EXCLUDED' ? group : s.shown.status === 'no' ? 'EXCLUDED_ELIGIBILITY' : 'EXCLUDED_TASK_FIT',
    eligibilityStatus: null, taskFit: null, representativeReason: null,
  }
}

/**
 * 공고 하나의 분석 상태. auto: 홈 맞춤 공고처럼 시스템이 자동으로 분석한 목록(늘 결과가 있다)
 */
export function useAnalysis(notice: Notice, { auto = false }: { auto?: boolean } = {}): Analysis {
  const store = useStore()
  const { status, locked, note } = useAccess()
  const [params] = useSearchParams()
  useSyncExternalStore(subscribe, snapshot, snapshot)
  const core = analysisCore(notice, { notices: store.notices, user: store.user, judged: store.judged ?? [], fields: store.fields, forced: params.get('analysis') }, auto)
  const { current, e, kind, stale, shown } = core
  // 관리자 후보는 눌러 볼 수 있고, 누르면 회사 확인을 권하는 창이 뜬다(승인 대기는 막는다)
  const asksVerify = status === 'candidate'
  // 서버 관심 분야 공고(awaitingAnalysis)는 BE3가 관심 분야 범위를 알아서 분석하므로 여기서 요청하지 않는다
  const canRequest = (!locked || asksVerify) && !current.cancelled && !current.awaitingAnalysis
  const request = () => {
    if (!canRequest) return
    if (asksVerify) return showVerifyPrompt('분석하기')
    requestCore(core, () => store.markJudged([current.id]))
  }
  return {
    kind,
    validity: e.validity,
    job: e.pending ? 'QUEUED' : e.job,
    step: e.pending || e.job === 'QUEUED' ? 0 : 1,
    shown,
    stale,
    hasResult: kind === 'current' || stale,
    reason: e.reason,
    cause: e.cause ?? 'COMPANY',
    canRequest,
    retryable: current.cancelled ? false : e.retryable === undefined ? true : e.retryable,
    note: current.cancelled ? '취소된 공고는 분석하지 않습니다.' : locked ? note : '',
    request,
  }
}

/** 목록을 그릴 공고로 바꾼다: 다시 분석하는 동안은 이전 결과(홈 카드가 새 결과가 나온 뒤에 자리를 옮기게) */
export function useShownNotices(list: Notice[]): Notice[] {
  const store = useStore()
  useSyncExternalStore(subscribe, snapshot, snapshot)
  sync(store.notices, scopeKey(store.user))
  return list.map((n) => {
    const e = entries.get(n.id)
    return e?.held && e.validity === 'REVIEW_REQUIRED' ? e.held : n
  })
}

/** 처음 분석 중인 작업의 상태(전체 공고의 '자격 확인'이 쓴다). 없으면 null */
export function useAnalysisJob(id: string): 'QUEUED' | 'PROCESSING' | null {
  useSyncExternalStore(subscribe, snapshot, snapshot)
  const e = entries.get(id)
  if (!e || e.validity === 'REVIEW_REQUIRED' || (e.job !== 'QUEUED' && e.job !== 'PROCESSING')) return null
  return e.pending ? 'QUEUED' : e.job
}

/** 분석을 요청한다(API 8.4 POST → 202 QUEUED → 상태 조회). 끝나면 done */
export function requestAnalysis(id: string, done: () => void) {
  touched.add(id)
  run(id, { validity: 'NO_RESULT', job: 'QUEUED' }, done)
}

/** 카드 · 요약에 쓰는 짧은 상태 이름 */
export function analysisLabel(a: Pick<Analysis, 'kind' | 'step' | 'reason'>) {
  return ({ current: '', none: '분석 전', running: a.step === 0 ? '분석 요청 접수' : '분석 중', rerunning: a.step === 0 ? '다시 분석 대기' : '다시 분석 중', preparing: '공고 정리 중', stopped: '회사 정보 필요', reviewing: '판정 확인 중', failed: '분석 실패', invalid: a.reason ? '결과 무효' : '다시 확인 필요', blocked: '분석 불가' } satisfies Record<AnalysisKind, string>)[a.kind]
}

/** BE 결정(11-03 C23-B) 문구. 홈 목록(일괄 조회 8.5)도 같은 문장을 쓴다 */
export const BLOCKED_TEXT = '공고문을 읽을 수 없습니다. 공고 원문을 직접 확인해 주세요.'
export const INVALID_TEXT = '회사 자료가 바뀌어 다시 확인이 필요합니다.'
/** 이전 결과가 없는 실패: 다시 시도할 수 있으면 그 안내만, 없거나 모르면 실패를 먼저 알린다 */
export const failedText = (retryable: boolean | null) => retryable === true ? retryText(true) : `분석을 완료하지 못했습니다. ${retryText(retryable)}`

/**
 * 상태별로 누를 것: 분석 요청 · 다시 시도는 단추(request), 정보 보완 · 원문 보기는 다른 화면으로 가는 링크.
 * 취소 공고의 무효와 다시 시도할 수 없는 실패는 누를 것이 없다
 */
export function analysisAction(a: Analysis): { label: string; to?: string } | null {
  if (a.kind === 'none') return { label: '분석하기' }
  if (a.kind === 'failed' && a.retryable) return { label: '분석 재시도' }
  if (a.kind === 'invalid' && !a.reason) return { label: '정보 보완', to: '/company' }
  if (a.kind === 'blocked' && canOpenSource(a.shown)) return { label: '원문 보기', to: `/notices/${a.shown.id}?tab=files#notice-details` }
  return null
}

/** 상태를 풀어 쓴 한 문장 */
export function analysisText(a: Analysis, qualCount: number) {
  switch (a.kind) {
    case 'none': return '아직 우리 회사 기준으로 분석하지 않은 공고입니다. 분석하면 참가자격과 과업을 확인합니다.'
    case 'running': return a.step === 0 ? '분석 요청을 받았습니다. 곧 확인을 시작합니다.' : (qualCount > 0 ? `참가자격 ${qualCount}개와 핵심 과업을 확인하고 있습니다.` : '참가자격과 핵심 과업을 확인하고 있습니다.')
    case 'rerunning': return a.cause === 'NOTICE'
      ? (a.step === 0 ? '공고 내용이 바뀌어 다시 분석을 기다리고 있습니다. 아래는 이전 결과입니다.' : '공고 내용이 바뀌어 다시 확인하고 있습니다. 아래는 이전 결과입니다.')
      : (a.step === 0 ? '회사 정보가 바뀌어 다시 분석을 기다리고 있습니다. 아래는 이전 결과입니다.' : '바뀐 회사 정보로 다시 분석하고 있습니다. 아래는 이전 결과입니다.')
    case 'preparing': return '공고를 정리하고 있습니다. 끝나면 판정합니다.'
    case 'stopped': return '회사 정보가 없어 판정을 멈춘 조건이 있습니다. 채우면 이어서 판정합니다.'
    case 'reviewing': return a.stale ? '새 판정 결과를 확인하고 있습니다. 아래는 이전 결과입니다.' : '판정 결과를 확인하고 있습니다. 확인이 끝나면 결과를 보여 드립니다.'
    case 'failed': return a.stale
      ? `다시 분석하지 못했습니다. 아래 이전 결과가 지금도 맞는지 확인이 필요합니다.${a.retryable === true ? '' : ` ${retryText(a.retryable)}`}`
      : failedText(a.retryable)
    case 'invalid': return a.reason ? `${a.reason} 현재 확인할 수 있는 결과가 없습니다.` : INVALID_TEXT
    case 'blocked': return BLOCKED_TEXT
    default: return ''
  }
}

/** 진행 표시: 점 두 개가 차례로 채워진다(접수 → 확인 중) */
export function AnalysisDots({ step }: { step: 0 | 1 }) {
  return (
    <span aria-hidden className="analysis-dots">
      {[0, 1].map((i) => <span key={i} data-on={i <= step || undefined} />)}
    </span>
  )
}

/**
 * 분석 상태 안내: 결과가 지금 것이 아닐 때 요약 칸 맨 위에 둔다. 상태 이름 · 풀어 쓴 문장 · 누를 것(분석 요청 · 다시 시도 · 다시 분석)
 */
export function AnalysisNote({ analysis: a, qualCount, className = '' }: { analysis: Analysis; qualCount: number; className?: string }) {
  if (a.kind === 'current') return null
  const busy = a.kind === 'running' || a.kind === 'rerunning' || a.kind === 'preparing' || a.kind === 'reviewing'
  const action = analysisAction(a)
  return (
    <div className={`analysis-note ${className}`} data-kind={a.kind} data-stale={a.stale || undefined} role="status">
      <strong>{busy && <AnalysisDots step={a.step} />}{analysisLabel(a)}</strong>
      <span className="analysis-note-text">{analysisText(a, qualCount)}</span>
      {/* 원문 보기는 누구나. 나머지는 누를 수 없으면(승인 대기 · 조회 전용) 흐린 단추를 남기지 않고 쓸 수 있게 되는 방법만 알린다 */}
      {action && (a.kind === 'blocked' || a.canRequest || a.note) && (
        <span className="analysis-note-action">
          {a.kind === 'blocked' || (a.canRequest && !(action.to && a.note))
            ? action.to ? <Link className={buttonClass('line', 'md')} to={action.to} replace={a.kind === 'blocked'}>{action.label}</Link> : <Button variant="line" size="md" type="button" disabled={a.submitting} aria-busy={a.submitting} onClick={a.request}>{a.submitting ? '요청 중' : action.label}</Button>
            : <span className="analysis-note-why">{a.note}</span>}
        </span>
      )}
    </div>
  )
}
