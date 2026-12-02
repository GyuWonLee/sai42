export type SceneWheelIntent = { axis: 'x' | 'y'; by: number }
type SceneWheelOptions = { requireRelease?: boolean; threshold?: number; releaseMs?: number }

// Spaced, equal wheel ticks can continue after a turn. A trackpad's fast or decaying tail cannot.
export function isRepeatedWheelTick(delta: number, previous: number, elapsed: number) {
  return elapsed >= 60 && Math.abs(delta) >= 40 && delta === previous
}

/** Consume wheel inertia once per scene, without queuing turns during a transition. */
export function createSceneWheelGesture(cooldownMs = 700, { requireRelease = false, threshold = 64, releaseMs = 180 }: SceneWheelOptions = {}) {
  let x = 0, y = 0
  let consumed = false
  let lastInputAt = -Infinity, nextTurnAt = -Infinity, previousY = 0
  return (delta: { x: number; y: number }, now: number, lockedUntil = 0): SceneWheelIntent | null => {
    if (!Number.isFinite(delta.x) || !Number.isFinite(delta.y) || (!delta.x && !delta.y)) return null
    if (now - lastInputAt > releaseMs) { x = 0; y = 0; consumed = false }
    else if (requireRelease && Math.abs(delta.y) > Math.abs(delta.x) && isRepeatedWheelTick(delta.y, previousY, now - lastInputAt)) consumed = false
    previousY = delta.y
    lastInputAt = now
    if (now < Math.max(nextTurnAt, lockedUntil)) {
      x = 0; y = 0
      if (requireRelease) consumed = true
      return null
    }
    // Long trackpad tails must not become a second turn when the animation ends.
    if (requireRelease && consumed) return null
    if (delta.x && Math.sign(delta.x) !== Math.sign(x)) x = 0
    if (delta.y && Math.sign(delta.y) !== Math.sign(y)) y = 0
    x += delta.x
    y += delta.y
    if (Math.max(Math.abs(x), Math.abs(y)) < threshold) return null
    const axis = Math.abs(x) > Math.abs(y) ? 'x' : 'y'
    const by = Math.sign(axis === 'x' ? x : y)
    x = 0; y = 0
    consumed = true
    nextTurnAt = now + cooldownMs
    return { axis, by }
  }
}
