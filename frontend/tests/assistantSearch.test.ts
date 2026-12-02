import assert from 'node:assert/strict'
import test from 'node:test'
import { NOTICES, type Notice } from '../src/features/notices/data/notices'
import { hasNoticeSearchIntent, searchNoticeReply } from '../src/features/chat/lib/assistantSearch'
import { navigationFor } from '../src/features/chat/model/conversation'
import { dayIso } from '../src/features/notices/lib/noticeFormat'

const make = (id: string, patch: Partial<Notice> = {}): Notice => ({ ...NOTICES[0], id, title: `테스트 ${id}`, agency: '테스트 기관', budget: 12e8, tags: ['AI 챗봇·상담'], stage: '본공고', deadline: '2026-10-30', status: 'active', ...patch })

test('분야·단계·예산·참가자격 조건을 함께 적용한 검색 결과가 채팅에 포함된다', () => {
  const result = searchNoticeReply('참여할 수 있는 본공고 챗봇 사업 중 10억 이상 찾아줘', [make('yes'), make('budget', { budget: 5e8 }), make('stage', { stage: '사전규격' }), make('qualification', { status: 'check' }), make('field', { tags: ['영상 분석'] })])
  assert.deepEqual(result.references?.map(item => item.to), ['/notices/yes'])
  assert.equal(result.search?.total, 1)
  assert.equal(result.search?.conditions.length, 4)
  assert.ok(result.references?.[0].why)
})

test('마감이 없거나 이미 마감된 공고를 임박한 결과로 표시하지 않는다', () => {
  const result = searchNoticeReply('마감 임박 챗봇 공고', [make('soon', { deadline: dayIso(3) }), make('unknown', { deadline: null }), make('closed', { deadline: dayIso(-2) })])
  assert.deepEqual(result.references?.map(item => item.to), ['/notices/soon'])
})

test('해석할 수 없는 검색을 전체 공고 일치 결과로 바꾸지 않는다', () => {
  assert.equal(searchNoticeReply('양자통신 공고 찾아줘', [make('one')]).search?.total, 0)
  assert.equal(searchNoticeReply('공고 검색', [make('one')]).search, undefined)
  assert.equal(searchNoticeReply('공고 검색', [make('one')]).references, undefined)
})

test('기관명 검색은 추가로 펼쳐 볼 수 있도록 전체 결과를 보존한다', () => {
  const result = searchNoticeReply('테스트 기관', Array.from({ length: 7 }, (_, i) => make(String(i))))
  assert.equal(result.search?.total, 7)
  assert.equal(result.references?.length, 7)
})

test('공고 검색 의도는 채팅에 머물고 명시적 화면 이동은 유지된다', () => {
  assert.equal(hasNoticeSearchIntent('챗봇 공고 찾아줘'), true)
  assert.equal(hasNoticeSearchIntent('참여 준비 화면 열어줘'), false)
  assert.equal(navigationFor('공고 검색 열어줘'), undefined)
  assert.equal(navigationFor('전체 공고 화면 열어줘'), '/notices')
  assert.equal(navigationFor('참여 준비 보여줘', 'n1'), '/prepare?notice=n1')
})

test('공고에 대한 질문을 전체 검색으로 잘못 바꾸지 않는다', () => {
  assert.equal(hasNoticeSearchIntent('이 공고의 문서 검색 과업 설명해줘', true), false)
  assert.equal(hasNoticeSearchIntent('이 사업 예산 10억 이상이야?', true), false)
  assert.equal(hasNoticeSearchIntent('다른 챗봇 공고 찾아줘', true), true)
  assert.equal(hasNoticeSearchIntent('사전규격 문서 검색 공고'), true)
})
