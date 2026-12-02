import { useCallback, useEffect, useState } from 'react'
import { ApiError } from '../../../shared/api/httpClient'
import type { Notice, ServerRecommendation, Status } from '../../notices/data/notices'
import { getProfileSync, isSyncRunning, readSync, writeSync } from '../../company/api/profileSyncApi'
import { noticeAnalysisApi, type RecommendationCard, type RecommendationProgress } from '../../notices/api/noticeAnalysisApi'

/*
 * 서버 맞춤 공고(API 8.1, 11-11). 카드 틀은 시연과 같고 데이터만 서버 카드로 바꿔 넣는다.
 * - 순서는 서버 순서 그대로(순위 번호는 보이지 않는다). 그룹 · 이유 · 점수도 받은 값 그대로
 * - 적합도는 8.2 상세와 같은 서버 총점(score.total)
 * - 추정가격(amount, 7.1과 같은 값) · 참가자격 충족률(eligibilitySummary) · 유사 실적 건수(relatedProjectCount)는 11-11 BE3 추가. 없으면(null) '확인 전'
 */
const ELIGIBILITY_STATUS: Record<string, Status> = {
  SATISFIED: 'active', ACTION_REQUIRED: 'conditional', COMPANY_INFO_REQUIRED: 'check', SOURCE_REVIEW_REQUIRED: 'check', PARTICIPATION_RESTRICTED: 'no',
}
const GROUPS = ['PRIORITY_REVIEW', 'FIT_REVIEW', 'CHECK_BEFORE_REVIEW', 'ENRICHMENT_REQUIRED']

const kstDate = (iso: string) => new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Seoul' }).format(new Date(iso))

export function recommendationNotice(card: RecommendationCard): Notice {
  const group = (GROUPS.includes(card.group) ? card.group : 'EXCLUDED') as ServerRecommendation['group']
  const score = card.score && Number.isFinite(card.score.total) ? card.score.total : null
  const reason = card.representativeReason?.trim() ?? ''
  return {
    id: card.noticeId, parentNoticeId: card.parentNoticeId, title: card.title, summary: '', agency: card.organization,
    budget: card.amount && Number.isFinite(card.amount.value) ? card.amount.value : Number.NaN,
    stage: card.representativeDeadline?.type === 'PRE_SPEC_OPINION' ? '사전규격' : '본공고',
    posted: '', deadline: card.representativeDeadline ? kstDate(card.representativeDeadline.at) : null,
    status: ELIGIBILITY_STATUS[card.eligibilityStatus] ?? 'check',
    reason, why: reason, pitch: reason, fix: '', tags: [], recordIds: [],
    contract: '', joint: '', period: '', quals: [], tasks: [], evals: [],
    outline: { purpose: '', scope: [], skills: [] }, files: [], doc: '', history: [],
    bidNoticeNumber: '', order: '', noticeStatus: 'OPEN', region: null, serviceScope: 'IN',
    pendingCorrection: card.pendingNoticeCorrection ? { order: card.pendingNoticeCorrection.order ?? '', detectedAt: card.pendingNoticeCorrection.detectedAt, changedFields: card.pendingNoticeCorrection.changedFields } as Notice['pendingCorrection'] : undefined,
    server: {
      group, score, eligibilityStatus: card.eligibilityStatus, taskFit: card.taskFit,
      eligibility: card.eligibilitySummary && card.eligibilitySummary.total >= 0 ? card.eligibilitySummary : null,
      relatedProjects: typeof card.relatedProjectCount === 'number' ? card.relatedProjectCount : null,
    },
  }
}

/** 8.1을 끝까지(100건씩) 받는다. companyId가 없으면 부르지 않는다 */
export function useServerRecommendations(companyId: string | null) {
  const [attempt, setAttempt] = useState(0)
  const [state, setState] = useState<{ companyId: string; notices: Notice[]; progress: RecommendationProgress; error: Error | null } | null>(null)
  useEffect(() => {
    if (!companyId) return
    const controller = new AbortController()
    ;(async () => {
      const cards: RecommendationCard[] = []
      let cursor: string | null = null
      let progress: RecommendationProgress = { queued: 0, processing: 0, interestConfigured: true }
      for (let page = 0; page < 10; page++) {
        const result = await noticeAnalysisApi.recommendations(companyId, { cursor, size: 100 }, controller.signal)
        cards.push(...result.items); progress = result.analysisState
        if (!result.hasNext || !result.nextCursor) break
        cursor = result.nextCursor
      }
      if (!controller.signal.aborted) setState({ companyId, notices: cards.map(recommendationNotice), progress, error: null })
    })().catch(error => {
      if (!controller.signal.aborted) setState(previous => ({ companyId, notices: previous?.companyId === companyId ? previous.notices : [], progress: previous?.progress ?? { queued: 0, processing: 0, interestConfigured: true }, error: error instanceof Error ? error : new Error('맞춤 공고를 불러오지 못했습니다.') }))
    })
    return () => controller.abort()
  }, [companyId, attempt])
  const current = companyId && state?.companyId === companyId ? state : null
  return {
    notices: current?.notices ?? [],
    progress: current?.progress ?? null,
    loaded: !!current,
    error: current?.error ?? null,
    reload: useCallback(() => setAttempt(value => value + 1), []),
  }
}

/**
 * 회사 정보 수집 중인지(6.10). 가입 때 기억해 둔 수집 ID가 있을 때만 부른다. 끝났거나 조회가 안 되면 ID를 지우고 false.
 * 6.10은 ID로만 조회돼서, 가입한 브라우저가 아니면 수집 중을 알 수 없다
 */
export function useProfileSyncing(companyId: string | null) {
  const [attempt, setAttempt] = useState(0)
  const [state, setState] = useState<{ companyId: string; syncing: boolean } | null>(null)
  useEffect(() => {
    if (!companyId) return
    const syncId = readSync(companyId)
    if (!syncId) { setState({ companyId, syncing: false }); return }
    let alive = true
    getProfileSync(companyId, syncId).then(view => {
      const syncing = isSyncRunning(view.jobStatus)
      if (!syncing) writeSync(companyId, null)
      if (alive) setState({ companyId, syncing })
    }).catch(error => {
      // 이 수집이 없을 때(404 · 403)만 기억한 ID를 지운다. 잠깐의 오류(401 · 503 · 네트워크)는 다음에 다시 본다
      if (error instanceof ApiError && (error.status === 404 || error.status === 403)) writeSync(companyId, null)
      if (alive) setState({ companyId, syncing: false })
    })
    return () => { alive = false }
  }, [companyId, attempt])
  const current = companyId && state?.companyId === companyId ? state : null
  return { syncing: !!current?.syncing, loaded: !!current, reload: useCallback(() => setAttempt(value => value + 1), []) }
}
