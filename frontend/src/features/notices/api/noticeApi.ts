/** BE2 7.1 / 7.2 (11-04 specification, 11-05 clarification).
 * Announcement IDs and application-unit IDs deliberately have separate fields.
 * This read model must never be filled from company-analysis demo data.
 */
export type NoticeSort = 'PUBLISHED_DESC' | 'DEADLINE_ASC' | 'AMOUNT_DESC'
export type NoticeState = 'OPEN' | 'CLOSED' | 'CANCELLED' | 'UNKNOWN'
export const NOTICE_API_STATUS_LABEL: Record<NoticeState, string> = { OPEN: '진행 중', CLOSED: '마감', CANCELLED: '취소', UNKNOWN: '상태 확인 필요' }
export type NoticeAmount = { value: number; currency: string | null }
export type NoticeDeadline = { type: string; at: string; provisional: boolean }
export type NoticeScope = 'IN_SERVICE_SCOPE' | 'OUT_OF_SERVICE_SCOPE' | 'REVIEW_REQUIRED'
export type NoticeServiceScope = { status: NoticeScope; reason: string | null; businessFieldCodes: string[]; rulesVersion: string }
export type NoticeSchedule = { itemId: string; type: string; role: string; sourceField: string; startsAt: string | null; endsAt: string | null; required: boolean | null; raw: string | null; interpretationStatus: string }
/** 7.2 restrictions: source conditions, never a company eligibility verdict. */
export type NoticeRestrictionItem = {
  limitNo: string | null
  name: string | null
  code: string | null
  raw: string
  parseStatus: 'SUCCEEDED' | 'FAILED'
}
export type NoticeRestriction = {
  type: 'LICENSE' | 'REGION'
  groupId: string
  operatorWithinGroup: 'OR' | null
  reviewRequired: boolean
  apiOperation: string
  items: NoticeRestrictionItem[]
}
export type ApplicationUnit = {
  applicationUnitId: string
  currentVersionId: string
  currentOrder: string | null
  sourceUnitKey: string | null
  title: string | null
  cancelled: boolean
}
export type NoticeListItem = {
  noticeId: string
  bidNoticeNumber: string | null
  currentVersionId: string
  currentOrder: string | null
  title: string | null
  organization: string | null
  /** 11-12 list fields; omitted supports older responses. */
  publishedAt?: string | null
  /** Explicit null means no company context, not read/unsaved. */
  unread?: boolean | null
  saved?: boolean | null
  status: NoticeState
  statusReason?: string | null
  amount: NoticeAmount | null
  representativeDeadline: NoticeDeadline | null
  corrected?: boolean | null
  oneLineSummary: { summaryId: string; noticeVersionId: string; text: string } | null
  serviceScope?: NoticeServiceScope | null
}
export type NoticeApiDetail = NoticeListItem & {
  basicSummary: { purpose?: string | null; majorTasks?: string[] | null; contractMethod?: string | null; submissionMethod?: string | null } | null
  schedules: NoticeSchedule[]
  baseAmounts?: { classificationNo: string; amount: NoticeAmount | null; raw: string | null; openedAt: string | null; reservePriceRange: { minRate: number | null; maxRate: number | null } | null }[]
  restrictions: NoticeRestriction[]
  jointContract: Record<string, unknown>
  originalUrl: string | null
  applicationUnits: ApplicationUnit[]
  updatedAt: string | null
}
export type NoticeQuery = { keyword?: string; sort?: NoticeSort; status?: NoticeState | NoticeState[]; industry?: string | string[]; region?: string | string[]; scope?: NoticeScope | NoticeScope[]; deadlineFrom?: string; deadlineTo?: string; size?: number }
export type NoticePage = { items: NoticeListItem[]; nextCursor: string | null; hasNext: boolean }
export interface NoticeGateway {
  list(query: NoticeQuery, cursor?: string | null, signal?: AbortSignal): Promise<NoticePage>
  detail(noticeId: string, signal?: AbortSignal): Promise<NoticeApiDetail>
}

export class NoticeApiError extends Error {
  readonly status: number
  readonly code: string
  constructor(status: number, code = '') {
    super(status === 401 ? '로그인 후 공고를 확인할 수 있습니다.'
      : status === 403 ? '이 공고를 조회할 권한을 확인해주세요.'
      : status === 404 ? '공고를 찾을 수 없습니다.'
      : status === 409 ? '공고 정보를 확인하고 있습니다. 잠시 후 다시 확인해주세요.'
      : status === 422 ? '조회 조건을 확인해주세요. 정렬을 바꾸면 처음부터 조회합니다.'
      : '공고를 불러오지 못했습니다. 다시 시도해주세요.')
    this.name = 'NoticeApiError'
    this.status = status
    this.code = code
  }
}

export function noticeSort(value: string | null): NoticeSort {
  if (value === 'DEADLINE_ASC' || value === 'deadline') return 'DEADLINE_ASC'
  if (value === 'AMOUNT_DESC' || value === 'budget') return 'AMOUNT_DESC'
  return 'PUBLISHED_DESC'
}

