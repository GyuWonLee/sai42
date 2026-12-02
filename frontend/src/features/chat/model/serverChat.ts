import { ApiError } from '../../../shared/api/httpClient'
import type { ChatAccess, ChatContext, ChatConversation, ChatGateway, ChatHistory, ChatInformationRequest, InformationResponse, InformationResponseResult } from '../api/chatApi'
import { informationError } from '../lib/chatInformation'
import type { ChatEvent } from '../lib/chatStream'
import { chatError, chatEvidence, chatReferences, historyMessages, isConversationId, mergeHistory, pendingMessage } from '../lib/chatPresentation'
import type { Message } from './conversation'

export type ChatThread = {
  key: string; id?: string; noticeId?: string | null; title: string; type: 'GENERAL' | 'NOTICE'; draft: string
  messages: Message[]; informationRequests: ChatInformationRequest[]; loaded: boolean; loading: boolean; loadingMore: boolean
  hasMore: boolean; cursor: number | null; phase: 'idle' | 'preparing' | 'sending' | 'recovering' | 'pending' | 'cancelling'
  error: string | null; pendingId?: string
  suggestions: string[]; suggestionsLoading: boolean; suggestionsLoaded: boolean; suggestionsError: string | null
  informationResponses: Record<string, { loading: boolean; error: string | null; result?: InformationResponseResult; documentId?: string }>
}
type ChatSnapshot = { currentKey: string; threads: Record<string, ChatThread>; access: ChatAccess | null; accessError: string | null; list: ChatConversation[]; listLoading: boolean; listError: string | null; listCursor: string | null; listHasMore: boolean }
type Operation = { controller: AbortController; epoch: number; cancelling?: boolean }
type Options = { pointers?: Record<string, string>; remember?: (pointers: Record<string, string>) => void; pollMs?: number; maxPolls?: number }
const newThread = (key: string, context: ChatContext = {}, id?: string): ChatThread => ({ key, id, noticeId: context.noticeId, title: context.title || '새 대화', type: context.noticeId ? 'NOTICE' : 'GENERAL', draft: '', messages: [], informationRequests: [], loaded: !id, loading: false, loadingMore: false, hasMore: false, cursor: null, phase: 'idle', error: null, suggestions: [], suggestionsLoading: false, suggestionsLoaded: false, suggestionsError: null, informationResponses: {} })

