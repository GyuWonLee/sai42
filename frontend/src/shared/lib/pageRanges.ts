export const SHORT_PAGE_RATIO = .35

export type PageRange = { start: number; end: number; top: number; bottom: number }

/** Boundaries refer to complete rows (or groups), including the space before the next row. */
export function measuredPageRanges(count: number, total: number, height: number, rowTop: (index: number) => number, balanceLastPage = true): PageRange[] {
  if (!count) return []
  const boundary = (index: number) => index === 0 ? 0 : index === count ? total : rowTop(index)
  const pages: PageRange[] = []
  let start = 0
  for (let i = 1; i < count; i++) {
    if (boundary(i + 1) - boundary(start) > height + .5 && boundary(i) > boundary(start)) {
      pages.push({ start, end: i, top: boundary(start), bottom: boundary(i) })
      start = i
    }
  }
  pages.push({ start, end: count, top: boundary(start), bottom: total })

  if (!balanceLastPage) return pages

  // Give a sparse page some of the preceding rows, preserving order and the page count.
  for (let i = pages.length - 1; i > 0; i--) {
    const last = pages[i], previous = pages[i - 1]
    if (last.end - last.start > 1 && last.bottom - last.top >= height * SHORT_PAGE_RATIO) continue
    const middle = (previous.top + last.bottom) / 2
    let split = last.start
    for (let j = split - 1; j > previous.start; j--) {
      const at = boundary(j)
      if (last.bottom - at > height + .5 || Math.abs(at - middle) >= Math.abs(boundary(split) - middle)) break
      split = j
    }
    previous.end = last.start = split
    previous.bottom = last.top = boundary(split)
  }
  return pages
}

export function itemPageRanges(count: number, capacity: number, balanceLastPage = true) {
  return measuredPageRanges(count, count, capacity, index => index, balanceLastPage)
}
