import { useCallback, useEffect, useMemo, useSyncExternalStore } from 'react'
import { useSearchParams } from 'react-router'
import { NOTICES_PER_PAGE, type NoticeListPager } from '../api/noticePaging'

export function useNoticeListPages<T>(pager: NoticeListPager<T>) {
  const result = useSyncExternalStore(pager.subscribe, pager.getSnapshot)
  const [params, setParams] = useSearchParams()
  const pageParam = params.get('page')
  const requested = Number(pageParam)
  const available = Math.ceil(result.items.length / NOTICES_PER_PAGE)
  // Only the server's next cursor can establish that another page is available.
  const pageCount = Math.max(1, available + (result.hasNext ? 1 : 0))
  const target = Number.isSafeInteger(requested) && requested > 0 ? requested : 1
  const page = result.hasNext ? target : Math.min(target, pageCount)
  const start = (page - 1) * NOTICES_PER_PAGE
  const items = useMemo(() => result.items.slice(start, start + NOTICES_PER_PAGE), [result.items, start])
  const needsMore = result.hasNext && result.items.length < page * NOTICES_PER_PAGE
  useEffect(() => () => pager.dispose(), [pager])
  useEffect(() => {
    if (needsMore && !result.error && !result.loading) void pager.load()
  }, [pager, needsMore, result])
  const select = useCallback((next: number) => setParams(previous => {
    const query = new URLSearchParams(previous)
    if (next === 1) query.delete('page')
    else query.set('page', String(next))
    return query
  }, { replace: true, preventScrollReset: true }), [setParams])
  useEffect(() => {
    if (pageParam && result.loaded && !result.hasNext && pageParam !== String(page)) select(page)
  }, [page, pageParam, result.hasNext, result.loaded, select])

  return {
    items, page, pageCount, error: needsMore ? result.error : null, loading: needsMore && !result.error,
    hasResults: result.items.length > 0, select,
    retry: () => void pager.load(),
  }
}
