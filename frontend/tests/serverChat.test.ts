import assert from 'node:assert/strict'
import test from 'node:test'
import type { ChatAccess, ChatConversation, ChatGateway, ChatHistory, ChatMessage, InformationResponseResult } from '../src/features/chat/api/chatApi'
import { ServerChat } from '../src/features/chat/model/serverChat'
import { chatAccessNotice, chatError, chatEvidence, chatReferences, historyMessages, mergeHistory, trialAllowance } from '../src/features/chat/lib/chatPresentation'
import { ApiError } from '../src/shared/api/httpClient'
import { ChatStreamError } from '../src/features/chat/lib/chatStream'

const id = 'cbbab202-b234-4531-aef1-bfbfffc755ca'
const noticeId = '1b075889-a9e1-4d1b-adee-05cf683b0d8a'
const metadata: ChatConversation = { conversationId: id, type: 'GENERAL', noticeId: null, title: '테스트 대화', startedAt: '2026-11-10T00:00:00Z', lastMessageAt: null }
const pair = (clientId: string, status = 'SUCCEEDED', content = '서버 답변'): ChatMessage[] => [
  { messageId: `user-${clientId}`, clientMessageId: clientId, role: 'USER', content: '질문', status: 'COMPLETED' },
  { messageId: `ai-${clientId}`, clientMessageId: null, role: 'ASSISTANT', content, status },
]
const deferred = <T>() => {
  let resolve!: (value: T) => void
  const promise = new Promise<T>(done => { resolve = done })
  return { promise, resolve }
}
const until = async (condition: () => boolean) => {
  for (let i = 0; i < 30 && !condition(); i++) await new Promise(resolve => setTimeout(resolve, 1))
  assert.ok(condition(), 'expected asynchronous state')
}
const memberAccess: ChatAccess = { available: true, dataBasis: 'COMPANY_SHARED', blockedReason: 'NONE' }
const publicAccess: ChatAccess = { available: true, dataBasis: 'PUBLIC_ONLY', blockedReason: 'NONE', remainingAttempts: 5, attemptLimit: 5, remainingTokens: 20_000 }
const setup = async (options: ConstructorParameters<typeof ServerChat>[2] = {}) => {
  const state = { messages: [] as ChatMessage[], historyCalls: 0, createCalls: 0, streamCalls: 0, cancelCalls: [] as string[], contexts: [] as (string | undefined)[] }
  const gateway: ChatGateway = {
    suggestions: async () => ['핵심 과업을 알려줘', '준비할 서류는?'],
    respond: async (_id, requestId) => ({ requestId, status: 'ANSWERED', profileApplied: true }),
    documentStatus: async (_id, _request, documentId) => ({ documentId, uploadStatus: 'UPLOADED', processingStatus: 'PROCESSING', parsingStatus: 'NOT_SEPARATELY_RECORDED', extractionStatus: 'PENDING', confirmationStatus: 'PENDING', profileApplicationStatus: 'NOT_APPLIED' }),
    access: async () => memberAccess,
    create: async (_company, context) => { state.createCalls++; state.contexts.push(context.noticeId); return { ...metadata, noticeId: context.noticeId ?? null, type: context.noticeId ? 'NOTICE' : 'GENERAL' } },
    history: async () => { state.historyCalls++; return { ...metadata, messages: [...state.messages], hasMoreMessages: false, nextMessageCursor: null } },
    list: async () => ({ items: [metadata], nextCursor: null, hasNext: false }),
    stream: async (_id, _content, clientId, event) => {
      state.streamCalls++; state.messages = [...state.messages, ...pair(clientId)]
      event({ type: 'message.started', data: { messageId: `ai-${clientId}` } })
      event({ type: 'delta', data: { text: '서버 답변' } })
      event({ type: 'message.completed', data: { messageId: `ai-${clientId}` } })
    },
    cancel: async (_id, clientId) => { state.cancelCalls.push(clientId) },
  }
  const chat = new ServerChat(gateway, 'company', { pollMs: 60_000, ...options })
  await chat.refreshAccess()
  const current = () => chat.getSnapshot().threads[chat.getSnapshot().currentKey]
  return { chat, gateway, state, current }
}

test('public trial uses the server allowance and refreshes the selected room after sending', async t => {
  const { chat, gateway, state } = await setup()
  t.after(() => chat.dispose())
  const roomIds: (string | undefined)[] = []
  gateway.access = async (_company, room) => {
    roomIds.push(room)
    return room ? { ...publicAccess, remainingAttempts: 4, remainingTokens: 17_400 } : publicAccess
  }
  await chat.refreshAccess()
  assert.equal(trialAllowance(chat.getSnapshot().access!), '공개 데이터 체험 · 5회 중 5회 남음')
  await chat.send('공개 공고를 찾아주세요')
  assert.equal(state.streamCalls, 1)
  assert.deepEqual(roomIds, [undefined, id])
  assert.equal(trialAllowance(chat.getSnapshot().access!), '공개 데이터 체험 · 5회 중 4회 남음')
  assert.equal(trialAllowance({ ...publicAccess, attemptLimit: null, remainingAttempts: 0 }), '공개 데이터 체험 · 0회 남음')
  assert.equal(trialAllowance({ ...publicAccess, remainingAttempts: null }), '공개 데이터 체험')
  assert.equal(trialAllowance(memberAccess), null)
})

