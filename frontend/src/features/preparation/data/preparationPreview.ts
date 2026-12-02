import type { Notice } from '../../notices/data/notices'
import type { NoticeApiDetail } from '../../notices/api/noticeApi'

/** Only the fields provided by BE2 7.2 are consumed by the preparation popup. */
export type PreparationNoticeOverview = Pick<NoticeApiDetail,
  'noticeId' | 'title' | 'organization' | 'bidNoticeNumber' | 'currentOrder' | 'status' | 'amount' | 'representativeDeadline' | 'originalUrl' | 'corrected'>

/** Explicit local example, never a failed-request fallback or a preparation API response. */
export function preparationNoticePreview(notice: Notice): PreparationNoticeOverview {
  return {
    noticeId: notice.id,
    title: notice.title,
    organization: notice.agency || null,
    bidNoticeNumber: notice.bidNoticeNumber || null,
    currentOrder: notice.order || null,
    corrected: notice.corrections?.length ? true : null,
    status: notice.noticeStatus === 'CANCELLED' ? 'CANCELLED' : 'UNKNOWN',
    amount: { value: notice.budget, currency: null },
    representativeDeadline: null,
    originalUrl: null,
  }
}
