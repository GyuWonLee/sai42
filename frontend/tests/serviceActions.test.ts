import test from 'node:test'
import assert from 'node:assert/strict'
import { copyText } from '../src/shared/lib/clipboard'
import { readSavedSearches, saveSearch } from '../src/features/chat/lib/savedSearches'
import { navigationFor } from '../src/features/chat/model/conversation'
import { applyAnswers } from '../src/features/notices/lib/noticeAnswers'
import { NOTICES } from '../src/features/notices/data/notices'

test('복사는 브라우저의 실제 쓰기가 끝난 뒤에만 성공한다', async () => {
  let finish!: () => void
  let written = ''
  let completed = false
  const clipboard = { writeText: (text: string) => { written = text; return new Promise<void>(resolve => { finish = resolve }) } }
  const copying = copyText('문의 문장', clipboard).then(() => { completed = true })
  await Promise.resolve()
  assert.equal(written, '문의 문장')
  assert.equal(completed, false)
  finish()
  await copying
  assert.equal(completed, true)
})

test('복사 권한 거절을 성공으로 처리하지 않는다', async () => {
  await assert.rejects(copyText('문의 문장', { writeText: async () => { throw new Error('NotAllowedError') } }), /복사하지 못했습니다/)
})

test('저장한 검색 조건은 재로드하고 중복 없이 다시 저장할 수 있다', () => {
  const initial = saveSearch([], '  AI   챗봇 공고 ', '2026-10-23T01:00:00Z')
  const loaded = readSavedSearches(JSON.stringify(initial))
  assert.equal(loaded[0].query, 'AI 챗봇 공고')
  const next = saveSearch(loaded, 'AI 챗봇 공고', '2026-10-23T02:00:00Z')
  assert.equal(next.length, 1)
  assert.equal(next[0].savedAt, '2026-10-23T02:00:00Z')
  assert.deepEqual(saveSearch(next, '  '), next)
})

test('손상된 검색 조건은 버리고 정상 항목만 최대 20개 보존한다', () => {
  assert.deepEqual(readSavedSearches('{invalid'), [])
  assert.deepEqual(readSavedSearches('{}'), [])
  const entries = Array.from({ length: 24 }, (_, i) => ({ query: `공고 ${i}`, savedAt: '2026-10-23T01:00:00Z' }))
  const loaded = readSavedSearches(JSON.stringify([null, { query: 3 }, { query: '오류', savedAt: 'invalid' }, ...entries, entries[0]]))
  assert.equal(loaded.length, 20)
  assert.equal(new Set(loaded.map(item => item.query)).size, 20)
})

test('통일된 메뉴 이름으로 요청하면 해당 화면으로 이동하고 금지 요청에는 반응하지 않는다', () => {
  assert.equal(navigationFor('참여 준비 보여줘', 'n5'), '/prepare?notice=n5')
  assert.equal(navigationFor('저장한 공고 열어줘', 'n5'), '/prepare?tab=scrap')
  assert.equal(navigationFor('맞춤 공고 보여줘'), '/home')
  assert.equal(navigationFor('공고 검색 열어줘'), undefined)
  assert.equal(navigationFor('참여 준비는 열지 마'), undefined)
})

test('인증 보유 답변은 자격만 갱신하고 음성 인식 실적 부족을 해결하지 않는다', () => {
  const notice = applyAnswers(NOTICES, { isms: 'yes' }).find(n => n.id === 'n6')!
  assert.ok(notice.quals.every(q => q.state === '충족' || q.state === '해당 없음'))
  assert.equal(notice.tasks[0].result, '일부 대응')
  assert.equal(notice.status, 'conditional')
  assert.match(notice.quals.find(q => q.pending === 'isms')!.source, /증빙 확인 필요/)
})

test('맞춤 공고를 API 용어(추천 공고)로 물어도 같은 곳으로 간다', () => {
  assert.equal(navigationFor('추천 공고 보여줘'), '/home')
  assert.equal(navigationFor('맞춤 공고 전체 보여줘'), '/home')
  assert.equal(navigationFor('전체 공고 보여줘'), '/notices')
})
