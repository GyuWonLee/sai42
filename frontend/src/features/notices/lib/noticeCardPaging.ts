import { measuredPageRanges, SHORT_PAGE_RATIO } from '../../../shared/lib/pageRanges'

export type ReadingBlock = { top: number; bottom: number }
/** inset: 덩어리 위 구분선 · 위 여백 높이. 덩어리가 새 장을 시작하면 그만큼 건너뛴다(혼자 있는 장에는 구분선이 필요 없음, 11-10) */
export type ReadingScene = { top: number; label: string; inset?: number }
/** tall: 화면보다 긴 덩어리. 나누지 않고 한 장에 두고 그 장 안에서 스크롤한다(11-10) */
export type ReadingPage = ReadingBlock & { label?: string; scene?: number; tall?: true }

/** Resizing may change page counts, but should keep the reader in the same topic. */
export function preserveNoticeReadingPage(previous: readonly ReadingPage[], next: readonly ReadingPage[], position: number) {
  const current = Math.max(0, Math.min(position, previous.length - 1))
  const label = previous[current]?.label
  const candidates = label ? next.flatMap((page, index) => page.label === label ? [index] : []) : []
  if (!candidates.length) return Math.max(0, Math.min(position, next.length - 1))
  const offset = current - previous.findIndex(page => page.label === label)
  return candidates[Math.min(offset, candidates.length - 1)]
}

/**
 * 장 나누기 규칙(11-10):
 * 1. 장은 덩어리(소제목) 단위. 덩어리 중간에서 자르지 않는다.
 * 2. 짧은 덩어리는 앞 장에 들어가는 만큼 합친다(장 이름은 「참여 자격 · 과업과 실적」).
 * 3. 화면보다 긴 덩어리도 나누지 않고 한 장에 둔다(tall). 그 장 안에서 스크롤하고, 끝에서 더 내리면 다음 장.
 * 4. 짧은 덩어리만 한 장에 남으면 다음 덩어리를 같은 장에 붙인다(넘치면 tall, 11-12 원문 두 줄만 남던 문제).
 */

/** Keep document rows together, including the header on the first screen. */
export function rowReadingPages(total: number, height: number, rows: readonly ReadingBlock[], balanceLastPage = true): ReadingPage[] {
  const ranges = measuredPageRanges(rows.length, total, height, index => rows[index].top, balanceLastPage)
  return (ranges.length ? ranges : [{ top: 0, bottom: total }]).map(({ top, bottom }) => ({
    top, bottom, ...(bottom - top > height + .5 ? { tall: true as const } : {}),
  }))
}

export function noticeScenePages(total: number, height: number, blocks: readonly ReadingBlock[], scenes: readonly ReadingScene[]): ReadingPage[] {
  const topics = scenes.filter(scene => Number.isFinite(scene.top) && scene.top < total)
    .toSorted((a, b) => a.top - b.top)
    .filter((scene, index, all) => index === 0 || scene.top > all[index - 1].top + 1)
  if (height <= 0) return noticeReadingPages(total, height, blocks)
  // 장면 표시가 없는 탭도 한 항목으로 본다(11-11): 높이로 자르지 않고 한 장, 넘치면 안에서 스크롤
  if (!topics.length) return [{ top: 0, bottom: total, ...(total > height ? { tall: true as const } : {}) }]
  const result: ReadingPage[] = []
  topics.forEach((topic, index) => {
    const start = index === 0 ? 0 : Math.max(0, topic.top)
    const bottom = topics[index + 1]?.top ?? total
    const previous = result.at(-1)
    // 앞 장에 합쳐지면 구분선을 그대로 두고, 새 장을 시작하면 구분선 · 위 여백을 건너뛴다
    const merges = previous && !previous.tall && bottom - previous.top <= height
    // 4. 짧은 장(화면의 35% 미만)이 혼자 남지 않게, 다음 덩어리가 안 들어가도 같은 장에 두고 그 장 안에서 스크롤(11-12)
    const shortEnding = index === topics.length - 1 && bottom - start < height * SHORT_PAGE_RATIO
    const tucks = !merges && previous && !previous.tall && (previous.bottom - previous.top < height * SHORT_PAGE_RATIO || shortEnding)
    if (tucks && previous) {
      result[result.length - 1] = { ...previous, bottom, label: previous.label + ' · ' + topic.label, tall: true }
      return
    }
    const top = index === 0 || merges ? start : Math.min(bottom, start + Math.max(0, topic.inset ?? 0))
    const page: ReadingPage = { top, bottom, label: topic.label, scene: index, ...(bottom - top > height ? { tall: true as const } : {}) }
    if (!page.tall && merges && previous) {
      result[result.length - 1] = { ...previous, bottom, label: previous.label + ' · ' + topic.label }
    } else result.push(page)
  })
  return result
}

/** Break before a row or line that crosses the page, never through its text. */
export function noticeReadingPages(total: number, height: number, blocks: readonly ReadingBlock[]): ReadingBlock[] {
  if (height <= 0 || !Number.isFinite(total)) return [{ top: 0, bottom: 0 }]
  const pages: ReadingBlock[] = []
  let top = 0
  while (top < total - 1) {
    let bottom = Math.min(total, top + height)
    if (bottom < total) {
      // Nested groups can overlap; repeat until the cut crosses no fitting block.
      for (let pass = 0; pass <= blocks.length; pass++) {
        const crossing = blocks.filter(block => block.top > top + 1 && block.bottom - block.top <= height
          && block.top < bottom - .5 && block.bottom > bottom + .5)
        if (!crossing.length) break
        bottom = Math.min(...crossing.map(block => block.top))
      }
    }
    if (bottom <= top + 1) bottom = Math.min(total, top + height)
    pages.push({ top, bottom })
    top = bottom
  }
  return pages.length ? pages : [{ top: 0, bottom: height }]
}

/** Horizontal input selects a section. Vertical input reads through pages and, at a section's
 * last (first) page, continues into the next (previous) section — 공고 요약에서 내리면 참가 조건으로(11-10). */
export function noticeReadingStep(section: number, page: number, counts: readonly number[], by: number, axis: 'x' | 'y' = 'y') {
  if (axis === 'x') {
    const next = section + Math.sign(by)
    return by && next >= 0 && next < counts.length ? { section: next, page: 0 } : null
  }
  const count = Math.max(1, counts[section] ?? 1)
  const current = Math.max(0, Math.min(page, count - 1))
  if (by > 0) {
    if (current + 1 < count) return { section, page: current + 1 }
    if (section + 1 < counts.length) return { section: section + 1, page: 0 }
  } else if (by < 0) {
    if (current > 0) return { section, page: current - 1 }
    if (section > 0) return { section: section - 1, page: Math.max(1, counts[section - 1] ?? 1) - 1 }
  }
  return null
}
