import type { ChatEvidence, ChatInformationRequest, ChatReference } from '../api/chatApi'

export type ChatEvent =
  | { type: 'message.started'; data: { messageId: string; replayed?: boolean } }
  | { type: 'message.progress'; data: { phase?: string } }
  | { type: 'delta'; data: { text: string } }
  | { type: 'evidence'; data: ChatEvidence }
  | { type: 'references'; data: { items: ChatReference[] } }
  | { type: 'info.requested'; data: ChatInformationRequest }
  | { type: 'message.completed'; data: { messageId: string; finishReason?: string } }

export class ChatStreamError extends Error {
  readonly code: string
  constructor(code = 'HISTORY_RECOVERY_REQUIRED') { super('대화 이력에서 답변 상태를 확인합니다.'); this.code = code }
}

/** Incremental SSE framing: UTF-8 is decoded by the reader; CRLF may span chunks. */
export function createSseParser(onEvent: (name: string, data: string) => void) {
  let buffer = '', name = '', data: string[] = [], size = 0
  return (chunk: string) => {
    buffer += chunk
    if (buffer.length + size > 2_000_000) throw new ChatStreamError('STREAM_TOO_LARGE')
    let newline: number
    while ((newline = buffer.indexOf('\n')) !== -1) {
      const line = buffer.slice(0, newline).replace(/\r$/, '')
      buffer = buffer.slice(newline + 1)
      if (!line) {
        if (data.length) onEvent(name || 'message', data.join('\n'))
        name = ''; data = []; size = 0
      } else if (!line.startsWith(':')) {
        const colon = line.indexOf(':')
        const field = colon < 0 ? line : line.slice(0, colon)
        const value = colon < 0 ? '' : line.slice(colon + 1).replace(/^ /, '')
        if (field === 'event') name = value
        if (field === 'data') { data.push(value); size += value.length }
      }
    }
    // An unterminated frame at EOF is intentionally not dispatched.
  }
}

export async function readChatStream(response: Response, onEvent: (event: ChatEvent) => void, signal: AbortSignal, idleTimeoutMs = 45_000) {
  if (!response.body) throw new ChatStreamError()
  const reader = response.body.getReader()
  const decoder = new TextDecoder()
  let completed = false
  let timedOut = false
  let timer: ReturnType<typeof setTimeout> | undefined
  const armTimeout = () => {
    clearTimeout(timer)
    // Heartbeats reset this timer too. An idle transport is recovered via GET history,
    // not by cancelling the server generation or reposting the question.
    timer = setTimeout(() => { timedOut = true; void reader.cancel().catch(() => {}) }, idleTimeoutMs)
  }
  const parse = createSseParser((type, text) => {
    if (completed) return
    const known = ['message.started', 'message.progress', 'delta', 'evidence', 'references', 'info.requested', 'message.completed', 'error']
    if (!known.includes(type)) return
    let data: Record<string, unknown>
    try { data = JSON.parse(text) } catch { throw new ChatStreamError('INVALID_EVENT') }
    if (!data || typeof data !== 'object') throw new ChatStreamError('INVALID_EVENT')
    if (type === 'error') throw new ChatStreamError(typeof data.code === 'string' ? data.code : undefined)
    if ((type === 'message.started' || type === 'message.completed') && typeof data.messageId !== 'string' || type === 'delta' && typeof data.text !== 'string' || type === 'references' && !Array.isArray(data.items) || type === 'info.requested' && typeof data.requestId !== 'string') throw new ChatStreamError('INVALID_EVENT')
    if (type === 'message.completed') completed = true
    onEvent({ type, data } as ChatEvent)
  })
  const abort = () => { void reader.cancel().catch(() => {}) }
  signal.addEventListener('abort', abort, { once: true })
  try {
    signal.throwIfAborted()
    armTimeout()
    while (!completed) {
      const { value, done } = await reader.read()
      signal.throwIfAborted()
      if (timedOut) throw new ChatStreamError('STREAM_TIMEOUT')
      if (done) { parse(decoder.decode()); break }
      armTimeout()
      parse(decoder.decode(value, { stream: true }))
    }
    if (!completed) throw new ChatStreamError()
  } finally {
    clearTimeout(timer)
    signal.removeEventListener('abort', abort)
    await reader.cancel().catch(() => {})
    reader.releaseLock()
  }
}