test('a new room keeps a draft written during its access check and sends only after approval', async t => {
  const { chat, gateway, state, current } = await setup()
  t.after(() => chat.dispose())
  const pending = deferred<ChatAccess>()
  gateway.access = () => pending.promise
  chat.newConversation()
  const check = chat.refreshAccess()
  chat.setDraft('작성 중인 질문')
  await chat.send(current().draft)
  assert.equal(state.createCalls, 0)
  pending.resolve(publicAccess)
  await check
  assert.equal(current().draft, '작성 중인 질문')
  assert.equal(state.streamCalls, 0)
  await chat.send(current().draft)
  assert.equal(state.streamCalls, 1)
})

for (const [blockedReason, message] of [
  ['CHAT_TRIAL_EXHAUSTED', /체험 한도/], ['CHAT_TRIAL_BUSY', /다른 체험 답변/], ['CHAT_TRIAL_USAGE_UNCERTAIN', /운영자/],
] as const) {
  test(`429 ${blockedReason} restores the unsent question, keeps history readable and blocks another send`, async t => {
    const { chat, gateway, state, current } = await setup()
    t.after(() => chat.dispose())
    const blocked = { ...publicAccess, available: false, blockedReason }
    gateway.access = async () => state.streamCalls ? blocked : publicAccess
    state.messages = pair('previous')
    gateway.stream = async () => { state.streamCalls++; throw new ApiError(429, blockedReason, '') }
    await chat.refreshAccess()
    await chat.send('새 질문')
    assert.match(current().error!, message)
    assert.equal(current().draft, '새 질문')
    assert.equal(current().messages.length, 2)
    assert.match(chatAccessNotice(chat.getSnapshot().access!)!, message)
    assert.match(chatError(new ChatStreamError(blockedReason)), message)
    await chat.loadList()
    await chat.load()
    await chat.send('다시 보낼 질문')
    assert.equal(state.streamCalls, 1)
    assert.equal(chat.getSnapshot().list.length, 1)
    assert.equal(current().messages.length, 2)
  })
}

test('ordinary 429 leaves an available member chat open for an explicit next question', async t => {
  const { chat, gateway, state, current } = await setup()
  t.after(() => chat.dispose())
  const stream = gateway.stream
  gateway.stream = async () => { state.streamCalls++; throw new ApiError(429, 'TOO_MANY_REQUESTS', '') }
  await chat.send('첫 질문')
  assert.match(current().error!, /잠시 후/)
  assert.doesNotMatch(current().error!, /체험/)
  assert.equal(chatAccessNotice(chat.getSnapshot().access!), null)
  gateway.stream = stream
  await chat.send('다음 질문')
  assert.equal(state.streamCalls, 2)
})

test('a late access response cannot unlock another room and an access failure preserves its draft', async t => {
  const { chat, gateway, state, current } = await setup()
  t.after(() => chat.dispose())
  const old = deferred<ChatAccess>()
  gateway.access = async (_company, room) => room ? { ...publicAccess, available: false, blockedReason: 'CHAT_UNAVAILABLE' } : old.promise
  const first = chat.refreshAccess()
  chat.open(id)
  await chat.refreshAccess()
  old.resolve(memberAccess)
  await first
  assert.equal(chat.getSnapshot().access?.dataBasis, 'PUBLIC_ONLY')
  assert.match(chatAccessNotice(chat.getSnapshot().access!)!, /대화 서버 연결/)
  chat.newConversation()
  chat.setDraft('초안')
  gateway.access = async () => { throw new ApiError(403, 'COMPANY_ACCESS_DENIED', '') }
  await chat.refreshAccess()
  await chat.send('초안')
  assert.equal(chat.getSnapshot().access, null)
  assert.match(chat.getSnapshot().accessError!, /권한/)
  assert.equal(current().draft, '초안')
  assert.equal(state.streamCalls, 0)
})

