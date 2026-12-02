import { api } from '../../../shared/api/httpClient'

/*
 * 회사 정보 다시 모으기(API 6.10, backend ProfileSyncController)와 국민연금 사업장 후보 확인(WorkplaceCandidateController).
 * 다시 모으기: 기업 관리자만 요청한다. 진행 중인 수집이 있으면 새로 만들지 않고 그 수집을 돌려준다. 상태는 연결 회원이면 볼 수 있다.
 * 수집이 끝난 뒤 프로필 새 판은 몇 초 늦게 생긴다(11-06 로컬 확인)
 */
export type SyncStatus = 'QUEUED' | 'PROCESSING' | 'RUNNING' | 'SUCCEEDED' | 'PARTIAL_SUCCEEDED' | 'FAILED' | 'SKIPPED' | string
export type ProfileSyncView = {
  syncId: string
  mode: 'INITIAL_BUILD' | 'REFRESH'
  jobStatus: SyncStatus
  requestedAt: string
  sourceStatuses: { source: string; status: SyncStatus; reason: string | null; startedAt: string | null; completedAt: string | null }[]
}
export const isSyncRunning = (status: SyncStatus) => status === 'QUEUED' || status === 'PROCESSING' || status === 'RUNNING'

/** sources를 비우면 전체(국세청 · 금융위 · 나라장터 · 국민연금 · NTIS · KIPRIS) */
export const requestProfileSync = (companyId: string, sources?: string[]) =>
  api<ProfileSyncView>('POST', `/companies/${companyId}/profile-syncs`, { body: { mode: 'REFRESH', ...(sources?.length ? { sources } : {}) } }).then(({ data }) => data)
export const getProfileSync = (companyId: string, syncId: string) =>
  api<ProfileSyncView>('GET', `/companies/${companyId}/profile-syncs/${syncId}`).then(({ data }) => data)

/**
 * 국민연금 사업장 후보. 국민연금은 사업자번호 앞 6자리와 상호로만 찾을 수 있어서, 자동 대조로 한 곳을 못 정했거나 틀렸으면 회원이 고른다.
 * state: UNREVIEWED(확인 전) · APPROVED(승인) · REJECTED(거절). 한 기업에 승인 사업장은 하나(승인하면 다른 승인은 거절로 바뀐다).
 * reviewedBy: 회원이 정했으면 USER와 이름, 자동 대조면 SYSTEM
 */
export type WorkplaceCandidate = {
  candidateId: string
  name: string
  regionCode: string | null
  /** 국민연금 자료 기준 월(YYYYMM) */
  dataMonth: string | null
  state: 'UNREVIEWED' | 'APPROVED' | 'REJECTED'
  reviewedBy: { type: 'USER' | 'SYSTEM'; name: string | null } | null
  reviewedAt: string | null
}
export const listWorkplaceCandidates = (companyId: string) =>
  api<WorkplaceCandidate[]>('GET', `/companies/${companyId}/workplace-candidates`).then(({ data }) => data)
/** 승인은 국민연금을 다시 조회해서 실패하면 502 EXTERNAL_API_UNAVAILABLE */
export const decideWorkplace = (companyId: string, candidateId: string, decision: 'APPROVED' | 'REJECTED') =>
  api<{ candidate: WorkplaceCandidate; dispatchRequestId: string | null }>('PUT', `/companies/${companyId}/workplace-candidates/${candidateId}`, { body: { decision } })

/** 진행 중인 수집 ID를 회사별로 기억한다(가입 응답 profileSync · 다시 모으기). 6.10은 ID로만 조회할 수 있어서 */
const syncKey = (companyId: string) => `sai42.profile-sync.${companyId}`
export const readSync = (companyId: string) => { try { return localStorage.getItem(syncKey(companyId)) } catch { return null } }
export const writeSync = (companyId: string, syncId: string | null) => { try { if (syncId) localStorage.setItem(syncKey(companyId), syncId); else localStorage.removeItem(syncKey(companyId)) } catch { /* 기억하지 못해도 동작은 같다 */ } }
