import type { NoticeDetailTab } from '../components/NoticeDetailHeader'
import { createSceneWheelGesture } from '../../../shared/motion/sceneWheelGesture'

/** Lock a gesture to one axis: horizontal tabs or vertical reading screens. */
export function createNoticeDetailWheelGesture(cooldownMs = 680) {
  const releaseMs = 180
  const turn = createSceneWheelGesture(cooldownMs, { requireRelease: true, threshold: 88, releaseMs })
  let axis: 'x' | 'y' | null = null
  let lastInputAt = -Infinity, x = 0, y = 0
  return (delta: { x: number; y: number }, now: number, lockedUntil = 0) => {
    if (!Number.isFinite(delta.x) || !Number.isFinite(delta.y) || (!delta.x && !delta.y)) return { axis, step: 0 }
    if (now - lastInputAt > releaseMs) { axis = null; x = 0; y = 0 }
    lastInputAt = now
    if (!axis) {
      x += delta.x; y += delta.y
      if (Math.max(Math.abs(x), Math.abs(y)) >= 4) axis = Math.abs(x) > Math.abs(y) * 1.3 ? 'x' : 'y'
    }
    // An input burst consumes at most one screen, including its diagonal inertia.
    if (!axis) return { axis, step: 0 }
    return { axis, step: turn(axis === 'x' ? { x: delta.x, y: 0 } : { x: 0, y: delta.y }, now, lockedUntil)?.by ?? 0 }
  }
}

export function noticeDetailTabStep(index: number, count: number, direction: number): number | null {
  if (!direction || !Number.isFinite(direction)) return null
  const next = index + Math.sign(direction)
  return next >= 0 && next < count ? next : null
}

const LEGACY_TABS: Record<string, NoticeDetailTab> = {
  summary: 'summary', overview: 'overview', scope: 'overview', evals: 'restrictions',
  restrictions: 'restrictions', quals: 'restrictions', records: 'restrictions', fix: 'restrictions',
  files: 'files', submission: 'files', memos: 'memos', talk: 'memos',
}

export function detailTabFrom(value: string | null): NoticeDetailTab {
  return value && Object.hasOwn(LEGACY_TABS, value) ? LEGACY_TABS[value] : 'summary'
}

/** Keep older links from recommendations and chat pointed at the same content. */
export function detailAnchorFrom(value: string | null): string | null {
  if (value === 'fix') return 'fix'
  return value && ['scope', 'evals', 'quals', 'records', 'submission'].includes(value) ? `detail-${value}` : null
}

export function detailTabForAnchor(hash: string): NoticeDetailTab | null {
  const key = hash === '#fix' ? 'fix' : hash.startsWith('#detail-') ? hash.slice(8) : ''
  return Object.hasOwn(LEGACY_TABS, key) ? LEGACY_TABS[key] : null
}
