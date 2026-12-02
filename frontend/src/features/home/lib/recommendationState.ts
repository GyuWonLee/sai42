import { useEffect, useRef } from 'react'

/*
 * 가입 직후 맞춤 공고가 빈 이유(11-10 BE3 협의, FE 회신 A안).
 * 8.1 추천 목록 응답에 회사 단위 `analysisState`가 함께 온다. 목록이 비었을 때만 이 값으로 화면을 나눈다.
 * 다섯 가지를 이 순서로 본다.
 * - collecting: 회사 프로필 수집 중(BE1 가입 응답 profileSync · 6.10 조회) → 20초마다 다시 본다
 * - no-interest: 관심 분야 없음 → 관심 분야 안내
 * - preparing: 기다리거나 돌고 있는 분석이 있음 → 추천 준비 중(20초마다 8.1을 다시 부른다)
 * - needs-info: 분석은 끝났지만 회사 정보가 모자란 공고만 있음(8.2 COMPANY_INFO_REQUIRED, 그룹 ④) → 먼저 채울 정보
 * - none: 맞는 공고 0건 → 먼저 채울 정보
 */
export type RecommendationAnalysisState = {
  queued: number
  processing: number
  interestConfigured: boolean
  /** BE1 profileSync가 아직 돌고 있는지(8.1 값이 아니라 가입 응답 · 6.10에서 따로 받는다) */
  profileSyncing?: boolean
  /** 분석은 끝났지만 회사 정보가 모자라 판정하지 못한 공고 수(그룹 ④) */
  needsInfo?: number
}

export type RecommendationEmptyReason = 'collecting' | 'no-interest' | 'preparing' | 'needs-info' | 'none'

export const RECOMMENDATION_POLL_MS = 20_000

export function recommendationEmptyReason(state: RecommendationAnalysisState): RecommendationEmptyReason {
  if (state.profileSyncing) return 'collecting'
  if (!state.interestConfigured) return 'no-interest'
  if (state.queued + state.processing > 0) return 'preparing'
  if (state.needsInfo) return 'needs-info'
  return 'none'
}

/** 다시 불러오며 기다리는 상태(수집 중 · 추천 준비 중) */
export const isWaitingReason = (reason: RecommendationEmptyReason | null) => reason === 'collecting' || reason === 'preparing'

/** 개발 · 시연에서 빈 화면을 바로 열어 보는 값(?reco=collecting | no-interest | preparing | needs-info | none) */
export function forcedRecommendationState(value: string | null): RecommendationAnalysisState | undefined {
  if (value === 'collecting') return { queued: 0, processing: 0, interestConfigured: true, profileSyncing: true }
  if (value === 'needs-info') return { queued: 0, processing: 0, interestConfigured: true, needsInfo: 6 }
  if (value === 'preparing') return { queued: 12, processing: 3, interestConfigured: true }
  if (value === 'no-interest') return { queued: 0, processing: 0, interestConfigured: false }
  if (value === 'none') return { queued: 0, processing: 0, interestConfigured: true }
  return undefined
}

/** 추천 준비 중일 때만 정해진 간격으로 다시 부른다. 준비가 끝나거나 화면을 떠나면 멈춘다 */
export function usePollWhilePreparing(preparing: boolean, refetch: () => void, intervalMs = RECOMMENDATION_POLL_MS) {
  const latest = useRef(refetch)
  latest.current = refetch
  useEffect(() => {
    if (!preparing) return
    const timer = window.setInterval(() => latest.current(), intervalMs)
    return () => window.clearInterval(timer)
  }, [preparing, intervalMs])
}
