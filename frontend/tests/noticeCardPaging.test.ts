import test from 'node:test'
import assert from 'node:assert/strict'
import { noticeReadingPages, noticeReadingStep, noticeScenePages, preserveNoticeReadingPage, rowReadingPages } from '../src/features/notices/lib/noticeCardPaging'

test('자료함은 한 화면에 들어가는 줄을 묶고 화면보다 긴 자료 한 건도 제목과 함께 보여 준다', () => {
  const rows = [{ top: 40, bottom: 120 }, { top: 120, bottom: 180 }, { top: 180, bottom: 260 }]
  assert.deepEqual(rowReadingPages(260, 260, rows), [{ top: 0, bottom: 260 }])
  assert.deepEqual(rowReadingPages(260, 190, rows), [{ top: 0, bottom: 120 }, { top: 120, bottom: 260 }])
  assert.deepEqual(rowReadingPages(400, 180, [{ top: 40, bottom: 300 }, { top: 300, bottom: 400 }]), [
    { top: 0, bottom: 300, tall: true }, { top: 300, bottom: 400 },
  ])
  assert.equal(rowReadingPages(0, 180, []).length, 1)
})

test('회사 정보는 마지막 쪽을 채우기 위해 현재 쪽에 들어가는 행을 넘기지 않는다', () => {
  const rows = Array.from({ length: 5 }, (_, i) => ({ top: i * 60, bottom: (i + 1) * 60 }))
  assert.deepEqual(rowReadingPages(300, 240, rows, false), [{ top: 0, bottom: 240 }, { top: 240, bottom: 300 }])
  assert.deepEqual(rowReadingPages(300, 300, rows, false), [{ top: 0, bottom: 300 }])
})

test('responsive repagination preserves the selected topic and clamps its continuation', () => {
  const wide = [{ top: 0, bottom: 300, label: '서류' }, { top: 300, bottom: 600, label: '일정' }]
  const narrow = [{ top: 0, bottom: 200, label: '서류' }, { top: 200, bottom: 400, label: '서류' }, { top: 400, bottom: 600, label: '일정' }]
  assert.equal(preserveNoticeReadingPage(wide, narrow, 1), 2)
  assert.equal(preserveNoticeReadingPage(narrow, wide, 1), 0)
  assert.equal(preserveNoticeReadingPage(narrow, wide, 2), 1)
  assert.equal(preserveNoticeReadingPage([], wide, 0), 0)
})

test('short topics share one screen when they fit, and the screen is named after both', () => {
  assert.deepEqual(noticeScenePages(390, 500, [], [{ top: 0, label: '제출 서식' }, { top: 210, label: '공고 일정' }]), [
    { top: 0, bottom: 390, label: '제출 서식 · 공고 일정', scene: 0 },
  ])
  // 합치면 넘치는 덩어리는 다음 장에서 시작한다(덩어리 중간에서 자르지 않음)
  assert.deepEqual(noticeScenePages(700, 500, [], [{ top: 0, label: '참여 자격' }, { top: 300, label: '과업과 실적' }]), [
    { top: 0, bottom: 300, label: '참여 자격', scene: 0 },
    { top: 300, bottom: 700, label: '과업과 실적', scene: 1 },
  ])
})

test('a topic longer than the screen stays on one scrollable screen instead of being split', () => {
  const pages = noticeScenePages(1050, 400, [{ top: 350, bottom: 430 }, { top: 800, bottom: 890 }], [{ top: 0, label: '자격' }, { top: 900, label: '과업' }])
  assert.deepEqual(pages, [
    { top: 0, bottom: 900, label: '자격', scene: 0, tall: true },
    { top: 900, bottom: 1050, label: '과업', scene: 1 },
  ])
})

test('unlabelled existing cards retain their paging behavior', () => {
  assert.deepEqual(noticeScenePages(940, 500, [{ top: 450, bottom: 550 }], []), [{ top: 0, bottom: 940, tall: true }])
})

test('every row of a long topic is on its single screen', () => {
  const rows = Array.from({ length: 5 }, (_, i) => ({ top: i * 100, bottom: (i + 1) * 100 }))
  const pages = noticeScenePages(500, 450, rows, [{ top: 0, label: '계약 조건' }])
  assert.deepEqual(pages, [{ top: 0, bottom: 500, label: '계약 조건', scene: 0, tall: true }])
  for (const row of rows) assert.ok(pages.some(page => row.top >= page.top && row.bottom <= page.bottom))
})

test('a short topic is not left alone on a screen when the next topic does not fit', () => {
  assert.deepEqual(noticeScenePages(900, 500, [], [{ top: 0, label: '원문' }, { top: 110, label: '첨부 파일', inset: 27 }]), [
    { top: 0, bottom: 900, label: '원문 · 첨부 파일', scene: 0, tall: true },
  ])
})

