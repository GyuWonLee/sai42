import { api, newIdempotencyKey } from '../../../shared/api/httpClient'

/*
 * 직접 보완(API 6.11): 공공 자료에 없거나 다른 값을 회원이 넣는다. 경로 /companies/{companyId}/profile-items.
 * 공공 값과 다르면 저장하지 않고 409 SOURCE_CONFLICT(details에 공공 값) → 회원이 확인하면 confirmConflict와
 * acknowledgedObservationId를 더해 다시 보낸다. 수정 · 삭제는 최신 itemVersion이 필요하다(다르면 412).
 *
 * 프로필 조회(6.9) 응답에는 itemVersion이 없어서(11-06 backend 기준), 이 브라우저에서 저장할 때 받은 itemId · itemVersion을
 * 회사별로 기억해 두고 수정 · 삭제에 쓴다. 다른 기기에서 넣은 값은 여기서 고칠 수 없다(BE 요청 거리)
 */
export type SavedItem = { itemId: string; itemVersion: number; field: string; scope: Record<string, unknown>; value: unknown; sourceType: string; dispatchRequestId: string | null }
export type ConflictDetails = { publicValue: unknown; sourceType: string; sourceLabel: string; effectiveDate: string | null; observationId: string }
type Confirm = { confirmConflict?: boolean; acknowledgedObservationId?: string }

const path = (companyId: string) => `/companies/${companyId}/profile-items`
export const createItem = (companyId: string, body: { field: string; scope?: Record<string, unknown>; value: unknown } & Confirm) =>
  // 같은 시도를 다시 보내도 새 항목을 만들지 않게 키를 붙인다(본문이 바뀌는 확인 뒤 재요청은 새 키)
  api<SavedItem>('POST', path(companyId), { body, idempotencyKey: newIdempotencyKey() })
export const updateItem = (companyId: string, itemId: string, body: { itemVersion: number; value: unknown } & Confirm) =>
  api<SavedItem>('PATCH', `${path(companyId)}/${itemId}`, { body })
export const deleteItem = (companyId: string, itemId: string, itemVersion: number) =>
  api<{ itemId: string; itemVersion: number; itemStatus: string; dispatchRequestId: string | null }>('DELETE', `${path(companyId)}/${itemId}?itemVersion=${itemVersion}`)

/**
 * 모은 항목 제외(API 6.11C): 공공 자료에서 가져온 것이 우리 회사 것이 아닐 때 판정 근거에서 뺀다.
 * 특허는 targetType PATENT · targetKey 출원번호. 서버가 바로 프로필을 다시 만들어 목록에서 빠지고, 되돌리는 API는 없다(11-06 backend)
 */
export const excludeCollected = (companyId: string, body: { targetType: 'PATENT' | 'PERFORMANCE_RECORD'; targetKey: string }) =>
  api<{ targetType: string; targetKey: string; dispatchRequestId: string | null }>('POST', `/companies/${companyId}/collected-item-exclusions`, { body })

/*
 * 수정 · 삭제할 항목 번호 찾기.
 * 11-08(BE1 194)부터 회사 정보 조회가 항목마다 memberItem(직접 보완 항목 번호 · 판)을 준다. 조회할 때마다 그것으로 색인을 새로 만들어
 * 다른 회원 · 다른 브라우저가 넣은 값도 고치고 지운다. 색인이 있으면 그것만 믿는다(브라우저 기억은 지난 값일 수 있어서).
 * 색인 키: 'field|범위'(칸), 'ref:field|범위'(면허 · 인증), 'id:대표값 번호' · 'id:직접 보완 번호' · 'id:범위 itemKey'(목록), 'id:실적 recordId'
 */
const serverIndex: Record<string, Record<string, { itemId: string; itemVersion: number }>> = {}
type IndexItem = { itemId: string; field: string; scope: Record<string, unknown>; memberItem?: { itemId: string; itemVersion: number } | null }
type IndexProfile = { sections: { items: IndexItem[]; fiscalYears?: { items: IndexItem[] }[] }[]; performance?: { procurement: IndexRecord[]; rnd: IndexRecord[]; other: IndexRecord[] } }
type IndexRecord = { recordId: string; memberItem?: { itemId: string; itemVersion: number } | null }
export function syncMemberItems(companyId: string, profile: IndexProfile) {
  const index: Record<string, { itemId: string; itemVersion: number }> = {}
  const items = profile.sections.flatMap(s => [...s.items, ...(s.fiscalYears ?? []).flatMap(y => y.items)])
  for (const i of items) {
    const m = i.memberItem
    if (!m) continue
    const k = itemKey(i.field, i.scope)
    index[k] = m
    index[`ref:${k}`] = m
    index[`id:${i.itemId}`] = m
    index[`id:${m.itemId}`] = m
    if (typeof i.scope.itemKey === 'string') index[`id:${i.scope.itemKey}`] = m
  }
  const p = profile.performance
  for (const r of p ? [...p.procurement, ...p.rnd, ...p.other] : []) if (r.memberItem) { index[`id:${r.recordId}`] = r.memberItem; index[`id:${r.memberItem.itemId}`] = r.memberItem }
  serverIndex[companyId] = index
}

/** 이 브라우저에서 저장한 항목(키: field + 범위). 194 이전 서버(memberItem 없음)용. 저장소가 막혀도 이번 화면에서는 기억한다 */
const memory: Record<string, Record<string, { itemId: string; itemVersion: number }>> = {}
const storageKey = (companyId: string) => `sai42.profile-items.${companyId}`
export const itemKey = (field: string, scope: Record<string, unknown> = {}) => `${field}|${JSON.stringify(Object.entries(scope).sort(([a], [b]) => a.localeCompare(b)))}`
function readAll(companyId: string) {
  try { return { ...(JSON.parse(localStorage.getItem(storageKey(companyId)) ?? '{}') as Record<string, { itemId: string; itemVersion: number }>), ...memory[companyId] } } catch { return { ...memory[companyId] } }
}
function writeAll(companyId: string, all: Record<string, { itemId: string; itemVersion: number }>) {
  memory[companyId] = all
  try { localStorage.setItem(storageKey(companyId), JSON.stringify(all)) } catch { /* 이번 화면에서만 기억한다 */ }
}
export const knownItem = (companyId: string, key: string) => (serverIndex[companyId] ? serverIndex[companyId][key] ?? null : readAll(companyId)[key] ?? null)
export function rememberItem(companyId: string, key: string, item: { itemId: string; itemVersion: number } | null) {
  const all = readAll(companyId)
  if (item) all[key] = { itemId: item.itemId, itemVersion: item.itemVersion }
  else delete all[key]
  writeAll(companyId, all)
}
