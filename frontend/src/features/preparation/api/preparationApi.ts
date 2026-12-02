import { api } from '../../../shared/api/httpClient'
import { allPages } from '../../../shared/api/cursorPages'
import type { NoticeDeadline, NoticeState } from '../../notices/api/noticeApi'

export type PreparationStatus = 'IN_PROGRESS' | 'COMPLETED' | 'STOPPED'
export type VerificationStatus = 'NOT_VERIFIED' | 'VERIFIED' | 'RECONFIRMATION_REQUIRED'
export type Requiredness = 'MANDATORY' | 'OPTIONAL' | 'CONDITIONAL' | 'UNKNOWN'
export type DocumentValidity = 'VALID' | 'EXPIRED' | 'NOT_YET_VALID' | 'UNKNOWN'
export type LinkedDocument = {
  documentId: string; linkStatus: 'PROPOSED' | 'CONFIRMED'; linkedAt: string
  // Optional while older API responses are still in use. Missing validity is unknown.
  validity?: DocumentValidity; validUntil?: string | null; reviewPending?: boolean
}
export type ItemType = 'SUBMISSION_DOCUMENT' | 'ELIGIBILITY_EVIDENCE' | 'PARTNER' | 'EXECUTION_PLAN' | 'BUDGET' | 'OTHER'
export type PreparationSummary = {
  preparationId: string; noticeId: string; announcementId: string; noticeNo: string | null; title: string | null
  organization?: string | null
  noticeCancelled: boolean; currentNoticeVersionId: string; status: PreparationStatus
  checklistVerificationStatus: VerificationStatus; requiredCount: number; completedRequiredCount: number
  reconfirmationCount: number; startedAt: string; startedByUserId: string | null; closedAt: string | null
  lifecycleSeq: number; version: number; noticeStatus: NoticeState | null; noticeStatusReason: string | null
  representativeDeadline: NoticeDeadline | null; corrected: boolean
}
export type PreparationItem = {
  itemId: string; itemKey: string; itemType: ItemType; title: string; description: string | null
  required: boolean; requiredness: Requiredness | null; requirednessUnconfirmed: boolean; requiredCondition: string | null
  dueAt: string | null; status: 'UNCHECKED' | 'CHECKED' | 'RECONFIRMATION_REQUIRED'; checked: boolean
  creationSource: 'NOTICE' | 'USER'; submissionRequirementId: string | null; assigneeUserId: string | null
  assigneeConnected?: boolean | null
  assigneeName?: string | null
  // Only expose the new action when the server advertises this field.
  notApplicable?: boolean
  displayOrder: number; version: number; documents: LinkedDocument[]; defaultItem?: boolean
}
export type PreparationVerification = {
  verificationId: string; noticeVersionId: string; verifiedAt: string; verifiedByUserId: string
  noRequiredItemsConfirmed: boolean; requiredItemCount: number; hashSchemaVersion: string; current: boolean
}
export type PreparationDetail = {
  preparation: PreparationSummary; items: PreparationItem[]; latestVerification: PreparationVerification | null
  requirementSource: 'EXTRACTED' | 'NONE_FOUND' | 'NOT_EXTRACTED'
}
export type StartedPreparation = Pick<PreparationSummary, 'preparationId' | 'noticeId' | 'announcementId' | 'status' | 'lifecycleSeq' | 'checklistVerificationStatus' | 'requiredCount' | 'completedRequiredCount'> & { created: boolean; analyzedNoticeVersionId: string | null }
export type ItemChanged = { item: PreparationItem; preparation: PreparationSummary }
export type ItemInput = { title: string; description?: string; required?: boolean; itemType?: ItemType; dueAt?: string }
export type ItemUpdate = Partial<ItemInput> & { assigneeUserId?: string; unassign?: boolean; version: number } & (
  { checked?: boolean; notApplicable?: never } | { notApplicable: boolean; checked?: never }
)
export type DocumentSuggestion = { itemId: string; documentId: string; score: number; reasons: string[]; rulesVersion: string; validity?: 'VALID' | 'UNKNOWN'; validUntil?: string | null }
/** 내가 맡은 준비 항목(GET .../preparations/assigned-items) */
export type AssignedItem = { preparationId: string; preparationStatus: PreparationStatus; noticeTitle: string | null; item: PreparationItem }
export type CompanyDocument = { documentId: string; displayName: string; originalName: string; documentType: string; documentStatus: string }

