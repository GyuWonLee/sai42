import { useEffect, useState } from 'react'
import { api } from '../../../shared/api/httpClient'
import { companyIdOf } from '../../../shared/api/companyScope'
import { useStore } from '../../../app/store'

/*
 * 회사 단위 필요 정보(BE3 §14, GET /companies/{id}/required-information, 11-12).
 * 회사 정보가 없어 판정하지 못한 필수 조건을 같은 정보끼리 묶어 준다. 공고 수 · '이것만 채우면 판정되는 공고 수'는 서버 값 그대로 쓴다.
 * 연결된 회원 · 관리자만 부를 수 있다(관리자 후보는 거절)
 */
export type RequiredNoticeRef = { noticeId: string; parentNoticeId: string | null; title: string; deadline: string | null; mandatory: boolean; reanalysis: 'QUEUED' | 'PROCESSING' | null }
export type RequiredCategory = 'PERFORMANCE' | 'CERTIFICATION' | 'COMPANY_SIZE' | 'INDUSTRY_LICENSE' | 'REGION' | 'ANNUAL_REVENUE'
export type RequiredItem = {
  key: string; category: RequiredCategory | string; requestedField: string; documentType: string | null
  targets: { code: string; name: string }[]; requirement: string | null
  noticeCount: number; resolvesNoticeCount: number; notices: RequiredNoticeRef[]
}
export type RequiredInformation = {
  profileVersion: number | null
  items: RequiredItem[]
  unclassified: { requirement: string | null; noticeCount: number; notices: RequiredNoticeRef[] }[]
}

export const getRequiredInformation = (companyId: string, signal?: AbortSignal) =>
  api<RequiredInformation>('GET', `/companies/${encodeURIComponent(companyId)}/required-information`, { signal }).then(r => r.data)

// 할 일 개수 · 탭 · 판이 같은 값을 여러 번 쓴다. 한 번 받은 값을 잠깐 같이 쓴다(회사 정보를 고치고 돌아오면 다시 받는다)
let cache: { companyId: string; at: number; promise: Promise<RequiredInformation> } | null = null
const FRESH_MS = 10_000

/** 필요 정보. 부를 수 없는 사용자(로그인 전 · 관리자 후보 · 연결 없음)와 실패는 null */
export function useRequiredInformation(): RequiredInformation | null {
  const { user } = useStore()
  const companyId = (user?.verification ?? 'verified') === 'verified' ? companyIdOf(user) : null
  const [data, setData] = useState<{ companyId: string; value: RequiredInformation } | null>(null)
  useEffect(() => {
    if (!companyId) return
    let alive = true
    if (!cache || cache.companyId !== companyId || Date.now() - cache.at > FRESH_MS) cache = { companyId, at: Date.now(), promise: getRequiredInformation(companyId) }
    const mine = cache
    mine.promise.then(value => { if (alive) setData({ companyId, value }) }).catch(() => { if (cache === mine) cache = null })
    return () => { alive = false }
  }, [companyId])
  return companyId && data?.companyId === companyId ? data.value : null
}

/** 묶음 이름(회원이 채울 정보 이름). 인증 · 규모는 대상 이름을 붙인다 */
export function requiredName(item: RequiredItem): string {
  const targets = item.targets.map(t => t.name).join(' 또는 ')
  switch (item.category) {
    case 'PERFORMANCE': return '수행 실적'
    case 'CERTIFICATION': return !targets ? '인증' : targets.endsWith('인증') ? targets : `${targets} 인증`
    case 'COMPANY_SIZE': return targets ? `기업 규모(${targets})` : '기업 규모'
    case 'INDUSTRY_LICENSE': return '나라장터 등록 업종'
    case 'REGION': return '본사 소재지'
    case 'ANNUAL_REVENUE': return '매출액'
    default: return item.requirement ?? '회사 정보'
  }
}

/** 채울 곳: 회사 정보 탭(판의 묶음 이름과 같은 탭) */
export const REQUIRED_TAB: Record<string, { tab: string; group: string }> = {
  PERFORMANCE: { tab: 'records', group: '실적' },
  CERTIFICATION: { tab: 'procurement', group: '등록·인증' },
  INDUSTRY_LICENSE: { tab: 'procurement', group: '등록·인증' },
  COMPANY_SIZE: { tab: 'basic', group: '기본 정보' },
  REGION: { tab: 'basic', group: '기본 정보' },
  ANNUAL_REVENUE: { tab: 'finance', group: '재무' },
}