/** BE2 11-07: repeated query parameters preserve multi-select filters. */
export function noticeQueryString(query: NoticeQuery, cursor?: string | null) {
  const params = new URLSearchParams({ sort: query.sort ?? 'PUBLISHED_DESC', size: String(query.size ?? 20) })
  if (query.keyword?.trim()) params.set('keyword', query.keyword.trim())
  for (const key of ['status', 'industry', 'region', 'scope'] as const) {
    const values = query[key]
    for (const value of Array.isArray(values) ? values : values ? [values] : []) params.append(key, value)
  }
  if (query.deadlineFrom) params.set('deadlineFrom', query.deadlineFrom)
  if (query.deadlineTo) params.set('deadlineTo', query.deadlineTo)
  if (cursor) params.set('cursor', cursor)
  return params.toString()
}

export function createNoticeApi({ baseUrl = '/api/v1', fetcher = fetch, getAccessToken = () => null }: {
  baseUrl?: string; fetcher?: typeof fetch; getAccessToken?: () => string | null
} = {}): NoticeGateway {
  async function get<T>(path: string, signal?: AbortSignal): Promise<T> {
    const token = getAccessToken()
    const response = await fetcher(`${baseUrl.replace(/\/$/, '')}${path}`, {
      method: 'GET', credentials: 'include', signal,
      headers: { Accept: 'application/json', ...(token ? { Authorization: `Bearer ${token}` } : {}) },
    })
    const body = await response.json().catch(() => null)
    if (!response.ok || body?.success !== true || body.data == null) {
      throw new NoticeApiError(response.ok ? 502 : response.status, body?.error?.code)
    }
    return body.data as T
  }
  return {
    list: (query, cursor, signal) => get<NoticePage>(`/notices?${noticeQueryString(query, cursor)}`, signal),
    detail: (noticeId, signal) => get<NoticeApiDetail>(`/notices/${encodeURIComponent(noticeId)}`, signal),
  }
}

export function formatNoticeAmount(amount: NoticeAmount | null): { value: string; unit: string; note?: string } {
  if (!amount) return { value: '—', unit: '' }
  if (!Number.isSafeInteger(amount.value)) return { value: '확인 필요', unit: '' }
  // 11-12: 나라장터의 KRW 기본값은 서버가 제공한다. 다른 통화나 미확정 값을 원화로 바꾸지 않는다.
  if (amount.currency === 'KRW') {
    if (Math.abs(amount.value) >= 100_000_000) return { value: (amount.value / 100_000_000).toLocaleString('ko-KR', { maximumFractionDigits: 2 }), unit: '억 원' }
    if (Math.abs(amount.value) >= 10_000) return { value: (amount.value / 10_000).toLocaleString('ko-KR', { maximumFractionDigits: 2 }), unit: '만 원' }
    return { value: amount.value.toLocaleString('ko-KR'), unit: '원' }
  }
  return { value: amount.value.toLocaleString('ko-KR'), unit: amount.currency ?? '' }
}

export function formatNoticeDate(value: string | null) {
  if (!value || !Number.isFinite(Date.parse(value))) return '확인 필요'
  return new Intl.DateTimeFormat('ko-KR', { timeZone: 'Asia/Seoul', year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hour12: false }).format(new Date(value))
}

export function noticeDeadlineLabel(deadline: NoticeDeadline | null) {
  const labels: Record<string, string> = { BID_CLOSE: '입찰 마감', APPLICATION: '신청 마감', DOCUMENT_SUBMISSION: '서류 제출 마감', REGISTRATION: '참가 등록 마감', BRIEFING: '설명회', PRESENTATION: '발표', PRE_SPEC_OPINION: '의견등록 마감', BID_PARTICIPATION_REGISTRATION: '참가 등록 마감', BID_SUBMISSION: '입찰서 제출 마감' }
  return deadline ? labels[deadline.type] ?? '대표 일정' : '대표 마감'
}

export function publishedSummary(notice: NoticeListItem) {
  return notice.oneLineSummary?.noticeVersionId === notice.currentVersionId ? notice.oneLineSummary.text : null
}

export function originalNoticeUrl(value: string | null) {
  if (!value) return null
  try { const url = new URL(value); return ['http:', 'https:'].includes(url.protocol) ? url.href : null } catch { return null }
}

/** Explicit selection only: even a single unit is never silently selected. */
export function selectedApplicationUnit(notice: NoticeApiDetail, selectedId: string | null) {
  return notice.applicationUnits.find(unit => unit.applicationUnitId === selectedId) ?? null
}

export function noticeActionTarget(notice: NoticeApiDetail, selectedId: string | null, action: 'save' | 'analyze' | 'prepare') {
  if (action === 'save') return notice.noticeId
  const selected = selectedApplicationUnit(notice, selectedId)
  if (notice.status === 'CANCELLED' || selected?.cancelled) return null
  if (action === 'analyze') return selected?.applicationUnitId ?? null
  if (selectedId && selectedId !== notice.noticeId && !selected) return null
  // The server resolves 0/1 units and returns the current choices for multiple units.
  return selected?.applicationUnitId ?? notice.noticeId
}