/** Owns requests outside panel/fullscreen mounts. All server content stays in memory. */
export class ServerChat {
  private gateway: ChatGateway
  private companyId: string
  private options: Options
  private listeners = new Set<() => void>()
  private epoch = 0
  private controllers = new Set<AbortController>()
  private accessRead?: Operation
  private operations = new Map<string, Operation>()
  private reads = new Map<string, Operation>()
  private suggestionReads = new Map<string, Operation>()
  private responses = new Map<string, Operation>()
  private unconfirmedSends = new Map<string, { clientMessageId: string; text: string; error?: unknown }>()
  private timers = new Map<string, ReturnType<typeof setTimeout>>()
  private aliases: Record<string, string> = {}
  private pointers: Record<string, string>
  private generalKey: string
  private state: ChatSnapshot
  constructor(gateway: ChatGateway, companyId: string, options: Options = {}) {
    this.gateway = gateway; this.companyId = companyId; this.options = options
    this.pointers = Object.fromEntries(Object.entries(options.pointers ?? {}).filter(([, id]) => isConversationId(id)))
    this.generalKey = this.pointers.general ?? `draft:${crypto.randomUUID()}`
    this.state = { currentKey: this.generalKey, threads: { [this.generalKey]: newThread(this.generalKey, {}, this.pointers.general) }, access: null, accessError: null, list: [], listLoading: false, listError: null, listCursor: null, listHasMore: false }
  }
  subscribe = (listener: () => void) => { this.listeners.add(listener); return () => { this.listeners.delete(listener) } }
  getSnapshot = () => this.state
  private emit(patch: Partial<ChatSnapshot>) { this.state = { ...this.state, ...patch }; this.listeners.forEach(listener => listener()) }
  private key(key: string) { return this.aliases[key] ?? key }
  private thread(key: string) { return this.state.threads[this.key(key)] }
  private update(key: string, patch: Partial<ChatThread>) {
    key = this.key(key)
    if (this.state.threads[key]) this.emit({ threads: { ...this.state.threads, [key]: { ...this.state.threads[key], ...patch } } })
  }
  private request(): Operation { const controller = new AbortController(); this.controllers.add(controller); return { controller, epoch: this.epoch } }
  private alive(operation: Operation) { return operation.epoch === this.epoch && !operation.controller.signal.aborted }
  private release(operation: Operation) { this.controllers.delete(operation.controller) }
  private select(key: string, threads = this.state.threads) {
    if (key === this.state.currentKey) return
    this.accessRead?.controller.abort()
    this.emit({ currentKey: key, threads, access: null, accessError: null })
  }
  async refreshAccess() {
    const current = this.thread(this.state.currentKey)
    this.accessRead?.controller.abort()
    const operation = this.request()
    this.accessRead = operation
    try {
      const access = await this.gateway.access(this.companyId, current.id, operation.controller.signal)
      if (this.alive(operation)) this.emit({ access, accessError: null })
    } catch (error) {
      if (this.alive(operation)) this.emit({ access: null, accessError: chatError(error) })
    } finally {
      if (this.accessRead === operation) this.accessRead = undefined
      this.release(operation)
    }
  }
  private remember(conversation: ChatConversation, selected = false) {
    if (!conversation.noticeId && !selected) return
    const context = conversation.noticeId ? `notice:${conversation.noticeId}` : 'general'
    this.pointers = { ...this.pointers, [context]: conversation.conversationId }
    if (!conversation.noticeId) this.generalKey = conversation.conversationId
    this.options.remember?.(Object.fromEntries(Object.entries(this.pointers).slice(-30)))
  }
  setContext(context: ChatContext) {
    const key = context.noticeId ? this.pointers[`notice:${context.noticeId}`] ?? `notice:${context.noticeId}` : this.generalKey
    if (!this.state.threads[key]) this.emit({ threads: { ...this.state.threads, [key]: newThread(key, context, isConversationId(key) ? key : undefined) } })
    this.select(key)
  }
  open(id: string) {
    if (!isConversationId(id)) return
    const listed = this.state.list.find(item => item.conversationId === id)
    if (!this.state.threads[id]) this.emit({ threads: { ...this.state.threads, [id]: newThread(id, { noticeId: listed?.noticeId ?? undefined, title: listed?.title ?? undefined }, id) } })
    this.select(id)
    if (listed) this.remember(listed, true)
    void this.load(id)
  }
  newConversation() {
    const key = `draft:${crypto.randomUUID()}`
    this.generalKey = key
    delete this.pointers.general
    this.options.remember?.({ ...this.pointers })
    this.select(key, { ...this.state.threads, [key]: newThread(key) })
  }
  setDraft(text: string) { this.update(this.state.currentKey, { draft: text }) }
  async loadList(more = false) {
    if (this.state.listLoading || more && !this.state.listHasMore) return
    const operation = this.request(), cursor = more ? this.state.listCursor ?? undefined : undefined
    this.emit({ listLoading: true, listError: null })
    try {
      const page = await this.gateway.list(this.companyId, cursor, operation.controller.signal)
      if (!this.alive(operation)) return
      const list = more ? [...this.state.list, ...page.items] : page.items
      this.emit({ list: list.filter((item, index) => list.findIndex(other => other.conversationId === item.conversationId) === index), listCursor: page.nextCursor, listHasMore: page.hasNext && !!page.nextCursor && page.nextCursor !== cursor })
    } catch (error) { if (this.alive(operation)) this.emit({ listError: chatError(error) }) }
    finally { if (this.alive(operation)) this.emit({ listLoading: false }); this.release(operation) }
  }
  private applyHistory(key: string, history: ChatHistory, older = false) {
    key = this.key(key)
    const thread = this.thread(key)
    const incoming = historyMessages(history.messages)
    // Only a successful newest-page read after the stream ends can establish
    // that an unacknowledged question was not saved. Retain it across read errors.
    const unconfirmed = !older && !this.operations.has(key) ? this.unconfirmedSends.get(key) : undefined
    const unsent = unconfirmed && !history.messages.some(message => message.clientMessageId === unconfirmed.clientMessageId) ? unconfirmed : undefined
    if (unconfirmed) this.unconfirmedSends.delete(key)
    const retained = unsent ? thread.messages.filter(message => message.clientMessageId !== unsent.clientMessageId) : thread.messages
    const messages = mergeHistory(retained, incoming, older)
    const pending = [...messages].reverse().find(pendingMessage)
    this.remember(history, this.state.currentKey === this.key(key))
    // Keep the oldest cursor already reached when refreshing the newest page.
    const updateCursor = older || !thread.loaded || thread.cursor == null && thread.hasMore || !thread.messages.length
    this.update(key, { title: history.title || (history.noticeId ? thread.title : '새 대화'), type: history.conversationType ?? history.type ?? (history.noticeId ? 'NOTICE' : 'GENERAL'), noticeId: history.noticeId, loaded: true,
      messages, informationRequests: history.informationRequests ?? [], error: unsent ? chatError(unsent.error) : null,
      ...(unsent ? { draft: thread.draft || unsent.text } : {}),
      ...(updateCursor ? { cursor: history.nextMessageCursor, hasMore: history.hasMoreMessages && history.nextMessageCursor != null } : {}),
      ...(older || this.operations.has(this.key(key)) ? {} : { pendingId: pending?.clientMessageId ?? undefined, phase: pending ? 'pending' : 'idle' }),
    })
  }
  private forgetUnavailable(key: string, error: unknown) {
    if (!(error instanceof ApiError) || ![401, 403, 404].includes(error.status)) return false
    for (const [readKey, read] of this.suggestionReads) if (this.key(readKey) === this.key(key)) read.controller.abort()
    clearTimeout(this.timers.get(key)); this.timers.delete(key)
    this.unconfirmedSends.delete(key)
    this.update(key, { messages: [], informationRequests: [], informationResponses: {}, suggestions: [], suggestionsLoaded: false, suggestionsLoading: false, pendingId: undefined, phase: 'idle', loaded: false, hasMore: false, cursor: null })
    this.pointers = Object.fromEntries(Object.entries(this.pointers).filter(([, id]) => id !== this.thread(key)?.id))
    this.options.remember?.({ ...this.pointers })
    return true
  }
  async load(key = this.state.currentKey, older = false) {
    key = this.key(key)
    const thread = this.thread(key)
    if (!thread?.id || this.reads.has(key) || this.responses.has(key) || thread.phase === 'cancelling' || older && !thread.hasMore || this.operations.has(key)) return
    const operation = this.request(), cursor = older ? thread.cursor ?? undefined : undefined
    this.reads.set(key, operation)
    this.update(key, older ? { loadingMore: true } : { loading: true, error: null })
    try {
      const history = await this.gateway.history(thread.id, cursor, operation.controller.signal)
      if (!this.alive(operation)) return
      this.applyHistory(key, history, older)
      if (older && history.nextMessageCursor === cursor) this.update(key, { hasMore: false })
      if (!older && this.thread(key).phase === 'pending') this.scheduleRecovery(key, 0)
    } catch (error) {
      if (this.alive(operation)) {
        this.forgetUnavailable(key, error)
        this.update(key, { error: chatError(error) })
      }
    } finally {
      if (this.reads.get(key) === operation) this.reads.delete(key)
      if (this.alive(operation)) this.update(key, { loading: false, loadingMore: false })
      this.release(operation)
    }
  }
  private async ensureConversation(key: string, operation: Operation): Promise<string | null> {
    const thread = this.thread(key)
    if (thread.id) return thread.id
    const created = await this.gateway.create(this.companyId, { noticeId: thread.noticeId ?? undefined }, operation.controller.signal)
    if (!this.alive(operation)) return null
    if (!isConversationId(created.conversationId)) throw new Error('Invalid conversation')
    const id = created.conversationId
    const latest = this.thread(key)
    this.remember(created, this.state.currentKey === key || this.generalKey === key)
    this.aliases[key] = id
    this.operations.delete(key); this.operations.set(id, operation)
    const threads = { ...this.state.threads, [id]: { ...latest, id, key: id, loaded: false, title: created.title || latest.title } }
    delete threads[key]
    if (this.state.currentKey === key) this.select(id, threads)
    else this.emit({ threads })
    // 200 may reuse an existing NOTICE conversation; always restore it before appending.
    const history = await this.gateway.history(id, undefined, operation.controller.signal)
    if (!this.alive(operation)) return null
    this.applyHistory(id, history)
    return id
  }
  async loadSuggestions(key = this.state.currentKey, create = false) {
    key = this.key(key)
    const thread = this.thread(key)
    if (!thread?.loaded || this.suggestionReads.has(key) || this.operations.has(key) || this.reads.has(key) || !thread.id && (!create || !this.state.access?.available)) return
    const operation = this.request(), creating = !thread.id
    this.suggestionReads.set(key, operation)
    this.update(key, { suggestionsLoading: true, suggestionsError: null })
    if (creating) { this.operations.set(key, operation); this.update(key, { phase: 'preparing' }) }
    try {
      const id = thread.id ?? await this.ensureConversation(key, operation)
      if (!id || !this.alive(operation)) return
      key = this.key(key)
      const suggestions = await this.gateway.suggestions(id, operation.controller.signal)
      if (this.alive(operation)) this.update(key, { suggestions: [...new Set(suggestions.filter(text => typeof text === 'string' && text.trim()))], suggestionsLoaded: true })
    } catch (error) {
      if (this.alive(operation)) {
        key = this.key(key)
        const unavailable = this.forgetUnavailable(key, error)
        if (unavailable || !this.thread(key).loaded) this.update(key, { error: chatError(error) })
        else this.update(key, { suggestionsError: '추천 질문을 불러오지 못했습니다. 직접 질문하거나 다시 확인해 주세요.' })
      }
    } finally {
      key = this.key(key)
      for (const [readKey, read] of this.suggestionReads) if (read === operation) this.suggestionReads.delete(readKey)
      if (this.operations.get(key) === operation) this.operations.delete(key)
      if (this.alive(operation)) {
        this.update(key, { suggestionsLoading: false })
        if (creating) {
          const pending = this.thread(key).messages.find(pendingMessage)
          this.update(key, { phase: pending ? 'pending' : 'idle', pendingId: pending?.clientMessageId ?? undefined })
          if (pending) this.scheduleRecovery(key, 0)
          if (this.state.currentKey === key) void this.refreshAccess()
        }
      }
      this.release(operation)
    }
  }
  async respondInformation(key: string, requestId: string, body: InformationResponse): Promise<'document-unavailable' | void> {
    key = this.key(key)
    const thread = this.thread(key), request = thread?.informationRequests.find(item => item.requestId === requestId)
    if (!thread?.id || !thread.loaded || thread.phase !== 'idle' || this.reads.has(key) || this.responses.has(key)
      || this.state.access?.dataBasis !== 'COMPANY_SHARED' || request?.status !== 'OPEN' || !request.allowedResponses?.includes(body.responseType)) return
    const operation = this.request()
    this.responses.set(key, operation)
    const updateResponse = (patch: Partial<ChatThread['informationResponses'][string]>) => this.update(key, {
      informationResponses: { ...this.thread(key).informationResponses, [requestId]: { ...this.thread(key).informationResponses[requestId], loading: false, error: null, ...patch } },
    })
    updateResponse({ loading: true })
    try {
      const result = await this.gateway.respond(thread.id, requestId, body, operation.controller.signal)
      if (!this.alive(operation)) return
      updateResponse({ result, documentId: body.responseType === 'DOCUMENT' ? body.documentId : undefined })
      this.update(key, { informationRequests: this.thread(key).informationRequests.map(item => item.requestId === requestId ? { ...item, status: result.status } : item) })
    } catch (error) {
      if (!this.alive(operation)) return
      if (error instanceof ApiError && error.status === 404) {
        // The response endpoint uses 404 for the room, request, and document alike.
        this.responses.delete(key)
        await this.load(key)
        if (!this.alive(operation)) return
        const current = this.thread(key)
        if (current.error || !current.informationRequests.some(item => item.requestId === requestId && item.status === 'OPEN')) return
        if (body.responseType === 'DOCUMENT') {
          updateResponse({ error: '선택한 자료를 열 수 없습니다. 다른 자료를 선택해 주세요.' })
          return 'document-unavailable'
        }
        updateResponse({ error: informationError(error) })
      } else if (this.forgetUnavailable(key, error)) this.update(key, { error: informationError(error) })
      else updateResponse({ error: informationError(error) })
    } finally {
      if (this.responses.get(key) === operation) this.responses.delete(key)
      if (this.alive(operation)) {
        const response = this.thread(key).informationResponses[requestId]
        if (response) updateResponse({ loading: false, error: response.error })
      }
      this.release(operation)
    }
  }
  async send(content: string) {
    let key = this.state.currentKey
    const initial = this.thread(key), text = content.trim()
    if (!text || !this.companyId || !this.state.access?.available || this.reads.has(key) || this.responses.has(key) || initial.phase !== 'idle' || this.operations.has(key)) return
    if (initial.id && !initial.loaded) { await this.load(key); return }
    const operation = this.request(), clientMessageId = crypto.randomUUID()
    this.operations.set(key, operation)
    this.update(key, { phase: 'sending', error: null, draft: '' })
    let attempted = false
    try {
      const id = await this.ensureConversation(key, operation)
      if (!id || !this.alive(operation)) return
      key = id
      const pending = this.thread(key).messages.find(pendingMessage)
      if (pending) { this.update(key, { phase: 'pending', pendingId: pending.clientMessageId ?? undefined, draft: text }); return }
      attempted = true
      this.unconfirmedSends.set(key, { clientMessageId, text })
      this.update(key, { pendingId: clientMessageId, messages: [...this.thread(key).messages,
        { id: `user:${clientMessageId}`, clientMessageId, role: 'user', text, status: 'COMPLETED' },
        { id: `assistant:${clientMessageId}`, clientMessageId, role: 'ai', text: '', status: 'RESERVED' }],
      })
      await this.gateway.stream(id, text, clientMessageId, event => {
        if (this.alive(operation) && !operation.cancelling) this.onEvent(key, clientMessageId, event)
      }, operation.controller.signal)
      if (!this.alive(operation) || operation.cancelling) return
      this.update(key, { phase: 'recovering', pendingId: undefined })
    } catch (error) {
      if (!this.alive(operation) || operation.cancelling) return
      if (!attempted) this.update(key, { phase: 'idle', draft: text, error: chatError(error) })
      else this.update(key, { phase: 'recovering', error: null })
      const unconfirmed = this.unconfirmedSends.get(this.key(key))
      if (unconfirmed?.clientMessageId === clientMessageId) unconfirmed.error = error
    } finally {
      if (this.operations.get(this.key(key)) === operation) this.operations.delete(this.key(key))
      this.release(operation)
      if (this.alive(operation) && attempted && !operation.cancelling) {
        await this.recover(this.key(key))
        if (this.alive(operation)) void this.loadList()
      }
      else if (this.alive(operation) && this.thread(key)?.phase === 'pending') this.scheduleRecovery(this.key(key), 0)
      if (this.alive(operation) && !operation.cancelling) await this.refreshAccess()
    }
  }
  private onEvent(key: string, clientId: string, event: ChatEvent) {
    const thread = this.thread(key)
    if ((event.type === 'message.started' || event.type === 'message.completed') && this.unconfirmedSends.get(this.key(key))?.clientMessageId === clientId) this.unconfirmedSends.delete(this.key(key))
    if (event.type === 'info.requested') {
      this.update(key, { informationRequests: [...thread.informationRequests.filter(item => item.requestId !== event.data.requestId), event.data] }); return
    }
    this.update(key, { messages: thread.messages.map(message => {
      if (message.role !== 'ai' || message.clientMessageId !== clientId) return message
      if (event.type === 'message.started') return { ...message, id: event.data.messageId }
      if (event.type === 'message.progress') return { ...message, status: 'GENERATING' }
      if (event.type === 'delta') return { ...message, text: message.text + event.data.text }
      if (event.type === 'evidence') return { ...message, evidence: [...message.evidence ?? [], ...chatEvidence([event.data])] }
      if (event.type === 'references') return { ...message, references: chatReferences(event.data.items) }
      if (event.type === 'message.completed') return { ...message, id: event.data.messageId, status: 'COMPLETED' }
      return message
    }) })
  }
  private scheduleRecovery(key: string, attempt: number) {
    clearTimeout(this.timers.get(key))
    if (attempt >= (this.options.maxPolls ?? 30)) {
      this.update(key, { error: '답변을 기다리고 있습니다. 잠시 후 상태를 다시 확인해 주세요.' }); return
    }
    this.timers.set(key, setTimeout(() => { this.timers.delete(key); void this.recover(key, attempt + 1) }, this.options.pollMs ?? 3000))
  }
  async recover(key = this.state.currentKey, attempt = 0) {
    key = this.key(key)
    const thread = this.thread(key)
    if (!thread?.id || this.operations.has(key) || this.reads.has(key) || this.responses.has(key)) return
    clearTimeout(this.timers.get(key)); this.timers.delete(key)
    const operation = this.request()
    this.reads.set(key, operation)
    this.update(key, { phase: 'recovering', error: null })
    try {
      const history = await this.gateway.history(thread.id, undefined, operation.controller.signal)
      if (!this.alive(operation)) return
      this.applyHistory(key, history)
      const current = this.thread(key)
      const pending = [...current.messages].reverse().find(pendingMessage)
      if (pending) { this.update(key, { phase: 'pending' }); this.scheduleRecovery(key, attempt) }
      else {
        this.update(key, { phase: 'idle', pendingId: undefined })
        if (attempt > 0) void this.refreshAccess()
      }
    } catch (error) {
      if (this.alive(operation)) {
        const unavailable = this.forgetUnavailable(key, error)
        this.update(key, { phase: !unavailable && this.thread(key).messages.some(pendingMessage) ? 'pending' : 'idle', error: chatError(error) })
      }
    } finally { if (this.reads.get(key) === operation) this.reads.delete(key); this.release(operation) }
  }
  async cancel() {
    const key = this.state.currentKey, thread = this.thread(key)
    if (!thread?.id || !thread.pendingId || thread.phase === 'cancelling') return
    const stream = this.operations.get(key), operation = this.request()
    const read = this.reads.get(key)
    if (read) { read.controller.abort(); this.reads.delete(key) }
    clearTimeout(this.timers.get(key)); this.timers.delete(key)
    if (stream) stream.cancelling = true
    this.update(key, { phase: 'cancelling', error: null, loading: false, loadingMore: false })
    let error: unknown
    try { await this.gateway.cancel(thread.id, thread.pendingId, operation.controller.signal) } catch (caught) { error = caught }
    finally {
      stream?.controller.abort()
      if (this.operations.get(key) === stream) this.operations.delete(key)
      if (this.alive(operation)) {
        await this.recover(key)
        if (this.alive(operation)) {
          if (error) this.update(key, { error: '중지 여부를 확인해 주세요. 대화 상태를 다시 확인할 수 있습니다.' })
          await this.refreshAccess()
        }
      }
      this.release(operation)
    }
  }
  dispose() {
    this.epoch++
    this.controllers.forEach(controller => controller.abort()); this.controllers.clear()
    this.timers.forEach(timer => clearTimeout(timer)); this.timers.clear(); this.operations.clear(); this.reads.clear(); this.suggestionReads.clear(); this.responses.clear()
    this.emit({ listLoading: false, threads: Object.fromEntries(Object.entries(this.state.threads).map(([key, thread]) => [key, { ...thread, loading: false, loadingMore: false, phase: thread.pendingId ? 'pending' : 'idle' }])) })
  }
}
