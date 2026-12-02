import { api } from '../../../shared/api/httpClient'
import type { CursorPage } from '../../../shared/api/cursorPages'
import { originalNoticeUrl } from './noticeApi'

/** NTC-009 stays separate from notice/recommendation models and routes. */
export type PreNoticeQuery = { keyword?: string; size?: number }
export type PreSpecSummary = {
  kind: 'PRE_SPEC'; id: string; registrationNo: string | null; title: string | null
  businessDivisionName: string | null; noticeAgencyName: string | null; demandAgencyName: string | null
  assignedBudget: number | null; receivedAt: string | null; opinionDeadlineAt: string | null
  registeredAt: string | null; changedAt: string | null; linkedNoticeIds: string[]
}
export type OrderPlanSummary = {
  kind: 'ORDER_PLAN'; id: string; planUnifiedNo: string | null; planSequence: string | null
  businessName: string | null; businessDivisionName: string | null; businessTypeName: string | null
  demandAgencyName: string | null; planYear: number | null; planMonth: number | null
  procurementMethod: 'CENTRAL' | 'SELF' | 'UNKNOWN'; contractMethodName: string | null
  totalAmount: number | null; publishedAt: string | null; changedAt: string | null
  noticePublished: boolean | null; hasAttachment: boolean | null; detailUrl: string | null
  linkedNoticeIds: string[]
}
export type PreNoticeLink = {
  noticeId: string; noticeNo: string | null; linkMethod: string; verificationStatus: string; linkedAt: string | null
}
export type PreSpecAttachment = {
  seq: number; url: string | null
  /** Older responses may omit the server collection state. */
  downloadStatus?: 'PENDING' | 'DOWNLOADED' | 'URL_INVALID' | 'FAILED' | null
}
export type PreSpecDetail = {
  summary: PreSpecSummary; referenceNo: string | null; softwareBusiness: boolean | null
  noticeNoListRaw: string | null; attachments: PreSpecAttachment[]; notices: PreNoticeLink[]
}
export type OrderPlanDetail = {
  summary: OrderPlanSummary; specificationText: string | null; usageText: string | null
  remarks: string | null; noticeNoListRaw: string | null
  amounts: { type: string; amount: number | null; raw: string | null; currency: string | null }[]
  specItems: { name: string | null; contents: string | null }[]
  products: { classificationNo: string | null; classificationName: string | null; detailNo: string | null; detailName: string | null; quantity: string | null; unit: string | null }[]
  notices: PreNoticeLink[]
}
export type LinkedPreNotices = { noticeId: string; preSpecs: PreSpecSummary[]; orderPlans: OrderPlanSummary[] }

function queryString(query: PreNoticeQuery, cursor?: string | null) {
  const keyword = query.keyword?.trim()
  const size = query.size ?? 20
  if (keyword && keyword.length > 100) throw new RangeError('검색어는 100자까지 입력할 수 있습니다.')
  if (!Number.isInteger(size) || size < 1 || size > 100) throw new RangeError('조회 개수는 1~100개입니다.')
  const params = new URLSearchParams({ size: String(size) })
  if (keyword) params.set('keyword', keyword)
  if (cursor != null) params.set('cursor', cursor)
  return '?' + params.toString()
}

const id = encodeURIComponent
export function createPreNoticeApi(request: typeof api = api) {
  return {
    preSpecs: (query: PreNoticeQuery = {}, cursor?: string | null, signal?: AbortSignal) =>
      request<CursorPage<PreSpecSummary>>('GET', '/pre-notices/pre-specs' + queryString(query, cursor), { signal }).then(r => r.data),
    preSpec: (preSpecId: string, signal?: AbortSignal) =>
      request<PreSpecDetail>('GET', '/pre-notices/pre-specs/' + id(preSpecId), { signal }).then(r => r.data),
    orderPlans: (query: PreNoticeQuery = {}, cursor?: string | null, signal?: AbortSignal) =>
      request<CursorPage<OrderPlanSummary>>('GET', '/pre-notices/order-plans' + queryString(query, cursor), { signal }).then(r => r.data),
    orderPlan: (orderPlanId: string, signal?: AbortSignal) =>
      request<OrderPlanDetail>('GET', '/pre-notices/order-plans/' + id(orderPlanId), { signal }).then(r => r.data),
    forNotice: (noticeId: string, signal?: AbortSignal) =>
      request<LinkedPreNotices>('GET', '/notices/' + id(noticeId) + '/pre-notices', { signal }).then(r => r.data),
  }
}
export const preNoticeApi = createPreNoticeApi()

/** This is server collection status, not a user's download history or a signed URL. */
export function preSpecAttachmentState(attachment: PreSpecAttachment) {
  const status = attachment.downloadStatus
  const label = status == null ? '원문 첨부'
    : ({ PENDING: '파일 준비 중', DOWNLOADED: '파일 준비됨', URL_INVALID: '원본 링크 확인 필요', FAILED: '원본 파일 확인 필요' }[status] ?? '첨부 상태 확인 필요')
  return { label, sourceUrl: originalNoticeUrl(attachment.url) }
}