test('first send creates once, carries UUID, and history without assistant clientMessageId replaces optimistic rows', async t => {
  const { chat, gateway, state, current } = await setup()
  t.after(() => chat.dispose())
  const create = deferred<ChatConversation>()
  gateway.create = async () => { state.createCalls++; return create.promise }
  const send = chat.send('질문')
  await chat.send('중복 질문')
  assert.equal(state.createCalls, 1)
  create.resolve(metadata)
  await send
  assert.equal(state.streamCalls, 1)
  assert.equal(current().id, id)
  assert.equal(current().phase, 'idle')
  assert.equal(current().messages.length, 2)
  assert.equal(current().messages[1].text, '서버 답변')
  assert.match(current().messages[0].clientMessageId!, /^[0-9a-f-]{36}$/)
  assert.equal(current().messages[0].clientMessageId, current().messages[1].clientMessageId)
})
test('NOTICE reuse restores old history before sending, and never sends over a server-pending response', async t => {
  const { chat, state, current } = await setup()
  t.after(() => chat.dispose())
  state.messages = pair('existing', 'RESERVED', '')
  chat.setContext({ noticeId, title: '공고' })
  await chat.refreshAccess()
  await chat.send('새 질문')
  assert.deepEqual(state.contexts, [noticeId])
  assert.equal(state.historyCalls, 1)
  assert.equal(state.streamCalls, 0)
  assert.equal(current().phase, 'pending')
  assert.equal(current().draft, '새 질문')
  assert.equal(current().pendingId, 'existing')
})
test('typing the next draft while creation is in flight is preserved when the server ID arrives', async t => {
  const { chat, gateway, current } = await setup()
  t.after(() => chat.dispose())
  const created = deferred<ChatConversation>()
  gateway.create = async () => created.promise
  const send = chat.send('첫 질문')
  chat.setDraft('다음 질문 초안')
  created.resolve(metadata)
  await send
  assert.equal(current().draft, '다음 질문 초안')
})
test('a completed SSE reply stays completed if the optional history refresh fails', async t => {
  const { chat, gateway, current } = await setup()
  t.after(() => chat.dispose())
  let reads = 0
  gateway.history = async () => {
    if (reads++) throw new ApiError(0, 'NETWORK_ERROR', 'offline')
    return { ...metadata, messages: [], hasMoreMessages: false, nextMessageCursor: null }
  }
  await chat.send('질문')
  assert.equal(current().phase, 'idle')
  assert.equal(current().messages[1].status, 'COMPLETED')
  assert.equal(current().messages[1].text, '서버 답변')
})
test('unmount/disposal aborts transport without calling the server cancellation endpoint', async t => {
  const { chat, gateway, state } = await setup()
  t.after(() => chat.dispose())
  let streaming = false
  gateway.stream = async (_id, _text, _clientId, _event, signal) => {
    streaming = true
    await new Promise<void>((_resolve, reject) => signal.addEventListener('abort', () => reject(signal.reason), { once: true }))
  }
  const send = chat.send('질문')
  await until(() => streaming)
  chat.dispose()
  await send
  assert.equal(state.cancelCalls.length, 0)
  assert.equal(state.historyCalls, 1)
})
test('transport EOF/error recovers the saved response without reposting and removes revoked streamed evidence', async t => {
  const { chat, gateway, state, current } = await setup()
  t.after(() => chat.dispose())
  gateway.stream = async (_id, _content, clientId, event) => {
    state.streamCalls++
    event({ type: 'delta', data: { text: '일시적으로 받은 원문' } })
    event({ type: 'evidence', data: { title: '회수된 근거', quote: '회수된 인용문' } })
    state.messages = pair(clientId, 'SUCCEEDED', '근거 열람 권한이 변경되었습니다.')
    throw new ChatStreamError()
  }
  await chat.send('질문')
  assert.equal(state.streamCalls, 1)
  assert.equal(current().phase, 'idle')
  assert.equal(current().messages.length, 2)
  assert.equal(current().messages[1].text, '근거 열람 권한이 변경되었습니다.')
  assert.deepEqual(current().messages[1].evidence, [])
})
test('RESERVED history is polled through GET only until the answer becomes terminal', async t => {
  const { chat, gateway, state, current } = await setup({ pollMs: 2, maxPolls: 4 })
  t.after(() => chat.dispose())
  gateway.stream = async (_id, _content, clientId) => { state.streamCalls++; state.messages = pair(clientId, 'RESERVED', ''); throw new ChatStreamError() }
  await chat.send('질문')
  assert.equal(current().phase, 'pending')
  state.messages[1] = { ...state.messages[1], status: 'SUCCEEDED', content: '늦게 저장된 답변' }
  await until(() => current().phase === 'idle')
  assert.equal(state.streamCalls, 1)
  assert.equal(current().messages.length, 2)
  assert.equal(current().messages[1].text, '늦게 저장된 답변')
})
test('HTTP rejection queries history first, retains the unsent draft and does not leave a fake pending answer', async t => {
  const { chat, gateway, state, current } = await setup()
  t.after(() => chat.dispose())
  gateway.stream = async () => { state.streamCalls++; throw new ApiError(422, 'INVALID_REQUEST', 'private details') }
  await chat.send('질문')
  assert.equal(state.historyCalls, 2)
  assert.equal(state.streamCalls, 1)
  assert.equal(current().phase, 'idle')
  assert.equal(current().draft, '질문')
  assert.equal(current().messages.length, 0)
  assert.equal(current().error, '질문 내용을 확인해 주세요.')
})
for (const [name, error] of [
  ['network failure', new ApiError(0, 'NETWORK_ERROR', 'offline')],
  ['HTTP 502', new ApiError(502, 'BAD_GATEWAY', 'upstream unavailable')],
  ['HTTP 503', new ApiError(503, 'SERVICE_UNAVAILABLE', 'service unavailable')],
  ['SSE disconnect before started', new ChatStreamError()],
] as const) {
  test(`${name} restores an unaccepted question and permits the next send without reloading`, async t => {
    const { chat, gateway, state, current } = await setup()
    t.after(() => chat.dispose())
    state.messages = pair('earlier')
    const successfulStream = gateway.stream
    gateway.stream = async () => { state.streamCalls++; throw error }
    await chat.send('전송하지 못한 질문')
    assert.equal(state.historyCalls, 2)
    assert.equal(state.streamCalls, 1, 'failed questions are never automatically reposted')
    assert.equal(current().phase, 'idle')
    assert.equal(current().pendingId, undefined)
    assert.equal(current().draft, '전송하지 못한 질문')
    assert.deepEqual(current().messages.map(message => message.clientMessageId), ['earlier', 'earlier'])
    assert.ok(current().error)
    gateway.stream = successfulStream
    await chat.send('다음 질문')
    assert.equal(state.streamCalls, 2)
    assert.equal(current().phase, 'idle')
    assert.equal(current().messages.length, 4)
    assert.equal(current().messages[3].text, '서버 답변')
  })
}
for (const action of ['recover', 'load'] as const) {
  test(`unaccepted send survives a failed history read and is restored by a later ${action}`, async t => {
    const { chat, gateway, state, current } = await setup()
    t.after(() => chat.dispose())
    const history = gateway.history
    let reads = 0
    gateway.history = async (...args) => {
      if (++reads === 2) throw new ApiError(0, 'NETWORK_ERROR', 'history offline')
      return history(...args)
    }
    gateway.stream = async () => { state.streamCalls++; throw new ApiError(502, 'BAD_GATEWAY', 'unavailable') }
    await chat.send('복원할 질문')
    assert.equal(current().phase, 'pending', 'failed reads cannot establish that the question was not accepted')
    assert.equal(current().messages.length, 2)
    await chat[action]()
    assert.equal(current().phase, 'idle')
    assert.equal(current().pendingId, undefined)
    assert.equal(current().draft, '복원할 질문')
    assert.equal(current().messages.length, 0)
    assert.equal(state.streamCalls, 1)
  })
}
test('restoring an unaccepted send preserves a newer draft typed during the request', async t => {
  const { chat, gateway, state, current } = await setup()
  t.after(() => chat.dispose())
  const failed = deferred<void>()
  gateway.stream = async () => { state.streamCalls++; await failed.promise; throw new ApiError(0, 'NETWORK_ERROR', 'offline') }
  const send = chat.send('원래 질문')
  await until(() => state.streamCalls === 1)
  chat.setDraft('새로 작성 중인 질문')
  failed.resolve(); await send
  assert.equal(current().phase, 'idle')
  assert.equal(current().messages.length, 0)
  assert.equal(current().draft, '새로 작성 중인 질문')
})
test('started acknowledgement preserves an accepted question even if the newest history temporarily omits it', async t => {
  const { chat, gateway, state, current } = await setup()
  t.after(() => chat.dispose())
  let sentId = ''
  gateway.stream = async (_id, _content, clientId, event) => {
    state.streamCalls++; sentId = clientId
    event({ type: 'message.started', data: { messageId: `ai-${clientId}` } })
    throw new ChatStreamError()
  }
  await chat.send('접수된 질문')
  assert.equal(current().phase, 'pending')
  assert.equal(current().messages.length, 2)
  assert.equal(current().draft, '')
  state.messages = pair(sentId)
  await chat.recover()
  assert.equal(current().phase, 'idle')
  assert.equal(current().messages.length, 2)
  assert.equal(current().messages[1].text, '서버 답변')
  assert.equal(state.streamCalls, 1)
})
test('cancelling a question that never reached the server restores the draft without returning to pending', async t => {
  const { chat, gateway, state, current } = await setup()
  t.after(() => chat.dispose())
  let sentId = ''
  gateway.stream = async (_id, _content, clientId, _event, signal) => {
    state.streamCalls++; sentId = clientId
    await new Promise<void>((_resolve, reject) => signal.addEventListener('abort', () => reject(signal.reason), { once: true }))
  }
  gateway.cancel = async (_id, clientId) => { state.cancelCalls.push(clientId); throw new ApiError(404, 'NOT_FOUND', 'not accepted') }
  const send = chat.send('취소한 질문')
  await until(() => !!sentId)
  await chat.cancel(); await send
  assert.deepEqual(state.cancelCalls, [sentId])
  assert.equal(current().phase, 'idle')
  assert.equal(current().pendingId, undefined)
  assert.equal(current().messages.length, 0)
  assert.equal(current().draft, '취소한 질문')
  assert.equal(state.streamCalls, 1)
})
test('explicit cancellation calls the cancel endpoint with the original UUID before aborting the stream', async t => {
  const { chat, gateway, state, current } = await setup()
  t.after(() => chat.dispose())
  let sentId = '', signal: AbortSignal | undefined
  gateway.stream = async (_id, _content, clientId, event, abortSignal) => {
    sentId = clientId; signal = abortSignal; state.messages = pair(clientId, 'RESERVED', '')
    event({ type: 'message.started', data: { messageId: `ai-${clientId}` } })
    await new Promise<void>((_resolve, reject) => abortSignal.addEventListener('abort', () => reject(abortSignal.reason), { once: true }))
  }
  gateway.cancel = async (_id, clientId) => {
    assert.equal(signal?.aborted, false)
    state.cancelCalls.push(clientId)
    state.messages[1] = { ...state.messages[1], status: 'CANCELLED', content: '' }
  }
  const send = chat.send('질문')
  await until(() => !!sentId)
  await chat.cancel(); await send
  assert.deepEqual(state.cancelCalls, [sentId])
  assert.equal(signal?.aborted, true)
  assert.equal(current().phase, 'idle')
  assert.equal(current().messages[1].status, 'CANCELLED')
})
test('switching/new chat keeps an in-flight answer isolated and does not replace the new general context', async t => {
  let pointers: Record<string, string> = {}
  const { chat, gateway, state, current } = await setup({ remember: value => { pointers = value } })
  t.after(() => chat.dispose())
  const finish = deferred<void>()
  gateway.stream = async (_id, _text, clientId, event) => {
    state.streamCalls++; await finish.promise
    state.messages = pair(clientId)
    event({ type: 'message.completed', data: { messageId: `ai-${clientId}` } })
  }
  const send = chat.send('첫 대화')
  await until(() => state.streamCalls === 1)
  chat.newConversation()
  const newKey = current().key
  finish.resolve(); await send
  assert.equal(current().key, newKey)
  assert.equal(current().messages.length, 0)
  assert.equal(pointers.general, undefined)
  chat.setContext({})
  assert.equal(current().key, newKey)
  chat.open(id)
  await until(() => !current().loading)
  assert.equal(current().messages[1].text, '서버 답변')
})
test('reload restores the server conversation using pointers only and past messages paginate without duplicates', async t => {
  const { chat, gateway, current } = await setup({ pointers: { general: id } })
  t.after(() => chat.dispose())
  const page: ChatHistory = { ...metadata, messages: pair('recent'), hasMoreMessages: true, nextMessageCursor: 3 }
  gateway.history = async (_id, cursor) => cursor === 3 ? { ...page, messages: pair('older'), hasMoreMessages: false, nextMessageCursor: null } : page
  assert.equal(current().messages.length, 0)
  await chat.load()
  assert.equal(current().hasMore, true)
  await chat.load(id, true)
  assert.equal(current().messages.length, 4)
  assert.equal(current().messages[0].clientMessageId, 'older')
  assert.equal(current().hasMore, false)
  await chat.recover()
  assert.equal(current().hasMore, false)
  assert.equal(current().messages.length, 4)
})
test('a revoked conversation clears content and pending IDs, and stale reads cannot restore it after disposal', async t => {
  const { chat, gateway, state, current } = await setup({ pointers: { general: id } })
  t.after(() => chat.dispose())
  state.messages = pair('old')
  await chat.load()
  gateway.history = async () => { throw new ApiError(404, 'NOT_FOUND', 'hidden') }
  await chat.recover()
  assert.equal(current().messages.length, 0)
  assert.equal(current().pendingId, undefined)
  const late = deferred<ChatHistory>()
  gateway.history = async () => late.promise
  const load = chat.load()
  chat.dispose()
  late.resolve({ ...metadata, messages: pair('stale'), hasMoreMessages: false, nextMessageCursor: null })
  await load
  assert.equal(current().messages.length, 0)
  assert.equal(state.cancelCalls.length, 0)
})
test('history recovery is single-flight and does not let late recovery overwrite an explicit cancellation', async t => {
  const { chat, gateway, state, current } = await setup({ pointers: { general: id } })
  t.after(() => chat.dispose())
  state.messages = pair('pending', 'RESERVED', '')
  await chat.load()
  const late = deferred<ChatHistory>()
  let reads = 0
  gateway.history = async () => { reads++; return reads === 1 ? late.promise : { ...metadata, messages: pair('pending', 'CANCELLED', ''), hasMoreMessages: false, nextMessageCursor: null } }
  const recovery = chat.recover()
  await chat.recover()
  assert.equal(reads, 1)
  await chat.cancel()
  late.resolve({ ...metadata, messages: pair('pending', 'RESERVED', ''), hasMoreMessages: false, nextMessageCursor: null })
  await recovery
  assert.equal(current().phase, 'idle')
  assert.equal(current().messages[1].status, 'CANCELLED')
})
test('list cursors are forwarded unchanged and replayed pagination cannot loop', async t => {
  const { chat, gateway } = await setup()
  t.after(() => chat.dispose())
  const cursors: (string | undefined)[] = []
  gateway.list = async (_company, cursor) => { cursors.push(cursor); return { items: [metadata], hasNext: true, nextCursor: 'opaque==/+' } }
  await chat.loadList(); await chat.loadList(true); await chat.loadList(true)
  assert.deepEqual(cursors, [undefined, 'opaque==/+'])
  assert.equal(chat.getSnapshot().list.length, 1)
  assert.equal(chat.getSnapshot().listHasMore, false)
})
test('references allow only contracted internal destinations; history removes stale evidence and deduplicates by question', () => {
  assert.deepEqual(chatReferences([{ type: 'SCREEN', route: 'COMPANY_PROFILE' }, { type: 'SCREEN', route: 'javascript:alert(1)' }, { type: 'NOTICE', id: noticeId, label: '안전한 링크' }, { type: 'NOTICE', id: '../../admin' }, { type: 'URL', id: 'https://external.example' }]), [{ kind: 'screen', to: '/company', label: '회사 정보' }, { kind: 'notice', to: `/notices/${noticeId}`, label: '안전한 링크' }])
  const incoming = historyMessages(pair('question'))
  const merged = mergeHistory([{ id: 'temporary', role: 'ai', clientMessageId: 'question', text: '부분', evidence: [{ document: '이전 근거' }] }], incoming)
  assert.equal(merged.length, 2)
  assert.deepEqual(merged[1].evidence, [])
})

