import type { PerformanceView, ProfileItemView, ProfileSectionView, ProfileView } from '../api/profileApi'
import { itemKey } from '../api/profileItemApi'

/*
 * 저장 결과 먼저 보이기(11-09 사용자 요청): 서버 응답을 기다리지 않고 받은 프로필(API 6.9)을 화면에서 먼저 고쳐 둔다.
 * 서버에 보낸 뒤에는 프로필을 다시 받아 진짜 값으로 바꾸고, 실패하면 다시 받은 값으로 돌아가며 그때만 알린다.
 * 여기서 만드는 값은 잠깐 보이는 값이라 출처 이름 · 확인 시각 같은 곁가지는 대충 채운다(다시 받으면 바뀐다)
 */
const MEMBER = ['USER_INPUT', 'USER_SUPPLEMENT']
const isMember = (i: { sourceType: string }) => MEMBER.includes(i.sourceType)
const scopeKey = (scope: Record<string, unknown>) => JSON.stringify(Object.entries(scope).sort(([a], [b]) => a.localeCompare(b)))
const sameScope = (a: Record<string, unknown>, b: Record<string, unknown>) => scopeKey(a) === scopeKey(b)

// 새 항목이 들어갈 섹션(API 6.9 섹션 항목 표). 모르는 항목은 BASIC
const SECTION_OF: Record<string, ProfileSectionView['code']> = {
  npsSubscriberCount: 'WORKFORCE', employeeCount: 'WORKFORCE', swEngineerCount: 'WORKFORCE', qualifiedStaffCount: 'WORKFORCE',
  licenses: 'PROCUREMENT', certifications: 'PROCUREMENT',
  annualRevenue: 'FINANCE', operatingIncome: 'FINANCE', netIncome: 'FINANCE', totalAssets: 'FINANCE', totalLiabilities: 'FINANCE', totalEquity: 'FINANCE', capitalAmount: 'FINANCE', creditRating: 'FINANCE',
  patents: 'PATENTS',
}

/** 섹션마다 항목 목록(재무는 회계연도별 목록까지)을 바꾼다 */
function mapLists(view: ProfileView, fn: (items: ProfileItemView[]) => ProfileItemView[]): ProfileView {
  return { ...view, sections: view.sections.map((s) => ({ ...s, items: fn(s.items), ...(s.fiscalYears ? { fiscalYears: s.fiscalYears.map((y) => ({ ...y, items: fn(y.items) })) } : {}) })) }
}
const allItems = (view: ProfileView) => view.sections.flatMap((s) => [...s.items, ...(s.fiscalYears ?? []).flatMap((y) => y.items)])

function memberItem(field: string, scope: Record<string, unknown>, value: unknown): ProfileItemView {
  return {
    itemId: `local-${Math.random().toString(36).slice(2)}`, field, scope, value, sourceType: 'USER_SUPPLEMENT', sourceLabel: '회사 직접 입력',
    effectiveDate: null, lastCheckedAt: null, verificationStatus: 'UNVERIFIED', resolutionStatus: 'RESOLVED', updatedBy: null, updatedAt: null, conflict: null, memberItem: null,
  }
}

/** 칸 하나에 회원 값을 넣거나 바꾼다(field + 범위로 찾는다). 공공 값만 있던 칸이면 회원 값이 위, 공공 값이 충돌 쪽으로 */
export function setLocal(view: ProfileView, field: string, scope: Record<string, unknown>, value: unknown): ProfileView {
  const found = allItems(view).some((i) => i.field === field && sameScope(i.scope, scope))
  if (found) {
    return mapLists(view, (items) => items.map((i) => {
      if (i.field !== field || !sameScope(i.scope, scope)) return i
      if (isMember(i)) return { ...i, value }
      // 공공 값이 대표값이고 회원 값이 충돌 쪽에 있던 칸: 충돌 쪽 값만 바꾼다
      if (i.conflict) return { ...i, conflict: { ...i.conflict, otherValue: value } }
      return { ...i, value, sourceType: 'USER_SUPPLEMENT', conflict: { code: 'PUBLIC_REQUIRED', otherValue: i.value, otherSourceLabel: i.sourceLabel } }
    }))
  }
  const added = memberItem(field, scope, value)
  const code = SECTION_OF[field] ?? 'BASIC'
  const year = typeof scope.fiscalYear === 'number' ? scope.fiscalYear : null
  const hasSection = view.sections.some((s) => s.code === code)
  const sections = (hasSection ? view.sections : [...view.sections, { code, items: [], missing: [], sources: [] } as ProfileSectionView]).map((s) => {
    if (s.code !== code) return s
    const missing = s.missing.filter((m) => m.field !== field)
    if (year === null) return { ...s, missing, items: [...s.items, added] }
    const years = s.fiscalYears ?? []
    const fiscalYears = years.some((y) => y.fiscalYear === year) ? years.map((y) => (y.fiscalYear === year ? { ...y, items: [...y.items, added] } : y)) : [...years, { fiscalYear: year, items: [added] }]
    return { ...s, missing, fiscalYears }
  })
  return { ...view, sections }
}

/** 회원 값 하나를 뺀다(field + 범위). 공공 값이 있던 칸은 공공 값으로 돌아가고, 아무것도 안 남으면 '입력 전' 칸으로 */
export function removeLocal(view: ProfileView, field: string, scope: Record<string, unknown>): ProfileView {
  return dropMember(view, (i) => i.field === field && sameScope(i.scope, scope))
}

