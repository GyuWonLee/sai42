import { useEffect, useSyncExternalStore } from 'react'
import type { NoticeListPager } from '../api/noticePaging'

export function useNoticeDeckRows<T>(pager: NoticeListPager<T>) {
  const result = useSyncExternalStore(pager.subscribe, pager.getSnapshot)
  useEffect(() => {
    void pager.load()
    return () => pager.dispose()
  }, [pager])
  return { ...result, loading: result.loading || (!result.loaded && !result.error), hasResults: result.items.length > 0, retry: () => void pager.load() }
}
