import { useEffect, useState } from 'react'
import { useStore } from '../../../app/store'
import { fieldCode } from '../../company/data/businessFields'
import { liveNotices } from '../../notices/api/noticeRuntime'
import type { NoticeListItem } from '../../notices/api/noticeApi'
import { DEMO_MODE } from '../../../shared/api/httpClient'
import { EXTRA_PENDING } from '../../company/data/company'
import type { Notice } from '../../notices/data/notices'
import { daysLeft } from '../../notices/lib/noticeFormat'
import { withRecommendationFacts } from '../../notices/lib/recommendationFacts'

/*
 * 홈의 데이터 출처 중 아직 API가 없는 것(11-11). 화면은 이 함수만 부르고 시연 · 서버를 묻지 않는다.
 * - 할 일(먼저 채울 정보): BE3 필요 정보 API 제작 중. 그 전까지 예시 저장소의 공고(서버 회원은 빈 목록)로 계산
 * - 관심 분야 공고: 서버는 공고 목록 API(7.1)의 industry 필터(11-13 BE2 권고: 그룹 · 세부 코드 맞춤을 서버가 한다). 시연은 예시 공고
 * API가 생기면 이 파일에서 API 호출로 바꾼다
 */

/** 할 일 계산에 쓸 공고. 예시 저장소의 공고(서버 회원이면 저장소가 빈 목록을 준다) */
export function useTodoNotices(): Notice[] {
  const { notices, hidden } = useStore()
  // 11-12: 사전규격 단계 예시는 공고가 아니라 사전규격 탭에 있다(서버 추천에도 들어가지 않음)
  return notices.filter(n => n.stage !== '사전규격' && !(n.id in hidden) && (n.noticeStatus === 'OPEN' || n.noticeStatus === 'UNKNOWN'))
}

/** 예시 회사의 기타 질문(GS · CSAP 등). 답을 받을 API가 없어 시연에서만 묻는다 */
export const exampleCompanyQuestions = () => DEMO_MODE ? EXTRA_PENDING : []

/**
 * 관심 분야 공고(마감 가까운 순). 시연은 고른 분야마다 정해 둔 개수(5 · 1 · 0 · 3 · 2건)가 되도록 다른 예시 공고를 분야만 바꿔 채운다(11-09).
 * 채우는 공고는 분야끼리 겹치지 않게 차례로 뽑는다
 */
export function useInterestNotices(interests: string[], analysed: Notice[] = []): Notice[] {
  const pool = useTodoNotices()
  const server = useServerInterestNotices(DEMO_MODE ? [] : interests, analysed)
  if (!DEMO_MODE) return server
  const fieldOf = (n: Notice) => interests.find(f => n.tags.includes(f)) ?? ''
  const real = pool.filter(n => n.tags.some(t => interests.includes(t)))
  const byDeadline = (a: Notice, b: Notice) => daysLeft(a.deadline) - daysLeft(b.deadline)
  if (!DEMO_MODE) return [...real].sort(byDeadline).map(n => withRecommendationFacts(n))
  const COUNTS = [5, 1, 0, 3, 2]
  const rest = pool.filter(n => !real.includes(n))
  let cursor = 0
  return interests.flatMap((field, index) => {
    const want = COUNTS[index % COUNTS.length]
    const own = real.filter(n => fieldOf(n) === field).slice(0, want)
    const pad = rest.slice(cursor, cursor + Math.max(0, want - own.length)).map(n => ({ ...n, tags: [field] }))
    cursor += pad.length
    return [...own, ...pad]
  }).sort(byDeadline).map(n => withRecommendationFacts(n))
}

const kstDate = (iso: string) => new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Seoul' }).format(new Date(iso))

