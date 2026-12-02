import { api } from '../../../shared/api/httpClient'
import { syncMemberItems } from './profileItemApi'

/*
 * 기업 프로필 조회(API 6.9, BE1 FE 연동 안내 11-03 2.5). 서버 응답 모양 그대로의 타입이다.
 * 화면은 이 모양을 lib/profileFacts.ts에서 칸(라벨 · 보이는 글자 · 출처)으로 바꿔 그린다.
 * 서버 계정은 실제 API를, 예시 계정(시연)은 같은 모양의 가짜 응답(data/profilePreview.ts)을 같은 통로로 받는다
 */
export type MissingReason = 'SOURCE_NOT_PROVIDED' | 'NO_RECORD' | 'NOT_COLLECTED' | 'COLLECTION_FAILED' | 'NOT_ENTERED'
export type ProfileItemView = {
  itemId: string
  field: string
  scope: Record<string, unknown>
  /** 항목마다 모양이 다르다(글자 · 숫자 · 객체 · 목록). field 이름을 보고 바꾼다 */
  value: unknown
  sourceType: string
  sourceLabel: string
  effectiveDate: string | null
  lastCheckedAt: string | null
  verificationStatus: string
  resolutionStatus: string
  updatedBy: { name: string } | null
  updatedAt: string | null
  /** 대표값이 아닌 쪽(otherValue)과 그 출처 · 확인 시각 · 입력자 */
  conflict: { code: 'PUBLIC_REQUIRED' | 'PUBLIC_CHANGED_AFTER_CONFIRM'; otherValue: unknown; otherSourceLabel?: string | null; otherCheckedAt?: string | null; otherUpdatedBy?: { name: string } | null } | null
  /**
   * 회원이 넣은 값의 직접 보완 항목(6.11) 번호 · 판(BE1 194, 11-08). 수정 · 삭제는 이것으로 한다(위 itemId는 대표값 번호라 쓰지 않는다).
   * 공공 값만이면 null. 공공 값과 충돌해 '다른 쪽 값'으로 보이는 회원 값도 여기 온다
   */
  memberItem?: MemberItem | null
}
export type MemberItem = { itemId: string; itemVersion: number }
export type ProfileSectionView = {
  code: 'BASIC' | 'WORKFORCE' | 'PROCUREMENT' | 'FINANCE' | 'PATENTS'
  items: ProfileItemView[]
  missing: { field: string; reason: MissingReason }[]
  /** 재무(FINANCE)만: 회계연도별 항목. 재무 항목은 items가 아니라 여기 온다(11-06 backend) */
  fiscalYears?: { fiscalYear: number; items: ProfileItemView[] }[]
  sources: { source: string; state?: string; status?: string }[]
}
export type ProfileView = {
  businessRegistrationNo: string
  dataBasis: 'PUBLIC_ONLY' | 'COMPANY_SHARED'
  /** 확정 전이면 null(섹션이 비어 있다) */
  profileVersion: number | null
  basisAt: string | null
  lastSyncAt: string | null
  sections: ProfileSectionView[]
  performance: { procurement: PerformanceView[]; rnd: PerformanceView[]; other: PerformanceView[]; sources: unknown[] }
}

/**
 * 수행 실적 한 건(API 6.9 performance, backend PerformanceRecord). 회원이 넣은 실적은 recordId가 곧 직접 보완 항목 ID다(수정 · 삭제에 쓴다).
 * amountScope: amount가 계약 전체(TOTAL_CONTRACT)인지 우리 몫(COMPANY_SHARE)인지, 모르면 UNKNOWN
 */
export type PerformanceView = {
  recordId: string
  type: 'PROCUREMENT_CONTRACT' | 'RND_PROJECT' | 'OTHER_PROJECT'
  title: string
  agencyName: string | null
  amount: number | null
  startDate: string | null
  endDate: string | null
  sourceType: string
  verificationStatus: string
  partyRole: string | null
  shareRate: number | null
  amountScope: 'TOTAL_CONTRACT' | 'COMPANY_SHARE' | 'UNKNOWN'
  totalAmount?: number | null
  /** 판정용 날짜 · 상태(11-11 BE1, BE3 010). 계약일은 실제 계약 체결일만, 완료 상태 · 완료일은 회원 입력 · 문서 확인 값만(공공 출처는 null) */
  contractDate?: string | null
  completionStatus?: 'IN_PROGRESS' | 'COMPLETED' | 'STOPPED' | null
  completedDate?: string | null
  /** 회원이 넣은 실적이면 직접 보완 항목 번호 · 판(194). 공공 실적이면 null */
  memberItem?: MemberItem | null
}

/** 받을 때마다 회원 값 번호(memberItem)를 수정 · 삭제용으로 맞춰 둔다(194) */
export const getProfile = (companyId: string) => api<ProfileView>('GET', `/companies/${companyId}/profile`).then(({ data }) => { syncMemberItems(companyId, data); return data })

/**
 * 계정에 맞는 프로필 통로. 서버 계정은 GET /companies/{id}/profile, 그 밖(시연 계정 · 공유용 빌드)은 서버와 같은 모양의 가짜 응답.
 * 가짜 응답도 화면에서는 API를 받을 때와 똑같이 비동기로 받아 같은 변환을 거친다
 */
export function loadProfile(user: { server?: boolean; companyId?: string | null } | null | undefined): Promise<ProfileView> {
  if (user?.server && user.companyId) return getProfile(user.companyId)
  // 11-11: 예시 회사가 아닌 시연 계정(새 회사)은 같은 모양의 빈 응답 → 같은 화면이 빈 틀로
  return import('../data/profilePreview').then(module => (user as { example?: boolean } | null | undefined)?.example === false ? module.EMPTY_PROFILE : module.EXAMPLE_PROFILE)
}