const infoRequest = { requestId: 'request-size', field: 'companySize', reason: '기업 규모 확인 필요', status: 'OPEN', allowedResponses: ['DIRECT_INPUT', 'DOCUMENT', 'NOT_AVAILABLE', 'LATER'], scope: { target: 'COMPANY', field: 'companySize' } }
const withInformation = async (options: ConstructorParameters<typeof ServerChat>[2] = {}) => {
  const result = await setup(options)
  const history = result.gateway.history
  result.gateway.history = async (...args) => ({ ...await history(...args), informationRequests: [infoRequest] })
  result.chat.open(id)
  await until(() => result.current().loaded)
  await result.chat.refreshAccess()
  return result
}

test('suggestions prepare a reusable notice conversation without posting a question or losing the draft', async t => {
  const { chat, gateway, current, state } = await setup()
  t.after(() => chat.dispose())
  chat.setContext({ noticeId }); await chat.refreshAccess(); chat.setDraft('작성 중')
  gateway.history = async () => ({ ...metadata, noticeId, messages: pair('older'), hasMoreMessages: false, nextMessageCursor: null })
  await chat.loadSuggestions(current().key, true)
  assert.equal(state.createCalls, 1); assert.equal(state.streamCalls, 0)
  assert.equal(current().draft, '작성 중'); assert.equal(current().messages.length, 2)
  assert.deepEqual(current().suggestions, ['핵심 과업을 알려줘', '준비할 서류는?'])
  assert.equal(current().phase, 'idle')
  await chat.loadSuggestions(); assert.equal(state.createCalls, 1)
})

