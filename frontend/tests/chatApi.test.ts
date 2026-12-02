import assert from 'node:assert/strict'
import test from 'node:test'
import { chatApi } from '../src/features/chat/api/chatApi'
import { apiEventStream, setAccessToken, getAccessToken, ApiError, onSessionExpired, refreshAccessToken } from '../src/shared/api/httpClient'

const conversationId = 'f2ae1049-bedd-4bb7-85fb-d0bc73f8c0fe'
const noticeId = '3254777a-2cf5-449b-b10e-eeedfd5ae112'
const clientMessageId = '687dc953-eab3-4480-9cde-0745e1b9a20f'
const json = (data: unknown, status = 200) => new Response(JSON.stringify({ success: true, data }), { status, headers: { 'Content-Type': 'application/json' } })
const error = (code: string, status: number) => new Response(JSON.stringify({ success: false, error: { code } }), { status })
const sse = () => new Response(`event: message.completed\ndata: {"messageId":"answer"}\n\n`, { headers: { 'Content-Type': 'text/event-stream' } })

test('chat endpoints preserve server IDs, opaque cursors and common Bearer credentials; 200/201 both create', async t => {
  const original = globalThis.fetch
  t.after(() => { globalThis.fetch = original; setAccessToken(null) })
  setAccessToken('test-token')
  const calls: { url: string; init?: RequestInit }[] = []
  globalThis.fetch = async (url, init) => {
    calls.push({ url: String(url), init })
    if (String(url).endsWith('/stream')) return sse()
    return json({ conversationId, noticeId, items: [], messages: [] }, calls.length === 1 ? 201 : 200)
  }
  assert.equal((await chatApi.create('company', {})).conversationId, conversationId)
  assert.equal((await chatApi.create('company', { noticeId })).conversationId, conversationId)
  await chatApi.list('company', 'opaque/+?==')
  await chatApi.history(conversationId, 21)
  await chatApi.stream(conversationId, '질문', clientMessageId, () => {}, new AbortController().signal)
  await chatApi.cancel(conversationId, clientMessageId)
  await chatApi.access('company')
  await chatApi.access('company', conversationId)
  assert.deepEqual(JSON.parse(String(calls[0].init?.body)), { companyId: 'company', conversationType: 'GENERAL' })
  assert.deepEqual(JSON.parse(String(calls[1].init?.body)), { companyId: 'company', conversationType: 'NOTICE', noticeId })
  assert.equal(new URL(calls[2].url, 'http://local').searchParams.get('cursor'), 'opaque/+?==')
  assert.equal(new URL(calls[3].url, 'http://local').searchParams.get('cursor'), '21')
  assert.deepEqual(JSON.parse(String(calls[4].init?.body)), { content: '질문', clientMessageId })
  assert.match(calls[5].url, new RegExp(`/conversations/${conversationId}/messages/${clientMessageId}/cancel$`))
  const companyAccess = new URL(calls[6].url, 'http://local')
  assert.equal(companyAccess.pathname, '/api/v1/conversations/access')
  assert.deepEqual(Object.fromEntries(companyAccess.searchParams), { companyId: 'company' })
  assert.deepEqual(Object.fromEntries(new URL(calls[7].url, 'http://local').searchParams), { companyId: 'company', conversationId })
  for (const call of calls) {
    assert.equal(new Headers(call.init?.headers).get('Authorization'), 'Bearer test-token')
    assert.equal(call.init?.credentials, 'include')
  }
})
test('SSE token expiry refreshes once through shared auth and retains the exact clientMessageId', async t => {
  const original = globalThis.fetch
  t.after(() => { globalThis.fetch = original; setAccessToken(null) })
  setAccessToken('expired')
  const bodies: unknown[] = [], tokens: (string | null)[] = []
  let refreshes = 0
  globalThis.fetch = async (url, init) => {
    if (String(url).endsWith('/auth/token/refresh')) { refreshes++; return json({ accessToken: 'fresh' }) }
    bodies.push(init?.body); tokens.push(new Headers(init?.headers).get('Authorization'))
    return tokens.length === 1 ? error('TOKEN_EXPIRED', 401) : sse()
  }
  const result = await apiEventStream('/conversations/id/messages/stream', { content: '질문', clientMessageId })
  await result.body?.cancel()
  assert.equal(refreshes, 1)
  assert.deepEqual(tokens, ['Bearer expired', 'Bearer fresh'])
  assert.equal(bodies[0], bodies[1])
})
test('refresh failure expires the session; generic HTTP/network failures never resend the question', async t => {
  const original = globalThis.fetch
  t.after(() => { globalThis.fetch = original; setAccessToken(null); onSessionExpired(null) })
  let expired = 0, posts = 0
  onSessionExpired(() => expired++)
  globalThis.fetch = async url => {
    if (String(url).endsWith('/auth/token/refresh')) return error('INVALID_REFRESH_TOKEN', 401)
    posts++; return error('TOKEN_EXPIRED', 401)
  }
  await assert.rejects(apiEventStream('/conversations/id/messages/stream', { clientMessageId }), ApiError)
  assert.equal(posts, 1); assert.equal(expired, 1)
  for (const failure of [async () => error('INTERNAL_ERROR', 500), async () => { throw new TypeError('network interrupted') }]) {
    posts = 0
    globalThis.fetch = async () => { posts++; return failure() }
    await assert.rejects(apiEventStream('/conversations/id/messages/stream', { clientMessageId }), ApiError)
    assert.equal(posts, 1)
  }
})

