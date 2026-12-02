import assert from 'node:assert/strict'
import test from 'node:test'
import { createHomeWheelGesture } from '../src/features/home/lib/homeWheelGesture'

test('연속 휠 입력은 멈추지 않아도 일정 간격으로 다음 화면을 탐색한다', () => {
  const wheel = createHomeWheelGesture()
  const turns: number[] = []
  for (let time = 0; time <= 2000; time += 40) {
    if (wheel({ x: 0, y: 32 }, time)) turns.push(time)
  }
  assert.ok(turns.length >= 3, '입력이 180ms 이상 멈출 때까지 잠기지 않는다')
  for (let i = 1; i < turns.length; i++) assert.ok(turns[i] - turns[i - 1] >= 700, '한 전환에서 여러 화면을 건너뛰지 않는다')
})

test('전환 중 휠 입력은 다음 화면에 쌓아 두지 않는다', () => {
  const wheel = createHomeWheelGesture()
  for (let time = 0; time < 560; time += 40) assert.equal(wheel({ x: 0, y: 120 }, time, 560), null)
  assert.equal(wheel({ x: 0, y: 2 }, 560), null)
  assert.deepEqual(wheel({ x: 0, y: 70 }, 600), { axis: 'y', by: 1 })
})

test('단일 휠의 짧은 잔여 입력은 연속 전환을 만들지 않는다', () => {
  const wheel = createHomeWheelGesture()
  assert.deepEqual(wheel({ x: 0, y: 120 }, 0), { axis: 'y', by: 1 })
  for (let time = 40; time < 700; time += 40) assert.equal(wheel({ x: 0, y: 80 }, time), null)
  assert.equal(wheel({ x: 0, y: 4 }, 720), null)
  assert.equal(wheel({ x: 0, y: 4 }, 760), null)
})

test('작은 트랙패드 입력은 모으고, 방향을 바꾸면 반대 방향으로 바로 탐색한다', () => {
  const wheel = createHomeWheelGesture()
  assert.equal(wheel({ x: 0, y: 40 }, 0), null)
  assert.equal(wheel({ x: 0, y: -40 }, 40), null)
  assert.deepEqual(wheel({ x: 0, y: -24 }, 80), { axis: 'y', by: -1 })
})

test('수평 입력은 탭 이동으로 분류하고 멈춘 뒤의 작은 입력은 새로 누적한다', () => {
  const wheel = createHomeWheelGesture()
  assert.equal(wheel({ x: 40, y: 2 }, 0), null)
  assert.equal(wheel({ x: 40, y: 2 }, 300), null)
  assert.deepEqual(wheel({ x: 30, y: 2 }, 340), { axis: 'x', by: 1 })
  assert.deepEqual(wheel({ x: -80, y: 5 }, 1100), { axis: 'x', by: -1 })
})