test('suggestion failure does not send a question or lock a newly created conversation', async t => {
  const { chat, gateway, current, state } = await setup()
  t.after(() => chat.dispose())
  gateway.suggestions = async () => { throw new ApiError(503, 'CHAT_UNAVAILABLE', '') }
  chat.setDraft('유지할 질문'); await chat.loadSuggestions(current().key, true)
  assert.equal(current().phase, 'idle'); assert.equal(current().suggestionsLoading, false)
  assert.match(current().suggestionsError!, /추천 질문/); assert.equal(current().draft, '유지할 질문')
  assert.equal(state.streamCalls, 0)
})

test('failed first history after suggestion-triggered creation can be retried in the same room', async t => {
  const { chat, gateway, current, state } = await setup()
  t.after(() => chat.dispose())
  chat.setDraft('작성 중인 질문')
  state.messages = pair('existing')
  const history = gateway.history
  const readIds: string[] = []
  gateway.history = async (...args) => {
    readIds.push(args[0])
    if (readIds.length === 1) throw new ApiError(503, 'UNAVAILABLE', '')
    return history(...args)
  }
  await chat.loadSuggestions(current().key, true)
  assert.equal(current().id, id)
  assert.ok(current().error, 'the thread must expose its history retry action')
  assert.equal(current().loaded, false)
  assert.equal(current().phase, 'idle')
  assert.equal(current().suggestionsError, null)

  await chat.load(current().key)
  assert.deepEqual(readIds, [id, id])
  assert.equal(current().loaded, true)
  assert.equal(current().error, null)
  assert.equal(current().messages.length, 2)
  assert.equal(current().draft, '작성 중인 질문')
  await chat.loadSuggestions()
  assert.ok(current().suggestions.length > 0)
  assert.equal(state.streamCalls, 0)
  await chat.send(current().draft)
  assert.equal(state.streamCalls, 1)
  assert.equal(state.createCalls, 1)
})