test('AI suggestions, scoped responses and connected-document status use the public backend contract', async t => {
  const original = globalThis.fetch
  t.after(() => { globalThis.fetch = original; setAccessToken(null) })
  setAccessToken('test-token')
  const calls: { url: string; init?: RequestInit }[] = []
  globalThis.fetch = async (url, init) => { calls.push({ url: String(url), init }); return json(String(url).endsWith('suggested-questions') ? ['추천 질문'] : { requestId: 'req/1', status: 'ANSWERED', profileApplied: false, statementRecorded: true }) }
  assert.deepEqual(await chatApi.suggestions(conversationId), ['추천 질문'])
  const body = { responseType: 'NOT_AVAILABLE', notAvailableReason: 'EVIDENCE_UNAVAILABLE', confirmed: true, statementScope: { field: 'companySize', target: 'COMPANY', periodEnd: '2026-11-12' } } as const
  const response = await chatApi.respond(conversationId, 'req/1', body)
  assert.equal(response.profileApplied, false); assert.equal(response.statementRecorded, true)
  await chatApi.documentStatus(conversationId, 'req/1', 'doc/1')
  assert.match(calls[1].url, /info-requests\/req%2F1\/responses$/)
  assert.equal(calls[1].init?.method, 'POST'); assert.deepEqual(JSON.parse(String(calls[1].init?.body)), body)
  assert.match(calls[2].url, /info-requests\/req%2F1\/documents\/doc%2F1\/status$/)
  for (const call of calls) assert.equal(new Headers(call.init?.headers).get('Authorization'), 'Bearer test-token')
})

test('refresh grace (11-13): a lost refresh response is sent once more; 503 is not retried', async t => {
  const original = globalThis.fetch
  t.after(() => { globalThis.fetch = original; setAccessToken(null); onSessionExpired(null) })
  let refreshes = 0
  globalThis.fetch = async url => {
    if (String(url).endsWith('/auth/token/refresh')) { refreshes++; if (refreshes === 1) throw new TypeError('response lost'); return json({ accessToken: 'again' }) }
    return json({ ok: true })
  }
  assert.equal(await refreshAccessToken(), 'again')
  assert.equal(refreshes, 2)
  refreshes = 0
  globalThis.fetch = async () => { refreshes++; return error('SERVICE_UNAVAILABLE', 503) }
  await assert.rejects(refreshAccessToken(), ApiError)
  assert.equal(refreshes, 1)
})

test('refresh 리뷰 보완(11-13): 503이면 지금 토큰을 지우지 않고, 본문을 받다 끊겨도 한 번 더 보낸다', async t => {
  const original = globalThis.fetch
  t.after(() => { globalThis.fetch = original; setAccessToken(null) })
  setAccessToken('old-token')
  globalThis.fetch = async () => error('SERVICE_UNAVAILABLE', 503)
  await assert.rejects(refreshAccessToken(), ApiError)
  assert.equal(getAccessToken(), 'old-token')
  let refreshes = 0
  globalThis.fetch = async () => {
    refreshes++
    if (refreshes === 1) return { status: 200, ok: true, headers: new Headers(), json: async () => { throw new TypeError('body lost') } } as unknown as Response
    return json({ accessToken: 'again' })
  }
  assert.equal(await refreshAccessToken(), 'again')
  assert.equal(refreshes, 2)
})
