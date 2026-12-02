import { api, apiEventStream } from '../../../shared/api/httpClient'
import { readChatStream, type ChatEvent } from '../lib/chatStream'

export type ConversationType = 'GENERAL' | 'NOTICE'
export type ChatAccess = {
  available: boolean
  dataBasis: 'PUBLIC_ONLY' | 'COMPANY_SHARED'
  blockedReason: string
  remainingAttempts?: number
  remainingTokens?: number
  attemptLimit?: number
}
export type ChatEvidence = { evidenceId?: string; sourceType?: string; title?: string; quote?: string; text?: string; documentId?: string; location?: { page?: number; section?: string; sectionTitle?: string } }
export type ChatReference = { type: string; route?: string; id?: string; label?: string }
export type ChatInformationRequest = { requestId: string; field: string; reason: string; status: string; allowedResponses?: string[]; scope?: { target?: string; field?: string } }
export type InformationResponse =
  | { responseType: 'DIRECT_INPUT'; value: string; confirmed: true }
  | { responseType: 'DOCUMENT'; documentId: string }
  | { responseType: 'LATER' }
  | { responseType: 'NOT_AVAILABLE'; notAvailableReason: 'UNKNOWN' }
  | { responseType: 'NOT_AVAILABLE'; notAvailableReason: 'CONFIRMED_NOT_HELD' | 'EVIDENCE_UNAVAILABLE'; confirmed: true; statementScope: { target: 'COMPANY'; field: string; periodStart?: string; periodEnd?: string } }
export type InformationResponseResult = {
  requestId: string; status: string; replayed?: boolean; applicationStatus?: string; confirmationStatus?: string
  profileApplied?: boolean; statementRecorded?: boolean; dispatchRequestId?: string | null; nextAction?: string
}
export type InformationDocumentStatus = {
  documentId: string; uploadStatus: string; processingStatus: string; parsingStatus: string
  extractionStatus: string; confirmationStatus: string; profileApplicationStatus: string
  candidateCount?: number; pendingReviewCount?: number; appliedCount?: number
}
export type ChatResult = { evidence?: ChatEvidence[]; references?: ChatReference[] }
export type ChatMessage = { messageId: string; role: 'USER' | 'ASSISTANT'; content: string | null; status: string; clientMessageId: string | null; result?: ChatResult | null }
export type ChatConversation = { conversationId: string; conversationType?: ConversationType; type?: ConversationType; noticeId: string | null; title: string | null; startedAt: string; lastMessageAt: string | null; lastMessagePreview?: string; created?: boolean }
export type ChatList = { items: ChatConversation[]; nextCursor: string | null; hasNext: boolean }
export type ChatHistory = ChatConversation & { messages: ChatMessage[]; hasMoreMessages: boolean; nextMessageCursor: number | null; informationRequests?: ChatInformationRequest[] }
export type ChatContext = { noticeId?: string; title?: string }
export interface ChatGateway {
  access(companyId: string, conversationId?: string, signal?: AbortSignal): Promise<ChatAccess>
  create(companyId: string, context: ChatContext, signal?: AbortSignal): Promise<ChatConversation>
  list(companyId: string, cursor?: string, signal?: AbortSignal): Promise<ChatList>
  history(id: string, cursor?: number, signal?: AbortSignal): Promise<ChatHistory>
  stream(id: string, content: string, clientMessageId: string, onEvent: (event: ChatEvent) => void, signal: AbortSignal): Promise<void>
  cancel(id: string, clientMessageId: string, signal?: AbortSignal): Promise<void>
  suggestions(id: string, signal?: AbortSignal): Promise<string[]>
  respond(id: string, requestId: string, body: InformationResponse, signal?: AbortSignal): Promise<InformationResponseResult>
  documentStatus(id: string, requestId: string, documentId: string, signal?: AbortSignal): Promise<InformationDocumentStatus>
}
const path = (id: string) => `/conversations/${encodeURIComponent(id)}`
/** 공고 화면을 열 때: 서버가 그 공고의 원문 섹션을 미리 임베딩해 첫 질문을 빠르게 한다(204, 본문 없음) */
export const warmNoticeChat = (companyId: string, noticeId: string, signal?: AbortSignal): Promise<void> =>
  api<void>('POST', `/conversations/notice-warmups?${new URLSearchParams({ companyId, noticeId })}`, { signal }).then(() => undefined)
export const chatApi: ChatGateway = {
  access: (companyId, conversationId, signal) => {
    const query = new URLSearchParams({ companyId })
    if (conversationId) query.set('conversationId', conversationId)
    return api<ChatAccess>('GET', `/conversations/access?${query}`, { signal }).then(r => r.data)
  },
  create: (companyId, context, signal) => api<ChatConversation>('POST', '/conversations', { signal, body: { companyId, conversationType: context.noticeId ? 'NOTICE' : 'GENERAL', ...(context.noticeId ? { noticeId: context.noticeId } : {}) } }).then(r => r.data),
  list: (companyId, cursor, signal) => {
    const query = new URLSearchParams({ companyId, size: '20' })
    if (cursor) query.set('cursor', cursor)
    return api<ChatList>('GET', `/conversations?${query}`, { signal }).then(r => r.data)
  },
  history: (id, cursor, signal) => api<ChatHistory>('GET', `${path(id)}?size=50${cursor === undefined ? '' : `&cursor=${cursor}`}`, { signal }).then(r => r.data),
  stream: async (id, content, clientMessageId, onEvent, signal) => {
    const response = await apiEventStream(`${path(id)}/messages/stream`, { content, clientMessageId }, { signal })
    await readChatStream(response, onEvent, signal)
  },
  cancel: (id, clientMessageId, signal) => api<void>('POST', `${path(id)}/messages/${encodeURIComponent(clientMessageId)}/cancel`, { signal }).then(() => undefined),
  suggestions: (id, signal) => api<string[]>('GET', `${path(id)}/suggested-questions`, { signal }).then(r => r.data),
  respond: (id, requestId, body, signal) => api<InformationResponseResult>('POST', `${path(id)}/info-requests/${encodeURIComponent(requestId)}/responses`, { body, signal }).then(r => r.data),
  documentStatus: (id, requestId, documentId, signal) => api<InformationDocumentStatus>('GET', `${path(id)}/info-requests/${encodeURIComponent(requestId)}/documents/${encodeURIComponent(documentId)}/status`, { signal }).then(r => r.data),
}