test('information writes serialize and preserve the exact confirmed value and server result', async t => {
  const { chat, gateway, current } = await withInformation()
  t.after(() => chat.dispose())
  const pending = deferred<InformationResponseResult>(), calls: unknown[] = []
  gateway.respond = async (...args) => { calls.push(args.slice(0, 3)); return pending.promise }
  const body = { responseType: 'DIRECT_INPUT', value: 'SMALL', confirmed: true } as const
  const save = chat.respondInformation(id, infoRequest.requestId, body)
  await chat.respondInformation(id, infoRequest.requestId, body)
  assert.equal(calls.length, 1); assert.deepEqual(calls[0], [id, infoRequest.requestId, body])
  pending.resolve({ requestId: infoRequest.requestId, status: 'ANSWERED', profileApplied: true, applicationStatus: 'APPLIED' }); await save
  assert.equal(current().informationRequests[0].status, 'ANSWERED')
  assert.equal(current().informationResponses[infoRequest.requestId].loading, false)
  await chat.respondInformation(id, infoRequest.requestId, body); assert.equal(calls.length, 1)
})

test('document linking remains open and retains the linked ID without claiming profile application', async t => {
  const { chat, gateway, current } = await withInformation()
  t.after(() => chat.dispose())
  gateway.respond = async () => ({ requestId: infoRequest.requestId, status: 'OPEN', applicationStatus: 'PENDING', profileApplied: false, nextAction: 'DOCUMENT_PROCESSING_AND_CONFIRMATION' })
  await chat.respondInformation(id, infoRequest.requestId, { responseType: 'DOCUMENT', documentId: 'doc-2' })
  assert.equal(current().informationRequests[0].status, 'OPEN')
  assert.equal(current().informationResponses[infoRequest.requestId].documentId, 'doc-2')
  assert.equal(current().informationResponses[infoRequest.requestId].result?.profileApplied, false)
})

