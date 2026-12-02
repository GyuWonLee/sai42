import type { Notice } from '../data/notices'

export function noticeDetailPath({ id, parentNoticeId }: Pick<Notice, 'id' | 'parentNoticeId'>, tab?: string | null) {
  const params = new URLSearchParams()
  if (parentNoticeId && parentNoticeId !== id) params.set('unit', id)
  if (tab) params.set('tab', tab)
  const query = params.toString()
  return `/notices/${encodeURIComponent(parentNoticeId ?? id)}${query ? '?' + query : ''}`
}
