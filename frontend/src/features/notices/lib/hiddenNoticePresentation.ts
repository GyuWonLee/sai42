import type { HiddenNoticeItem } from '../api/hiddenNoticeApi'
import { koreanDate } from '../../preparation/lib/serverPreparation'

/** Server status is authoritative, including UNKNOWN and older responses without a status. */
export function hiddenNoticeRow(item: HiddenNoticeItem) {
  const notice = item.notice
  const status = notice?.cancelled ? 'CANCELLED' : notice?.status ?? 'UNKNOWN'
  return {
    id: item.noticeId,
    title: notice?.title || '공고명 확인 필요',
    agency: notice?.organization ?? '',
    deadline: koreanDate(notice?.representativeDeadline?.at),
    provisional: notice?.representativeDeadline?.provisional === true,
    status,
    statusReason: notice?.statusReason ?? null,
    number: notice?.bidNoticeNumber,
    group: status === 'OPEN' ? 'open' : status === 'CLOSED' || status === 'CANCELLED' ? 'closed' : 'unknown',
  }
}
export type HiddenNoticeRow = ReturnType<typeof hiddenNoticeRow>