test('a missing selected document refreshes history and allows another document without losing the thread', async t => {
  let pointers: Record<string, string> = {}
  const { chat, gateway, current, state } = await withInformation({ remember: next => { pointers = next } })
  t.after(() => chat.dispose())
  state.messages = pair('kept')
  await chat.load()
  const messages = current().messages
  const historyCalls = state.historyCalls
  chat.setDraft('다음 질문')
  const submitted: string[] = []
  gateway.respond = async (_room, requestId, body) => {
    assert.equal(body.responseType, 'DOCUMENT')
    submitted.push(body.documentId)
    if (body.documentId === 'removed') throw new ApiError(404, 'RESOURCE_NOT_FOUND', '')
    return { requestId, status: 'OPEN', nextAction: 'DOCUMENT_PROCESSING_AND_CONFIRMATION' }
  }
  const result = await chat.respondInformation(id, infoRequest.requestId, { responseType: 'DOCUMENT', documentId: 'removed' })
  assert.deepEqual(current().messages, messages)
  assert.equal(current().informationRequests[0].status, 'OPEN')
  assert.equal(current().draft, '다음 질문')
  assert.equal(current().error, null)
  assert.equal(pointers.general, id)
  assert.equal(state.historyCalls, historyCalls + 1)
  assert.deepEqual(submitted, ['removed'])
  assert.equal(result, 'document-unavailable')
  assert.match(current().informationResponses[infoRequest.requestId].error!, /다른 자료/)

  await chat.respondInformation(id, infoRequest.requestId, { responseType: 'DOCUMENT', documentId: 'replacement' })
  assert.deepEqual(submitted, ['removed', 'replacement'])
  assert.equal(current().informationResponses[infoRequest.requestId].documentId, 'replacement')
  assert.equal(current().informationResponses[infoRequest.requestId].error, null)
})

test('a response 404 only clears the conversation when its history also denies access', async t => {
  let pointers: Record<string, string> = {}
  const { chat, gateway, current, state } = await withInformation({ remember: next => { pointers = next } })
  t.after(() => chat.dispose())
  state.messages = pair('private')
  await chat.load()
  const readIds: string[] = []
  gateway.respond = async () => { throw new ApiError(404, 'RESOURCE_NOT_FOUND', '') }
  gateway.history = async roomId => {
    readIds.push(roomId)
    throw new ApiError(404, 'RESOURCE_NOT_FOUND', '')
  }
  await chat.respondInformation(id, infoRequest.requestId, { responseType: 'DOCUMENT', documentId: 'private-file' })
  assert.deepEqual(readIds, [id])
  assert.deepEqual(current().messages, [])
  assert.deepEqual(current().informationRequests, [])
  assert.deepEqual(current().informationResponses, {})
  assert.equal(current().loaded, false)
  assert.equal(pointers.general, undefined)
  assert.match(current().error!, /대화/)
})