/** 7.1 목록 항목을 홈 카드용 공고로. 판정 값은 없다(분석 전) */
function listNotice(item: NoticeListItem, tags: string[]): Notice {
  return {
    id: item.noticeId, title: item.title ?? '공고명 확인 필요', summary: item.oneLineSummary?.noticeVersionId === item.currentVersionId ? item.oneLineSummary.text : '',
    agency: item.organization ?? '', budget: item.amount && Number.isFinite(item.amount.value) ? item.amount.value : Number.NaN,
    stage: '본공고', posted: item.publishedAt ? kstDate(item.publishedAt) : '', deadline: item.representativeDeadline ? kstDate(item.representativeDeadline.at) : null,
    status: 'check', reason: '', why: '', pitch: '', fix: '', tags, recordIds: [],
    contract: '', joint: '', period: '', quals: [], tasks: [], evals: [],
    outline: { purpose: '', scope: [], skills: [] }, files: [], doc: '', history: [],
    bidNoticeNumber: item.bidNoticeNumber ?? '', order: item.currentOrder ?? '', noticeStatus: item.status, region: null, serviceScope: 'IN',
    awaitingAnalysis: true,
  } as Notice
}

/**
 * 서버 관심 분야 공고: 관심 분야마다 7.1을 industry=코드 · 진행 중과 마감 미확정(OPEN · UNKNOWN)으로 부른다(분야별 건수를 서버 규칙 그대로 세려고 분야마다 따로).
 * 여러 분야에 걸린 공고는 한 장으로 합치고 분야 이름을 모두 tags에 둔다. 분류 전 공고는 서버가 빼서 보낸다(BE2 11-13).
 * 이미 분석된 공고(8.1)는 그 판정을 그대로 쓰고, 나머지는 '분석 전'
 */
function useServerInterestNotices(interests: string[], analysed: Notice[]): Notice[] {
  const key = interests.join('|')
  const [found, setFound] = useState<{ key: string; items: { item: NoticeListItem; fields: string[] }[] } | null>(null)
  useEffect(() => {
    const fields = key ? key.split('|') : []
    if (!fields.length) return
    const controller = new AbortController()
    ;(async () => {
      const byId = new Map<string, { item: NoticeListItem; fields: string[] }>()
      for (const field of fields) {
        const code = fieldCode(field)
        if (!code) continue
        // 분야 하나가 실패해도 나머지 분야는 보여 준다(11-13 BE2 리뷰 P3). 실패한 분야는 건너뛴다
        try {
          let cursor: string | null = null
          for (let page = 0; page < 5; page++) {
            // 마감 미확정(UNKNOWN) 공고도 넣는다(11-13 사용자 결정). 정렬은 마감 가까운 순, 마감 없는 공고는 뒤
            const result = await liveNotices.list({ industry: code, status: ['OPEN', 'UNKNOWN'], sort: 'DEADLINE_ASC', size: 100 }, cursor, controller.signal)
            for (const item of result.items) {
              const entry = byId.get(item.noticeId)
              if (entry) { if (!entry.fields.includes(field)) entry.fields.push(field) } else byId.set(item.noticeId, { item, fields: [field] })
            }
            if (!result.hasNext || !result.nextCursor) break
            cursor = result.nextCursor
          }
        } catch {
          if (controller.signal.aborted) return
        }
      }
      if (!controller.signal.aborted) setFound({ key, items: [...byId.values()] })
    })().catch(() => { if (!controller.signal.aborted) setFound({ key, items: [] }) })
    return () => controller.abort()
  }, [key])
  if (!found || found.key !== key) return []
  // 마감 없는 공고(Infinity)끼리 빼면 NaN이 되어 정렬이 흔들린다. 같으면 0
  const byDeadline = (a: Notice, b: Notice) => { const x = daysLeft(a.deadline), y = daysLeft(b.deadline); return x === y ? 0 : x - y }
  return found.items.map(({ item, fields }) => {
    const judged = analysed.find(n => n.id === item.noticeId)
    return judged ? { ...judged, tags: fields } : listNotice(item, fields)
  }).sort(byDeadline)
}
