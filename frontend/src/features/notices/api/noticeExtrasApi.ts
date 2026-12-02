import { api, apiBlob } from '../../../shared/api/httpClient'

export type NoticeAttachment = {
  documentId: string; role: string; originalName: string; mimeType: string | null; byteSize: number | null
  sourceUrl: string | null; available: boolean; downloadUrl: string | null; expiresAt: string | null
  downloadFormat?: 'ORIGINAL' | 'PDF' | null; originalDownloadUrl?: string | null
  unavailableReason: string | null; failureReason: string | null; sameContentAs: string | null; viewStatus: string | null
}
export type OriginalAccess = {
  noticeId: string; noticeVersionId: string; sourceUrl: string | null; attachments: NoticeAttachment[]
  bidNoticeNumber: string | null; noticeOrder: string | null; title: string | null; organization: string | null
}
export type NoticeDocument = Omit<NoticeAttachment, 'downloadUrl' | 'originalDownloadUrl' | 'downloadFormat' | 'expiresAt' | 'viewStatus'> & { versionId: string; downloadStatus: string; extractionStatus: string }
export type NoticeVersion = { versionId: string; revisionNo: number; order: string | null; title: string | null; publishedAt: string | null; finalizedAt: string; current: boolean }
export type NoticeChange = { fromVersionId: string; toVersionId: string; fromOrder: string | null; toOrder: string | null; finalizedAt: string; fields: { itemId: string; label: string; before: unknown; after: unknown }[]; sourceHistory?: { changedItemName: string; before: string | null; after: string | null; changedAt: string | null; changeDivisionName: string | null; rebidNo: string | null }[] }
export type NoticeMemo = { memoId: string; noticeId: string; authorUserId: string; authorName: string; body: string; version: number; createdAt: string; updatedAt: string; mine: boolean }
export type ReadState = { noticeId: string; companyId: string | null; latestRevisionNo: number; lastSeenRevisionNo: number | null; lastOpenedAt: string | null; unread: boolean }
const notice = (id: string) => `/notices/${encodeURIComponent(id)}`
const memos = (companyId: string, noticeId: string) => `/companies/${encodeURIComponent(companyId)}${notice(noticeId)}/memos`

export const noticeExtrasApi = {
  original: (id: string, signal?: AbortSignal) => api<OriginalAccess>('GET', `${notice(id)}/original-access`, { signal }).then(r => r.data),
  documents: (id: string, versionId: string, signal?: AbortSignal) => api<NoticeDocument[]>('GET', `${notice(id)}/documents?versionId=${encodeURIComponent(versionId)}`, { signal }).then(r => r.data),
  content: (id: string, documentId: string, signal?: AbortSignal) => apiBlob(`${notice(id)}/attachments/${encodeURIComponent(documentId)}/content`, { signal }),
  versions: (id: string, signal?: AbortSignal) => api<NoticeVersion[]>('GET', `${notice(id)}/versions`, { signal }).then(r => r.data),
  changes: (id: string, signal?: AbortSignal) => api<NoticeChange[]>('GET', `${notice(id)}/changes`, { signal }).then(r => r.data),
  readState: (id: string, signal?: AbortSignal) => api<ReadState>('GET', `${notice(id)}/read-state`, { signal }).then(r => r.data),
  viewed: (id: string, versionId: string, signal?: AbortSignal) => api<unknown>('POST', `${notice(id)}/views`, { body: { noticeVersionId: versionId }, signal }),
  memos: (companyId: string, id: string, signal?: AbortSignal) => api<NoticeMemo[]>('GET', memos(companyId, id), { signal }).then(r => r.data),
  addMemo: (companyId: string, id: string, body: string) => api<NoticeMemo>('POST', memos(companyId, id), { body: { body } }).then(r => r.data),
  updateMemo: (companyId: string, id: string, memo: NoticeMemo, body: string) => api<NoticeMemo>('PATCH', `${memos(companyId, id)}/${encodeURIComponent(memo.memoId)}`, { body: { body, version: memo.version } }).then(r => r.data),
  deleteMemo: (companyId: string, id: string, memo: NoticeMemo) => api<null>('DELETE', `${memos(companyId, id)}/${encodeURIComponent(memo.memoId)}?version=${memo.version}`),
}
