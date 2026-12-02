import assert from 'node:assert/strict'
import test from 'node:test'
import { createNoticePreview } from '../src/features/notices/data/noticeApiPreview'

test('공고 화면의 빈 상태 필터 배열은 예시 목록 전체를 표시한다', async () => {
  const api = createNoticePreview('fields')
  const all = await api.list({ size: 100 })
  const emptyFilter = await api.list({ status: [], size: 100 })
  assert.ok(all.items.length > 0)
  assert.deepEqual(emptyFilter, all)
})

test('예시 목록도 단일·다중 상태 필터와 커서를 함께 적용한다', async () => {
  const api = createNoticePreview('fields')
  const cancelled = await api.list({ status: 'CANCELLED' })
  assert.equal(cancelled.items.length, 1)
  assert.ok(cancelled.items.every(item => item.status === 'CANCELLED'))
  const filters = { status: ['UNKNOWN', 'CANCELLED'] as const }
  const all = await api.list({ status: [...filters.status], size: 100 })
  const first = await api.list({ status: [...filters.status], size: 2 })
  const second = await api.list({ status: [...filters.status], size: 2 }, first.nextCursor ?? undefined)
  assert.deepEqual([...first.items, ...second.items].map(item => item.noticeId), all.items.slice(0, 4).map(item => item.noticeId))
})
