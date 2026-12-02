import test from 'node:test'
import assert from 'node:assert/strict'
import { createSceneWheelGesture } from '../src/shared/motion/sceneWheelGesture'
import { createNoticeDetailWheelGesture, noticeDetailTabStep } from '../src/features/notices/lib/noticeDetailNavigation'

const detailGesture = () => createNoticeDetailWheelGesture(680)

test('evenly spaced mouse wheel ticks resume after a turn while decaying trackpad input stays on the page', () => {
  const wheel = detailGesture()
  assert.equal(wheel({ x: 0, y: 120 }, 0).step, 1)
  for (let at = 110; at < 770; at += 110) assert.equal(wheel({ x: 0, y: 120 }, at).step, 0)
  assert.equal(wheel({ x: 0, y: 120 }, 770).step, 1)
  for (let i = 1; i <= 12; i++) assert.equal(wheel({ x: 0, y: 120 - 8 * i }, 770 + i * 75).step, 0)
})

test('a long detail wheel gesture changes only one card, including inertia after the transition', () => {
  const wheel = detailGesture()
  assert.deepEqual(wheel({ x: 100, y: 4 }, 0), { axis: 'x', step: 1 })
  for (let at = 40; at <= 1640; at += 40) assert.deepEqual(wheel({ x: 96, y: 4 }, at), { axis: 'x', step: 0 })
  assert.deepEqual(wheel({ x: 100, y: 4 }, 1900), { axis: 'x', step: 1 })
})

test('a gesture started during a detail transition is discarded instead of queued', () => {
  const wheel = detailGesture()
  assert.deepEqual(wheel({ x: 100, y: 2 }, 0), { axis: 'x', step: 1 })
  assert.equal(wheel({ x: 100, y: 2 }, 500).step, 0)
  assert.equal(wheel({ x: 100, y: 2 }, 650).step, 0)
  assert.equal(wheel({ x: 100, y: 2 }, 800).step, 0)
  assert.deepEqual(wheel({ x: -100, y: 2 }, 1010), { axis: 'x', step: -1 })
})

test('small fresh input accumulates and direction reversal starts a new intentional turn', () => {
  const wheel = detailGesture()
  assert.equal(wheel({ x: 30, y: 0 }, 0).step, 0)
  assert.equal(wheel({ x: 30, y: 0 }, 30).step, 0)
  assert.deepEqual(wheel({ x: 30, y: 0 }, 60), { axis: 'x', step: 1 })
  assert.equal(wheel({ x: 35, y: 0 }, 1000).step, 0)
  assert.equal(wheel({ x: -60, y: 0 }, 1020).step, 0)
  assert.deepEqual(wheel({ x: -30, y: 0 }, 1040), { axis: 'x', step: -1 })
})

test('vertical gestures turn one reading screen and keep their axis through diagonal inertia', () => {
  const wheel = detailGesture()
  assert.deepEqual(wheel({ x: 12, y: 100 }, 0), { axis: 'y', step: 1 })
  for (let at = 40; at <= 1640; at += 40) assert.deepEqual(wheel({ x: 120, y: 2 }, at), { axis: 'y', step: 0 })
  assert.deepEqual(wheel({ x: 0, y: -120 }, 1900), { axis: 'y', step: -1 })
  assert.deepEqual(wheel({ x: 120, y: 0 }, 2700), { axis: 'x', step: 1 })
  assert.equal(noticeDetailTabStep(0, 4, -1), null)
  assert.equal(noticeDetailTabStep(3, 4, 1), null)
  assert.equal(noticeDetailTabStep(1, 4, 1), 2)
})

test('the default home gesture retains its existing timed-repeat behavior', () => {
  const wheel = createSceneWheelGesture()
  assert.deepEqual(wheel({ x: 70, y: 0 }, 0), { axis: 'x', by: 1 })
  for (let at = 100; at < 700; at += 100) assert.equal(wheel({ x: 70, y: 0 }, at), null)
  assert.deepEqual(wheel({ x: 70, y: 0 }, 700), { axis: 'x', by: 1 })
})
