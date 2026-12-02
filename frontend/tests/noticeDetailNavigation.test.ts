import assert from 'node:assert/strict'
import test from 'node:test'
import { detailAnchorFrom, detailTabForAnchor, detailTabFrom } from '../src/features/notices/lib/noticeDetailNavigation'

test('기존 추천·채팅 링크는 통합 상세의 대응 탭과 내용으로 이어진다', () => {
  const destinations = [
    ['scope', 'overview', 'detail-scope'],
    ['evals', 'restrictions', 'detail-evals'],
    ['quals', 'restrictions', 'detail-quals'],
    ['records', 'restrictions', 'detail-records'],
    ['submission', 'files', 'detail-submission'],
    ['fix', 'restrictions', 'fix'],
  ] as const
  for (const [legacy, tab, anchor] of destinations) {
    assert.equal(detailTabFrom(legacy), tab)
    assert.equal(detailAnchorFrom(legacy), anchor)
    assert.equal(detailTabForAnchor('#' + anchor), tab)
  }
  assert.equal(detailTabFrom('talk'), 'memos')
})

test('현재 탭 주소와 알 수 없는 주소는 숨은 콘텐츠나 다른 화면으로 이동하지 않는다', () => {
  for (const tab of ['summary', 'overview', 'restrictions', 'files', 'memos']) {
    assert.equal(detailTabFrom(tab), tab)
    assert.equal(detailAnchorFrom(tab), null)
  }
  for (const value of [null, '', 'unknown', 'constructor', '__proto__']) {
    assert.equal(detailTabFrom(value), 'summary')
    assert.equal(detailAnchorFrom(value), null)
  }
  assert.equal(detailTabForAnchor('#notice-details'), null)
  assert.equal(detailTabForAnchor('#detail-unknown'), null)
})