const base = (companyId: string) => `/companies/${encodeURIComponent(companyId)}/preparations`
const one = (companyId: string, id: string) => `${base(companyId)}/${encodeURIComponent(id)}`
export function createPreparationApi(fetcher?: typeof fetch) {
  const request = <T>(method: 'GET' | 'POST' | 'PATCH' | 'PUT' | 'DELETE', path: string, body?: unknown, signal?: AbortSignal) => api<T>(method, path, { body, signal, fetcher }).then(result => result.data)
  return {
    list: (companyId: string, signal?: AbortSignal) => request<PreparationSummary[]>('GET', base(companyId), undefined, signal),
    assigned: (companyId: string, signal?: AbortSignal) => request<AssignedItem[]>('GET', `${base(companyId)}/assigned-items`, undefined, signal),
    detail: (companyId: string, id: string, signal?: AbortSignal) => request<PreparationDetail>('GET', one(companyId, id), undefined, signal),
    remove: (companyId: string, preparationId: string) => request<{ preparationId: string; noticeId: string }>('DELETE', one(companyId, preparationId)),
    start: (companyId: string, noticeId: string) => request<StartedPreparation>('POST', base(companyId), { noticeId }),
    addItem: (companyId: string, id: string, body: ItemInput) => request<ItemChanged>('POST', `${one(companyId, id)}/items`, body),
    updateItem: (companyId: string, id: string, itemId: string, body: ItemUpdate) => request<ItemChanged>('PATCH', `${one(companyId, id)}/items/${encodeURIComponent(itemId)}`, body),
    deleteItem: (companyId: string, id: string, itemId: string) => request<PreparationSummary>('DELETE', `${one(companyId, id)}/items/${encodeURIComponent(itemId)}`),
    reconfirm: (companyId: string, id: string, item: PreparationItem, summary: PreparationSummary, checked: boolean) => request<ItemChanged>('POST', `${one(companyId, id)}/items/${encodeURIComponent(item.itemId)}/reconfirmation`, { noticeVersionId: summary.currentNoticeVersionId, checked, version: item.version }),
    verify: (companyId: string, summary: PreparationSummary, noRequiredItemsConfirmed: boolean) => request<{ verification: PreparationVerification; reused: boolean; preparation: PreparationSummary }>('POST', `${one(companyId, summary.preparationId)}/submission-verifications`, { noticeVersionId: summary.currentNoticeVersionId, version: summary.version, noRequiredItemsConfirmed }),
    stop: (companyId: string, id: string) => request<PreparationSummary>('POST', `${one(companyId, id)}/stop`),
    resume: (companyId: string, id: string) => request<PreparationSummary>('POST', `${one(companyId, id)}/resume`),
    suggest: (companyId: string, id: string) => request<DocumentSuggestion[]>('POST', `${one(companyId, id)}/document-suggestions`),
    link: (companyId: string, id: string, itemId: string, documentId: string, linked: boolean) => request<ItemChanged>(linked ? 'PUT' : 'DELETE', `${one(companyId, id)}/items/${encodeURIComponent(itemId)}/documents/${encodeURIComponent(documentId)}`),
    documents: (companyId: string, signal?: AbortSignal) => allPages<CompanyDocument>(`/companies/${encodeURIComponent(companyId)}/documents`, signal, fetcher),
  }
}
export const preparationApi = createPreparationApi()
