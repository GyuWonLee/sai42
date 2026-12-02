import test from 'node:test'
import assert from 'node:assert/strict'
import { createAssistantPromptPolicy, PROMPT_COOLDOWN_MS, PROMPT_DISMISS_MS } from '../src/features/chat/lib/assistantPromptPolicy'

function storage() {
  const entries = new Map<string, string>()
  return { getItem: (key: string) => entries.get(key) ?? null, setItem: (key: string, value: string) => { entries.set(key, value) } }
}

test('a suggestion cannot replay after remount, reload, or a different tab on the same page', () => {
  const saved = storage()
  const policy = createAssistantPromptPolicy(() => saved)
  assert.equal(policy.shown('user-a', '/notices/n1', 'hint:notice', 100), true)
  const reloaded = createAssistantPromptPolicy(() => saved)
  assert.equal(reloaded.canShow('user-a', '/notices/n1', 'nudge:license', 100_000), false)
  assert.equal(reloaded.canShow('user-a', '/notices/n2', 'hint:notice', 100_000), false)
  assert.equal(reloaded.canShow('user-b', '/notices/n1', 'hint:notice', 101), true)
})

test('all prompts share a cooldown and session cap, including generic hints', () => {
  const policy = createAssistantPromptPolicy(storage)
  assert.equal(policy.shown('a', '/home', 'hint:home', 0), true)
  assert.equal(policy.shown('a', '/notices/n1', 'hint:notice', PROMPT_COOLDOWN_MS - 1), false)
  assert.equal(policy.shown('a', '/notices/n1', 'hint:notice', PROMPT_COOLDOWN_MS), true)
  assert.equal(policy.shown('a', '/prepare', 'hint:prepare', PROMPT_COOLDOWN_MS * 2), true)
  assert.equal(policy.canShow('a', '/company', 'hint:company', PROMPT_COOLDOWN_MS * 3), false)
})

test('dismissing a prompt gives the user quiet time across pages', () => {
  const policy = createAssistantPromptPolicy(storage)
  policy.shown('a', '/home', 'hint:home', 0)
  policy.dismiss('a', 10_000)
  assert.equal(policy.canShow('a', '/prepare', 'hint:prepare', 10_000 + PROMPT_DISMISS_MS - 1), false)
  assert.equal(policy.canShow('a', '/prepare', 'hint:prepare', 10_000 + PROMPT_DISMISS_MS), true)
})

test('unavailable or malformed storage retains deduplication in memory', () => {
  const blocked = createAssistantPromptPolicy(() => { throw new Error('blocked') })
  assert.equal(blocked.shown('a', '/home', 'hint:home', 0), true)
  assert.equal(blocked.shown('a', '/home', 'hint:home', 100_000), false)
  const malformed = createAssistantPromptPolicy(() => ({ getItem: () => '{"pages":null}', setItem: () => { throw new Error('blocked') } }))
  assert.equal(malformed.shown('a', '/home', 'hint:home', 0), true)
  assert.equal(malformed.canShow('a', '/home', 'hint:home', 100_000), false)
})

test('a failed write cannot replay a prompt from stale saved state', () => {
  const saved = JSON.stringify({ pages: ['/home'], prompts: ['hint:home'], lastShownAt: 0, quietUntil: 0 })
  const policy = createAssistantPromptPolicy(() => ({ getItem: () => saved, setItem: () => { throw new Error('quota') } }))
  assert.equal(policy.shown('a', '/notices/n1', 'hint:notice', PROMPT_COOLDOWN_MS), true)
  assert.equal(policy.canShow('a', '/notices/n1', 'hint:notice', PROMPT_COOLDOWN_MS * 2), false)
  policy.dismiss('a', PROMPT_COOLDOWN_MS)
  assert.equal(policy.canShow('a', '/prepare', 'hint:prepare', PROMPT_COOLDOWN_MS * 2), false)
})
