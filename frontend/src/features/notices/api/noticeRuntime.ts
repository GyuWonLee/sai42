import { NoticeApiError, noticeQueryString, type NoticeGateway, type NoticePage, type NoticeApiDetail } from './noticeApi'
import { api, ApiError, setAccessToken } from '../../../shared/api/httpClient'

// Authentication integration supplies the access JWT here. It is never persisted.
// 토큰은 공통 호출(lib/api)과 같은 자리를 쓴다. 가입 · 로그인에서 받은 토큰으로 공고도 조회한다
export function setNoticeAccessToken(token: string | null) { setAccessToken(token) }
async function liveGet<T>(path: string, signal?: AbortSignal): Promise<T> {
  try { return (await api<T>('GET', path, { signal })).data }
  catch (error) {
    if (error instanceof ApiError) throw new NoticeApiError(error.status, error.code)
    throw error
  }
}
export const liveNotices: NoticeGateway = {
  list: (query, cursor, signal) => liveGet<NoticePage>(`/notices?${noticeQueryString(query, cursor)}`, signal),
  detail: (noticeId, signal) => liveGet<NoticeApiDetail>(`/notices/${encodeURIComponent(noticeId)}`, signal),
}

export function isNoticeApiPreview(params: URLSearchParams) {
  return import.meta.env.DEV && params.get('dev') === 'notice-api'
}

export function previewNoticeGateway(scenario: string): NoticeGateway {
  const get = () => import('../data/noticeApiPreview').then(module => module.createNoticePreview(scenario))
  let gateway: ReturnType<typeof get> | null = null
  const load = () => gateway ??= get()
  return {
    list: async (...args) => (await load()).list(...args),
    detail: async (...args) => (await load()).detail(...args),
  }
}

export function noticePageHref(path: string, params: URLSearchParams) {
  if (!isNoticeApiPreview(params)) return path
  const query = new URLSearchParams({ dev: 'notice-api' })
  if (params.has('scenario')) query.set('scenario', params.get('scenario')!)
  return `${path}?${query}`
}