/** 목록 항목(면허 · 인증 · 특허 · 실적)을 번호로 찾는다: 직접 보완 번호, 대표값 번호, 범위의 itemKey, 'ref:field|범위' 중 하나 */
const matches = (ids: string[]) => (i: ProfileItemView) =>
  ids.includes(i.itemId) || (!!i.memberItem && ids.includes(i.memberItem.itemId)) || ids.includes(String(i.scope.itemKey ?? '')) || ids.includes(`ref:${itemKey(i.field, i.scope)}`)
const recordMatches = (ids: string[]) => (r: PerformanceView) => ids.includes(r.recordId) || (!!r.memberItem && ids.includes(r.memberItem.itemId))

export function removeMemberLocal(view: ProfileView, ids: string[]): ProfileView {
  const dropped = dropMember(view, matches(ids))
  const keep = (list: PerformanceView[]) => list.filter((r) => !recordMatches(ids)(r))
  return { ...dropped, performance: { ...dropped.performance, procurement: keep(dropped.performance.procurement), rnd: keep(dropped.performance.rnd), other: keep(dropped.performance.other) } }
}

/** 목록 항목 값 고치기(면허 · 인증의 유효기간 등) */
export function updateMemberLocal(view: ProfileView, ids: string[], value: unknown): ProfileView {
  return mapLists(view, (items) => items.map((i) => (matches(ids)(i) ? (isMember(i) ? { ...i, value } : i.conflict ? { ...i, conflict: { ...i.conflict, otherValue: value } } : i) : i)))
}

function dropMember(view: ProfileView, pick: (i: ProfileItemView) => boolean): ProfileView {
  const gone = new Set<string>()
  const next = mapLists(view, (items) => items.flatMap((i) => {
    if (!pick(i)) return [i]
    if (isMember(i)) {
      if (i.conflict) return [{ ...i, value: i.conflict.otherValue, sourceType: 'PUBLIC', sourceLabel: i.conflict.otherSourceLabel ?? '', conflict: null, memberItem: null }]
      gone.add(i.field)
      return []
    }
    return [{ ...i, conflict: null, memberItem: null }]
  }))
  if (!gone.size) return next
  // 그 항목이 하나도 안 남으면 '입력 전' 칸으로(칸 자체가 사라지지 않게)
  const left = new Set(allItems(next).map((i) => i.field))
  return { ...next, sections: next.sections.map((s) => ({ ...s, missing: [...s.missing, ...[...gone].filter((f) => !left.has(f) && (SECTION_OF[f] ?? 'BASIC') === s.code && !s.missing.some((m) => m.field === f)).map((f) => ({ field: f, reason: 'NOT_ENTERED' as const }))] })) }
}

/** 공공 자료 특허 · 실적을 판정 근거에서 뺐을 때(6.11C) 목록에서 바로 뺀다 */
export function excludeLocal(view: ProfileView, targetType: 'PATENT' | 'PERFORMANCE_RECORD', targetKey: string): ProfileView {
  if (targetType === 'PERFORMANCE_RECORD') return removeMemberLocal(view, [targetKey])
  const digits = (v: unknown) => String(v ?? '').replace(/\D/g, '')
  return mapLists(view, (items) => items.map((i) => (i.field === 'patents' && !Object.keys(i.scope).length && Array.isArray(i.value)
    ? { ...i, value: i.value.filter((p) => digits((p as { applicationNo?: unknown }).applicationNo) !== digits(targetKey)) }
    : i)))
}

/** 회원 실적(project) 값 → 실적 목록 한 건 모양 */
type ProjectValue = { title?: string; client?: string; periodStart?: string; periodEnd?: string; amount?: number; partyRole?: string; shareRate?: number; amountScope?: PerformanceView['amountScope']; projectType?: string; contractDate?: string; completionStatus?: PerformanceView['completionStatus']; completedDate?: string }
function toRecord(value: unknown, base?: PerformanceView): PerformanceView {
  const v = (value ?? {}) as ProjectValue
  const type = v.projectType === 'PROCUREMENT' ? 'PROCUREMENT_CONTRACT' : v.projectType === 'RND' ? 'RND_PROJECT' : 'OTHER_PROJECT'
  return {
    ...(base ?? { recordId: `local-${Math.random().toString(36).slice(2)}`, sourceType: 'USER_SUPPLEMENT', verificationStatus: 'UNVERIFIED', memberItem: null }),
    type, title: v.title ?? '', agencyName: v.client ?? null, amount: v.amount ?? null, startDate: v.periodStart ?? null, endDate: v.periodEnd ?? null,
    partyRole: v.partyRole ?? null, shareRate: v.shareRate ?? null, amountScope: v.amountScope ?? 'UNKNOWN',
    contractDate: v.contractDate ?? null, completionStatus: v.completionStatus ?? null, completedDate: v.completedDate ?? null,
  }
}
export function saveProjectLocal(view: ProfileView, value: unknown, ids?: string[]): ProfileView {
  const p = view.performance
  const all = [...p.procurement, ...p.rnd, ...p.other]
  const base = ids ? all.find(recordMatches(ids)) : undefined
  const rest = base ? all.filter((r) => r !== base) : all
  const records = [...rest, toRecord(value, base)]
  return { ...view, performance: { ...p, procurement: records.filter((r) => r.type === 'PROCUREMENT_CONTRACT'), rnd: records.filter((r) => r.type === 'RND_PROJECT'), other: records.filter((r) => r.type === 'OTHER_PROJECT') } }
}
