import assert from 'node:assert/strict'
import test from 'node:test'
import { homeViewport } from '../src/features/home/lib/homeViewport'

// 11-06: 홈을 zoom으로 줄이지 않는다. 다른 탭처럼 실제 폭 · 높이로 카드 수만 정한다
test('홈은 실제 폭을 그대로 쓰고 줄이지 않는다', () => {
  for (const width of [578, 900, 1024, 1440]) {
    const layout = homeViewport(width, 800)
    assert.equal(layout.width, width)
    assert.equal(layout.height, 800)
  }
})

test('휴대폰(본문 560 이하)은 추천 한 장 · 전체 맞춤 공고 한 열', () => {
  for (const width of [375, 390, 560]) {
    const layout = homeViewport(width, 812)
    assert.equal(layout.featured, 1)
    assert.equal(layout.collectionColumns, 1)
    assert.equal(layout.collection, 2)
    assert.equal(layout.interests, 1)
  }
})

// 반쪽 창에서도 추천은 세 장, 전체 맞춤 공고는 두 장(위아래), 관심 분야는 두 열
test('반쪽 창(본문 561~760)은 추천 3 · 전체 맞춤 공고 2 · 관심 분야 두 열', () => {
  for (const width of [578, 640, 760]) {
    const layout = homeViewport(width, 725)
    assert.equal(layout.featured, 3)
    assert.equal(layout.collectionColumns, 1)
    assert.equal(layout.collection, 2)
    assert.equal(layout.interests, 2)
  }
})

// 11-10: 전체 맞춤 공고 카드 수는 pull 받은 때 기준으로 되돌림
test('넓은 화면 전체 맞춤 공고는 두 열 4장, 높은 화면 6장, 낮은 화면 2장', () => {
  assert.equal(homeViewport(1280, 800).collection, 4)
  assert.equal(homeViewport(1440, 900).collection, 6)
  assert.equal(homeViewport(1440, 560).collection, 2)
  assert.equal(homeViewport(900, 800).featured, 3)
})

test('우측 대화 패널이 열리면 남은 본문 폭으로 카드 수를 정한다', () => {
  const layout = homeViewport(870, 800, 1280)
  assert.equal(layout.width, 870)
  assert.equal(layout.windowWidth, 1280)
  assert.equal(layout.featured, 3)
  assert.equal(layout.collectionColumns, 2)
})