test('a long topic is not merged with the short topic after it', () => {
  assert.deepEqual(noticeScenePages(700, 454, [], [{ top: 0, label: '계약 조건' }, { top: 470, label: '기초금액' }]), [
    { top: 0, bottom: 470, label: '계약 조건', scene: 0, tall: true },
    { top: 470, bottom: 700, label: '기초금액', scene: 1 },
  ])
})

test('reading pages keep complete rows and lines with no missing content', () => {
  assert.deepEqual(noticeReadingPages(940, 500, [{ top: 450, bottom: 550 }]), [{ top: 0, bottom: 450 }, { top: 450, bottom: 940 }])
  assert.deepEqual(noticeReadingPages(800, 500, [{ top: 0, bottom: 800 }, { top: 480, bottom: 510 }]), [{ top: 0, bottom: 480 }, { top: 480, bottom: 800 }])
  assert.equal(noticeReadingPages(500, 500, []).length, 1)
  assert.equal(noticeReadingPages(0, 500, []).length, 1)
})

test('overlapping rows move the cut back to a safe shared boundary', () => {
  assert.deepEqual(noticeReadingPages(1100, 500, [{ top: 400, bottom: 520 }, { top: 360, bottom: 430 }]), [
    { top: 0, bottom: 360 }, { top: 360, bottom: 860 }, { top: 860, bottom: 1100 },
  ])
})

test('vertical input reads through pages and crosses into the neighbouring section at a boundary', () => {
  const counts = [2, 3, 1, 1]
  assert.deepEqual(noticeReadingStep(0, 0, counts, 1), { section: 0, page: 1 })
  assert.deepEqual(noticeReadingStep(0, 1, counts, 1), { section: 1, page: 0 })
  assert.deepEqual(noticeReadingStep(1, 0, counts, -1), { section: 0, page: 1 })
  assert.deepEqual(noticeReadingStep(1, 2, counts, -1), { section: 1, page: 1 })
})

test('first and last cards stay put; a resized page is clamped', () => {
  assert.equal(noticeReadingStep(0, 0, [2, 1], -1), null)
  assert.equal(noticeReadingStep(1, 0, [2, 1], 1), null)
  assert.deepEqual(noticeReadingStep(0, 9, [2, 1], 1), { section: 1, page: 0 })
  assert.deepEqual(noticeReadingStep(0, 9, [2, 1], -1), { section: 0, page: 0 })
  assert.equal(noticeReadingStep(0, 0, [1], 0), null)
})

test('horizontal input changes tabs immediately even when the current tab has unread pages', () => {
  const counts = [3, 5, 2, 1]
  assert.deepEqual(noticeReadingStep(0, 0, counts, 1, 'x'), { section: 1, page: 0 })
  assert.deepEqual(noticeReadingStep(1, 3, counts, -1, 'x'), { section: 0, page: 0 })
  assert.equal(noticeReadingStep(0, 2, counts, -1, 'x'), null)
  assert.equal(noticeReadingStep(3, 0, counts, 1, 'x'), null)
  assert.equal(noticeReadingStep(1, 1, counts, 0, 'x'), null)
})

test('one-screen tabs pass vertical input straight through to their neighbours', () => {
  const counts = [3, 2, 1]
  assert.deepEqual(noticeReadingStep(0, 0, counts, 1, 'y'), { section: 0, page: 1 })
  assert.deepEqual(noticeReadingStep(0, 2, counts, 1, 'y'), { section: 1, page: 0 })
  assert.deepEqual(noticeReadingStep(1, 0, counts, -1, 'y'), { section: 0, page: 2 })
  assert.equal(noticeReadingStep(2, 0, counts, 1, 'y'), null)
  assert.deepEqual(noticeReadingStep(2, 0, counts, -1, 'y'), { section: 1, page: 1 })
})


test('a topic that starts its own screen skips its top divider; a merged one keeps it', () => {
  // 평가 기준(위 구분선 · 여백 27px)이 혼자 장을 시작하면 그만큼 건너뛴다
  assert.deepEqual(noticeScenePages(1000, 500, [], [{ top: 0, label: '참여 자격' }, { top: 450, label: '평가 기준', inset: 27 }]), [
    { top: 0, bottom: 450, label: '참여 자격', scene: 0 },
    { top: 477, bottom: 1000, label: '평가 기준', scene: 1, tall: true },
  ])
  // 앞 장에 합쳐지면 두 덩어리를 나누는 선은 그대로 보인다
  assert.deepEqual(noticeScenePages(400, 500, [], [{ top: 0, label: '기본 정보' }, { top: 200, label: '공고 일정', inset: 27 }]), [
    { top: 0, bottom: 400, label: '기본 정보 · 공고 일정', scene: 0 },
  ])
})

test('a short final detail stays with the preceding topic', () => {
  assert.deepEqual(noticeScenePages(530, 500, [], [{ top: 0, label: '등록' }, { top: 480, label: '면허' }]), [
    { top: 0, bottom: 530, label: '등록 · 면허', scene: 0, tall: true },
  ])
})