test('trial access cannot respond and server allowedResponses limits selectable mutations', async t => {
  const { chat, gateway, current } = await withInformation()
  t.after(() => chat.dispose())
  let posts = 0; gateway.respond = async () => { posts++; return { requestId: infoRequest.requestId, status: 'DEFERRED' } }
  gateway.access = async () => publicAccess; await chat.refreshAccess()
  await chat.respondInformation(id, infoRequest.requestId, { responseType: 'LATER' }); assert.equal(posts, 0)
  gateway.access = async () => memberAccess; await chat.refreshAccess()
  gateway.history = async () => ({ ...metadata, messages: [], informationRequests: [{ ...infoRequest, allowedResponses: ['LATER'] }], hasMoreMessages: false, nextMessageCursor: null })
  await chat.load()
  await chat.respondInformation(id, infoRequest.requestId, { responseType: 'DIRECT_INPUT', value: 'SMALL', confirmed: true }); assert.equal(posts, 0)
  await chat.respondInformation(id, infoRequest.requestId, { responseType: 'LATER' }); assert.equal(posts, 1)
  assert.equal(current().informationRequests[0].status, 'DEFERRED')
})

test('uncertain response failure keeps the form open without automatically resending', async t => {
  const { chat, gateway, current } = await withInformation()
  t.after(() => chat.dispose())
  let posts = 0; gateway.respond = async () => { posts++; throw new ApiError(0, 'NETWORK_ERROR', '') }
  await chat.respondInformation(id, infoRequest.requestId, { responseType: 'LATER' })
  assert.equal(posts, 1); assert.equal(current().informationRequests[0].status, 'OPEN')
  assert.match(current().informationResponses[infoRequest.requestId].error!, /저장 여부/)
  assert.equal(current().informationResponses[infoRequest.requestId].loading, false)
})

test('a response completing after account disposal cannot publish company information', async () => {
  const { chat, gateway, current } = await withInformation()
  const pending = deferred<InformationResponseResult>()
  gateway.respond = () => pending.promise
  const save = chat.respondInformation(id, infoRequest.requestId, { responseType: 'LATER' })
  chat.dispose(); pending.resolve({ requestId: infoRequest.requestId, status: 'DEFERRED' }); await save
  assert.equal(current().informationResponses[infoRequest.requestId].result, undefined)
})

test('revoked conversation access clears pending suggestions and prevents a late response from restoring them', async t => {
  const { chat, gateway, current } = await withInformation()
  t.after(() => chat.dispose())
  const delayed = deferred<string[]>()
  gateway.suggestions = () => delayed.promise
  const suggestions = chat.loadSuggestions()
  gateway.respond = async () => { throw new ApiError(403, 'COMPANY_ACCESS_DENIED', '') }
  await chat.respondInformation(id, infoRequest.requestId, { responseType: 'LATER' })
  delayed.resolve(['보이면 안 되는 이전 회사 질문']); await suggestions
  assert.deepEqual(current().suggestions, []); assert.deepEqual(current().informationRequests, [])
  assert.equal(current().suggestionsLoading, false); assert.match(current().error!, /회사 연결/)
})
test('AI 내부 실적 집계와 기업 스냅샷 원문은 인용에서 빠지고 공고 원문의 문장·절 제목은 유지된다', () => {
  const evidence = [
    { sourceType: 'COMPANY_PROFILE', evidenceId: 'performance-summary:01', title: '집계' },
    { sourceType: 'COMPANY_PROFILE', text: '{"kind":"PERFORMANCE_SUMMARY","sourceCoverage":{}}' },
    { sourceType: 'COMPANY_PROFILE', title: 'annualRevenue', text: '{"field":"annualRevenue","value":5000}' },
    { sourceType: 'NOTICE_DOCUMENT', title: 'Evidence.pdf', quote: '[제출 조건] 정본 1부\n사본 2부', location: { page: 4, sectionTitle: '입찰 참가' } },
  ]
  const shown = chatEvidence(evidence)
  assert.deepEqual(shown, [
    { document: '회사 정보', quote: '회사 정보에서 상세 내용을 확인할 수 있습니다.' },
    { document: 'Evidence.pdf', page: 4, section: '입찰 참가', quote: '[제출 조건] 정본 1부\n사본 2부' },
  ])
  assert.deepEqual(historyMessages([{ messageId: 'm', role: 'ASSISTANT', content: '답변', status: 'COMPLETED', clientMessageId: null, result: { evidence } }])[0].evidence, shown)
})
