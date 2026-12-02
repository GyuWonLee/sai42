import assert from 'node:assert/strict'
import test from 'node:test'
import { NOTICES, type Notice } from '../src/features/notices/data/notices'
import { LIST_STATUSES, noticeIndustries, passesListFilter } from '../src/features/notices/lib/noticeSearch'

const none = { industries: [], regions: [] }
const byId = (id: string) => NOTICES.find(n => n.id === id) as Notice

test('고정 조건: 진행 중 + 마감 미확정, 범위 밖으로 확인된 사업은 빠진다', () => {
  for (const n of NOTICES) {
    assert.equal(passesListFilter(n, none), LIST_STATUSES.includes(n.noticeStatus) && n.serviceScope !== 'OUT', n.id)
  }
  assert.ok(passesListFilter(byId('n20'), none), '분류 전 공고는 범위 밖으로 단정하지 않는다')
})

test('지역: 고른 지역 업체만 받는 공고와 지역 제한 없는 공고가 나오고, 지역을 모르는 공고는 전체일 때만', () => {
  assert.ok(passesListFilter(byId('n4'), { ...none, regions: ['경기'] }), '경기 업체만')
  assert.ok(!passesListFilter(byId('n4'), { ...none, regions: ['서울'] }))
  assert.ok(passesListFilter(byId('n4'), { ...none, regions: ['서울', '경기'] }), '같은 줄은 하나라도 맞으면')
  const nationwide = NOTICES.find(n => n.region === '전국' && passesListFilter(n, none)) as Notice
  assert.ok(passesListFilter(nationwide, { ...none, regions: ['제주'] }), '전국 공고는 어느 지역을 골라도')
  const unknown = byId('n19')
  assert.equal(unknown.region, null)
  assert.ok(passesListFilter(unknown, none))
  assert.ok(!passesListFilter(unknown, { ...none, regions: ['세종'] }))
})

test('분야: 고른 분야 중 하나라도 맞으면, 줄끼리는 모두 맞아야', () => {
  const n = NOTICES.find(x => noticeIndustries(x).length && passesListFilter(x, none)) as Notice
  const code = noticeIndustries(n)[0]
  assert.ok(passesListFilter(n, { ...none, industries: [code, 'DATA_GIS_TWIN'] }))
  assert.ok(!passesListFilter(n, { ...none, industries: ['NO_SUCH_FIELD'] }))
  assert.ok(!passesListFilter(byId('n20'), { ...none, industries: [code] }), '분류 전 공고는 분야 칩을 고르면 빠진다')
  assert.ok(!passesListFilter(byId('n4'), { industries: noticeIndustries(byId('n4')), regions: ['서울'] }), '분야는 맞아도 지역이 안 맞으면 뺀다')
})
