import { api } from '../../../shared/api/httpClient'
import { allPages } from '../../../shared/api/cursorPages'
import type { NoticeDeadline, NoticeState } from './noticeApi'
import type { PreparationStatus } from '../../preparation/api/preparationApi'

export type PreparationRef = { preparationId: string; opportunityId: string; status: PreparationStatus; active: boolean }
export type NoticeUserState = { noticeId: string; saved: boolean; savedNoticeId: string | null; savedAt: string | null; canSave: boolean; preparations: PreparationRef[] }
export type SavedNotice = {
  savedNoticeId: string; noticeId: string; savedAt: string; currentCompany: boolean; companyId: string | null; accessible: boolean
  notice: { bidNoticeNumber: string | null; currentVersionId: string; title: string | null; organization?: string | null; cancelled: boolean; status: NoticeState; statusReason: string | null; representativeDeadline: NoticeDeadline | null; corrected: boolean } | null
  preparations: PreparationRef[]
}
export function createSavedNoticeApi(fetcher?: typeof fetch) {
  return {
    state: (noticeId: string, signal?: AbortSignal) => api<NoticeUserState>('GET', `/notices/${encodeURIComponent(noticeId)}/user-state`, { signal, fetcher }).then(r => r.data),
    list: (signal?: AbortSignal) => allPages<SavedNotice>('/users/me/saved-notices', signal, fetcher),
    save: (noticeId: string) => api<{ noticeId: string; saved: boolean; savedNoticeId: string; companyId: string; created: boolean }>('PUT', `/users/me/saved-notices/${encodeURIComponent(noticeId)}`, { fetcher }),
    release: (noticeId: string, companyId?: string | null) => api<{ noticeId: string; saved: boolean; released: boolean }>('DELETE', `/users/me/saved-notices/${encodeURIComponent(noticeId)}${companyId ? `?companyId=${encodeURIComponent(companyId)}` : ''}`, { fetcher }),
  }
}
export const savedNoticeApi = createSavedNoticeApi()
