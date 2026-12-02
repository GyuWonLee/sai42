import assert from 'node:assert/strict'
import test from 'node:test'
import { NOTICES } from '../src/features/notices/data/notices'
import { pickNudge } from '../src/features/chat/lib/assistantSuggestions'

const base = { notices: NOTICES, answers: {}, deferred: [], financeSaved: false, snoozed: () => false }

test('먼저 말 걸기: 채우면 판정이 가장 많이 늘어나는 부족한 정보 하나를 고른다', () => {
  const n = pickNudge(base)
  assert.ok(n && n.gain > 0)
  const all = [pickNudge({ ...base, financeSaved: true }), pickNudge(base)].filter(Boolean)
  assert.ok(all.every((x) => x!.gain <= n!.gain), '가장 큰 것')
})

test('이미 답했거나 미룬 질문, 저장한 재무, 하루 미룬 것은 다시 묻지 않는다', () => {
  const first = pickNudge(base)!
  const next = first.kind === 'finance' ? pickNudge({ ...base, financeSaved: true }) : pickNudge({ ...base, answers: { [first.key]: 'yes' } })
  assert.notEqual(next?.key, first.key)
  assert.notEqual(pickNudge({ ...base, snoozed: (k) => k === first.key })?.key, first.key)
  if (first.kind === 'question') assert.notEqual(pickNudge({ ...base, deferred: [first.key] })?.key, first.key)
})

test('화면 범위의 공고에 영향이 없으면 말을 걸지 않는다', () => {
  assert.equal(pickNudge({ ...base, notices: [] }), null)
})
