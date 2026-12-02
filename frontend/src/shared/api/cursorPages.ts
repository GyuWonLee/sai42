import { api, ApiError } from './httpClient'

export type CursorPage<T> = { items: T[]; nextCursor: string | null; hasNext: boolean }

/** Read every page without treating a partial list as the complete personal state. */
export async function allPages<T>(path: string, signal?: AbortSignal, fetcher?: typeof fetch): Promise<T[]> {
  const items: T[] = []
  const seen = new Set<string>()
  let cursor: string | null = null
  do {
    const query = new URLSearchParams({ size: '100' })
    if (cursor) query.set('cursor', cursor)
    const { data } = await api<CursorPage<T>>('GET', `${path}?${query}`, { signal, fetcher })
    items.push(...data.items)
    if (!data.hasNext) break
    if (!data.nextCursor || seen.has(data.nextCursor)) throw new ApiError(502, 'INVALID_CURSOR', '목록을 끝까지 불러오지 못했습니다. 다시 시도해 주세요.')
    cursor = data.nextCursor
    seen.add(cursor)
  } while (cursor)
  return items
}
