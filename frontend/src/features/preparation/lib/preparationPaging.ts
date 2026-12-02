import { measuredPageRanges, type PageRange } from '../../../shared/lib/pageRanges'

export type PreparationReadingPage = PageRange

/** Pack complete rows into the space above the composer, without splitting a row. */
export function preparationReadingPages(heights: number[], availableHeight: number): PreparationReadingPage[] {
  let total = 0
  const starts = heights.map(height => {
    const top = total
    total += Number.isFinite(height) ? Math.max(0, height) : 0
    return top
  })
  return measuredPageRanges(starts.length, total, Math.max(1, availableHeight), index => starts[index])
}

export function preparationPageForRow(pages: PreparationReadingPage[], row: number) {
  const found = pages.findIndex(page => row >= page.start && row < page.end)
  return found >= 0 ? found : Math.max(0, pages.length - 1)
}
