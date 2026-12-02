import test from 'node:test'
import assert from 'node:assert/strict'
import { preparationPageForRow, preparationReadingPages } from '../src/features/preparation/lib/preparationPaging'

test('all schedule rows stay on one page when the space above the composer is enough', () => {
  assert.deepEqual(preparationReadingPages([48, 62, 48], 160), [{ start: 0, end: 3, top: 0, bottom: 158 }])
  assert.deepEqual(preparationReadingPages([], 160), [])
})

test('overflow schedule rows turn together without clipping a multiline title', () => {
  assert.deepEqual(preparationReadingPages([48, 62, 48, 78], 120), [
    { start: 0, end: 2, top: 0, bottom: 110 },
    { start: 2, end: 3, top: 110, bottom: 158 },
    { start: 3, end: 4, top: 158, bottom: 236 },
  ])
})

test('resizing preserves the first visible notice and every row remains reachable', () => {
  const pages = preparationReadingPages([48, 62, 48, 78], 80)
  assert.equal(preparationPageForRow(pages, 2), 2)
  assert.deepEqual(pages.flatMap(page => Array.from({ length: page.end - page.start }, (_, i) => page.start + i)), [0, 1, 2, 3])
  assert.equal(preparationPageForRow(pages.slice(0, 1), 3), 0)
})

test('a last row shares its page when several rows fit', () => {
  assert.deepEqual(preparationReadingPages([60, 60, 60, 60, 60], 240), [
    { start: 0, end: 3, top: 0, bottom: 180 }, { start: 3, end: 5, top: 180, bottom: 300 },
  ])
})
