import type { ReadingPage } from '../../notices/lib/noticeCardPaging'

/** Keep each group's heading with its first row, including multi-column rows. */
export function companyReadingRows(content: HTMLElement): ReadingPage[] {
  const origin = content.getBoundingClientRect().top
  const starts = [0]
  const labels = new Map<number, string>()
  const groups = content.querySelectorAll('.company-group, .ask-group')
  for (const [index, group] of Array.from(groups).entries()) {
    const bounds = group.getBoundingClientRect()
    if (!bounds.height) continue
    // Keep leading space with the first heading instead of creating an empty first page.
    const groupTop = bounds.top - origin
    const start = index === 0 ? 0 : groupTop
    starts.push(start)
    const label = group.querySelector('.company-group-head h3, .ask-group-name')?.textContent?.trim()
    if (label) labels.set(start, label)
    const items = group.querySelectorAll([
      ':scope > div > dl > div', '.ask-item', '.company-fin-fields > label',
      '.company-patent-list > li', '.company-patent-year-row', '.company-doc-records > li',
      '.company-interest .company-group button[aria-pressed]',
    ].join(', '))
    let rowBottom = -Infinity
    for (const item of items) {
      const rect = item.getBoundingClientRect()
      if (!rect.height) continue
      const year = item.closest('.company-record-year')
      const rowTop = year && item === year.querySelector('li') ? year.getBoundingClientRect().top : rect.top
      const firstPatent = item.matches('.company-patent-list > li:first-child')
        && item.parentElement?.previousElementSibling?.matches('.company-patent-year-row')
      if (!firstPatent && rowBottom !== -Infinity && rowTop >= rowBottom - 0.5) {
        const top = rowTop - origin
        starts.push(top)
        if (label) labels.set(top, label)
      }
      rowBottom = Math.max(rowBottom, rect.bottom)
    }
  }
  const boundaries = [...new Set(starts)].sort((a, b) => a - b)
  return boundaries.map((top, i) => ({ top, bottom: boundaries[i + 1] ?? content.scrollHeight, label: labels.get(top) }))
}
