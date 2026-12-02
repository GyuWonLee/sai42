import { api } from '../../../shared/api/httpClient'
import type { NoticeDeadline, NoticeState } from './noticeApi'

/*
 * 숨긴 공고(BE2 API 문서 11-06 2장, /users/me/hidden-notices). 개인 단위 · 사유 없음 · 같은 요청을 반복해도 결과가 같다.
 * 숨기면 홈 추천에서만 빠지고 전체 공고 목록 · 검색에는 그대로 나온다(홈 추천에서 빼는 일은 BE3 작업 중).
 * 권한: 지금 연결된 기업의 회원 · 관리자만(관리자 후보 · 승인 대기는 403)
 */
export type HiddenNoticeItem = {
  noticeId: string
  hiddenAt: string
  /** 지금 연결된 기업 문맥에서 볼 수 있는 공고인지 */
  accessible: boolean
  notice: {
    bidNoticeNumber: string | null; currentVersionId: string | null; title: string; cancelled: boolean
    organization?: string | null; status?: NoticeState | null; statusReason?: string | null; representativeDeadline?: NoticeDeadline | null
  } | null
}

const path = '/users/me/hidden-notices'

export const hideNotice = (noticeId: string) =>
  api<{ noticeId: string; companyId: string; hidden: boolean; hiddenAt: string; created: boolean }>('PUT', `${path}/${noticeId}`)
export const unhideNotice = (noticeId: string) =>
  api<{ noticeId: string; companyId: string; hidden: boolean; released: boolean }>('DELETE', `${path}/${noticeId}`)

/** 숨긴 공고 전부(한 번에 100건씩 끝까지 받는다) */
export async function listHiddenNotices(): Promise<HiddenNoticeItem[]> {
  const all: HiddenNoticeItem[] = []
  let cursor: string | null = null
  do {
    const query: string = `?size=100${cursor ? `&cursor=${encodeURIComponent(cursor)}` : ''}`
    const { data } = await api<{ items: HiddenNoticeItem[]; nextCursor: string | null; hasNext: boolean }>('GET', `${path}${query}`)
    all.push(...data.items)
    cursor = data.hasNext ? data.nextCursor : null
  } while (cursor)
  return all
}

/** 서버의 숨긴 공고 ID로 화면 상태를 맞춘다(로그인 · 새로고침 때). 회사에 연결되지 않은 계정은 403이라 그대로 둔다 */
export const syncHiddenNotices = (loadHidden: (ids: string[]) => void) =>
  listHiddenNotices().then((items) => loadHidden(items.map((i) => i.noticeId))).catch(() => undefined)

/** 서버 공고 ID인지(시연 공고는 'n1'처럼 n + 숫자). 시연 공고는 서버에 보내지 않고 이 브라우저에만 숨긴다 */
export const isServerNoticeId = (id: string) => !/^n\d+$/.test(id)
