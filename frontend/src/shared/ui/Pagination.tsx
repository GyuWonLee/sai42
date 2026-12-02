import { ChevronLeft, ChevronRight } from 'lucide-react'

/**
 * 쪽 번호(11-09 자료함부터). 쪽이 하나뿐이면 그리지 않는다.
 * 쪽이 많으면 처음 · 끝 · 지금 쪽 앞뒤만 번호로 두고 사이는 '…'. 단추는 다른 단추와 같은 36px · 모서리 --radius-lg
 */
export default function Pagination({ page, pageCount, onChange, label = '쪽 이동', variant = 'default' }: { page: number; pageCount: number; onChange: (page: number) => void; label?: string; variant?: 'default' | 'tabs' }) {
  if (pageCount <= 1) return null
  const shown = variant === 'tabs' && pageCount <= 5 ? Array.from({ length: pageCount }, (_, i) => i + 1)
    : [...new Set([1, page - 1, page, page + 1, pageCount])].filter(p => p >= 1 && p <= pageCount).sort((a, b) => a - b)
  return (
    <nav className={variant === 'tabs' ? 'pagination pagination-tabs' : 'pagination'} aria-label={label}>
      {variant !== 'tabs' && <button type="button" className="pagination-step" disabled={page === 1} onClick={() => onChange(page - 1)} aria-label="이전 쪽"><ChevronLeft className="size-4" aria-hidden /></button>}
      {shown.map((p, i) => (
        <span key={p} className="contents">
          {i > 0 && p - shown[i - 1] > 1 && <span className="pagination-gap" aria-hidden>…</span>}
          <button type="button" className="pagination-page" aria-label={`${p}페이지`} aria-current={p === page ? 'page' : undefined} onClick={() => onChange(p)}>{p}</button>
        </span>
      ))}
      {variant !== 'tabs' && <button type="button" className="pagination-step" disabled={page === pageCount} onClick={() => onChange(page + 1)} aria-label="다음 쪽"><ChevronRight className="size-4" aria-hidden /></button>}
    </nav>
  )
}
