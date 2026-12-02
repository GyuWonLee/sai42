import type { CursorPage } from '../../../shared/api/cursorPages'
import { NoticeApiError, type NoticeGateway, type NoticeQuery } from './noticeApi'

type PagingState<T> = { items: T[]; loading: boolean; loaded: boolean; hasNext: boolean; error: Error | null }
export type NoticeListPager<T> = ReturnType<typeof createNoticeListPager<T>>
export const NOTICE_FETCH_SIZE = 10
export const NOTICES_PER_PAGE = 5

export function createNoticePager(gateway: NoticeGateway, query: NoticeQuery) {
  return createNoticeListPager((cursor, signal) => gateway.list(query, cursor, signal), item => item.noticeId)
}

/** A list owns its cursors, including retries and late responses after the filters change. */
export function createNoticeListPager<T>(fetchPage: (cursor: string | null, signal: AbortSignal) => Promise<CursorPage<T>>, itemId: (item: T) => string) {
  let state: PagingState<T> = { items: [], loading: false, loaded: false, hasNext: true, error: null }
  let cursor: string | null = null
  let controller: AbortController | null = null
  let generation = 0
  const listeners = new Set<() => void>()
  const seenCursors = new Set<string>()
  const knownIds = new Set<string>()
  const publish = (next: PagingState<T>) => { state = next; listeners.forEach(listener => listener()) }
  return {
    getSnapshot: () => state,
    subscribe: (listener: () => void) => { listeners.add(listener); return () => { listeners.delete(listener) } },
    dispose: () => { generation++; controller?.abort(); controller = null; state = { ...state, loading: false } },
    async load() {
      if (state.loading || (state.loaded && !state.hasNext)) return
      const requestGeneration = generation
      controller = new AbortController()
      publish({ ...state, loading: true, error: null })
      try {
        const page = await fetchPage(cursor, controller.signal)
        if (requestGeneration !== generation) return
        if (page.hasNext && (!page.nextCursor || seenCursors.has(page.nextCursor))) throw new NoticeApiError(502, 'INVALID_CURSOR_PAGE')
        if (page.nextCursor) seenCursors.add(page.nextCursor)
        cursor = page.nextCursor
        const items = [...state.items]
        for (const item of page.items) {
          const id = itemId(item)
          if (!knownIds.has(id)) { items.push(item); knownIds.add(id) }
        }
        publish({ items, loading: false, loaded: true, hasNext: page.hasNext, error: null })
      } catch (error) {
        if (requestGeneration !== generation) return
        publish({ ...state, loading: false, error: error instanceof Error ? error : new NoticeApiError(0) })
      }
    },
  }
}
