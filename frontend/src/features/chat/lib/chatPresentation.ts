import { ApiError } from '../../../shared/api/httpClient'
import type { ChatAccess, ChatEvidence, ChatMessage, ChatReference } from '../api/chatApi'
import { ChatStreamError } from './chatStream'
import type { Evidence, Message, Reference } from '../model/conversation'

export const isConversationId = (value: string | null | undefined): value is string => !!value && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(value)
export const pendingMessage = (message: Message) => message.role === 'ai' && ['RESERVED', 'STREAMING', 'GENERATING'].includes(message.status ?? '')
export const finishedMessage = (message: Message) => ['COMPLETED', 'SUCCEEDED'].includes(message.status ?? '')
const screens: Record<string, { to: string; label: string }> = {
  COMPANY_PROFILE: { to: '/company', label: '회사 정보' }, DOCUMENTS: { to: '/documents', label: '자료함' },
  NOTICE_LIST: { to: '/notices', label: '전체 공고' }, RECOMMENDATIONS: { to: '/home', label: '맞춤 공고' },
}
export function chatReferences(items: ChatReference[] = []): Reference[] {
  return items.flatMap((item): Reference[] => {
    if (!item || typeof item !== 'object') return []
    if (item.type === 'SCREEN' && item.route && Object.hasOwn(screens, item.route)) return [{ kind: 'screen', ...screens[item.route] }]
    if (item.type === 'NOTICE' && isConversationId(item.id)) return [{ kind: 'notice', to: `/notices/${item.id}`, label: item.label || '공고 보기' }]
    return []
  }).filter((item, index, all) => all.findIndex(other => other.to === item.to) === index)
}
export function chatEvidence(items: ChatEvidence[] = []): Evidence[] {
  return items.flatMap((item): Evidence[] => {
    if (!item || typeof item !== 'object') return []
    let quote = typeof item.quote === 'string' ? item.quote : typeof item.text === 'string' ? item.text : undefined
    let document = typeof item.title === 'string' && item.title.trim() ? item.title.trim() : '근거 자료'
    if (item.sourceType === 'COMPANY_PROFILE') {
      if (typeof item.evidenceId === 'string' && item.evidenceId.startsWith('performance-summary:')) return []
      // 예전 대화의 기업 스냅샷은 원문 인용이 아니다. 서버가 보낸 일반 문서 인용은 그대로 표시한다.
      if (quote && /^\s*(?:\{\s*["}]|\[\s*[{"\]])/u.test(quote)) {
        try {
          const snapshot = JSON.parse(quote)
          if (snapshot?.kind === 'PERFORMANCE_SUMMARY') return []
          if (document === snapshot?.field || document === snapshot?.kind) document = '회사 정보'
        } catch { /* 완성되지 않은 스냅샷도 화면에 노출하지 않는다. */ }
        quote = '회사 정보에서 상세 내용을 확인할 수 있습니다.'
      }
    }
    const section = [item.location?.sectionTitle, item.location?.section].find(value => typeof value === 'string' && value.trim())
    return [{
      document,
      ...(typeof item.location?.page === 'number' && item.location.page > 0 ? { page: item.location.page } : {}),
      ...(section ? { section: section.trim() } : {}),
      quote,
    }]
  })
}
export function historyMessages(messages: ChatMessage[]): Message[] {
  let clientId: string | null = null
  return messages.map(message => {
    if (message.role === 'USER') clientId = message.clientMessageId
    return { id: message.messageId, role: message.role === 'USER' ? 'user' : 'ai', text: message.content ?? '', status: message.status,
      // The current history contract only puts clientMessageId on the USER row.
      clientMessageId: message.clientMessageId ?? (message.role === 'ASSISTANT' ? clientId : null),
      evidence: chatEvidence(message.result?.evidence), references: chatReferences(message.result?.references) }
  })
}
const sameMessage = (a: Message, b: Message) => !!a.id && a.id === b.id || !!a.clientMessageId && a.clientMessageId === b.clientMessageId && a.role === b.role
export function mergeHistory(existing: Message[], incoming: Message[], older = false): Message[] {
  // Incoming history is authoritative, including withdrawn evidence/content.
  const retained = existing.filter(message => !incoming.some(other => sameMessage(message, other)))
  return older ? [...incoming, ...retained] : [...retained, ...incoming]
}
const accessReasons = new Map([
  ['CHAT_UNAVAILABLE', '대화 서버 연결을 준비하고 있습니다. 잠시 후 다시 확인해 주세요.'],
  ['CHAT_TRIAL_EXHAUSTED', '공개 데이터 체험 한도에 도달했습니다. 이전 대화는 계속 볼 수 있습니다.'],
  ['CHAT_TRIAL_BUSY', '다른 체험 답변을 처리하고 있습니다. 대화 기록에서 확인해 주세요.'],
  ['CHAT_TRIAL_USAGE_UNCERTAIN', '이전 질문의 사용량을 확인해야 합니다. 추가 전송은 보류하고 운영자에게 문의해 주세요.'],
])
export function chatAccessNotice(access: ChatAccess) {
  return access.available ? null : accessReasons.get(access.blockedReason) ?? '현재 새 질문을 보낼 수 없습니다.'
}
export function trialAllowance(access: ChatAccess) {
  if (access.dataBasis !== 'PUBLIC_ONLY') return null
  if (access.remainingAttempts == null) return '공개 데이터 체험'
  const limit = access.attemptLimit == null ? '' : `${access.attemptLimit}회 중 `
  return `공개 데이터 체험 · ${limit}${access.remainingAttempts}회 남음`
}
export function chatError(error: unknown) {
  if (error instanceof ApiError || error instanceof ChatStreamError) {
    const reason = accessReasons.get(error.code)
    if (reason) return reason
    if (error.code === 'TOO_MANY_REQUESTS' || error instanceof ApiError && error.status === 429) {
      return '지금은 대화 요청을 받을 수 없습니다. 잠시 후 다시 확인해 주세요.'
    }
  }
  if (error instanceof ApiError) {
    if (error.status === 401) return '로그인 상태를 확인해 주세요.'
    if (error.status === 403) return '회사 연결과 대화 이용 권한을 확인해 주세요.'
    if (error.status === 404) return '이 대화를 열 수 없습니다. 대화 목록을 확인해 주세요.'
    if (error.status === 422) return '질문 내용을 확인해 주세요.'
  }
  return '대화 상태를 확인하지 못했습니다. 다시 확인해 주세요.'
}
export function messageStatusText(message: Message) {
  if (pendingMessage(message)) return '답변을 준비하고 있습니다.'
  if (message.status === 'CANCELLED') return '답변을 중지했습니다.'
  if (message.status === 'FAILED') return '답변을 완료하지 못했습니다.'
  if (message.status === 'UNKNOWN' || message.status === 'RECOVERING') return '답변 상태 확인이 필요합니다.'
  return ''
}
