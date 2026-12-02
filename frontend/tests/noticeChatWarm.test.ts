import assert from 'node:assert/strict'
import test from 'node:test'
import { warmNoticeChat } from '../src/features/chat/api/chatApi'
import { setAccessToken } from '../src/shared/api/httpClient'

test('notice open warm-up posts company and notice ids and treats 204 as success', async t => {
  const original = globalThis.fetch
  t.after(() => { globalThis.fetch = original; setAccessToken(null) })
  setAccessToken('synthetic-token')
  const calls: { url: string; method?: string; auth?: string }[] = []
  globalThis.fetch = (async (url: string, init?: RequestInit) => {
    calls.push({ url: String(url), method: init?.method, auth: (init?.headers as Record<string, string>)?.Authorization })
    return new Response(null, { status: 204 })
  }) as typeof fetch
  assert.equal(await warmNoticeChat('company-1', 'notice-1'), undefined)
  assert.equal(calls.length, 1)
  assert.equal(calls[0].method, 'POST')
  assert.match(calls[0].url, /\/conversations\/notice-warmups\?companyId=company-1&noticeId=notice-1$/)
  assert.equal(calls[0].auth, 'Bearer synthetic-token')
})
