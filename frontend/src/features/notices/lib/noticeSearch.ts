import type { Notice, NoticeStatus } from '../data/notices'
import { fieldCode } from '../../company/data/businessFields'
import { daysLeft } from './noticeFormat'

const FIELD_WORDS: [RegExp, string][] = [
  [/챗봇|상담|질의응답|민원/, 'AI 챗봇·상담'],
  [/문서|검색|요약|법령/, '문서 인식·검색'],
  [/데이터|플랫폼/, '데이터 구축·라벨링'],
  [/트윈/, 'GIS·디지털 트윈'],
  [/영상|cctv/i, '영상 분석'],
]

/** Local list filtering also handles conditions carried by existing search links. */
export function filterNoticeQuery(notices: Notice[], query: string): Notice[] {
  const text = query.trim().replace(/공고\s*검색/g, '공고')
  if (!text || /^(전체\s*)?공고(?:\s*(찾기|보여\s*줘))?$/.test(text)) return [...notices]
  const literal = notices.filter(n => `${n.title} ${n.agency} ${n.tags.join(' ')}`.toLocaleLowerCase().includes(text.toLocaleLowerCase()))
  if (literal.length) return literal
  const tests: ((n: Notice) => boolean)[] = []
  const agencies = [...new Set(notices.map(n => n.agency))].filter(agency => text.includes(agency))
  if (agencies.length) tests.push(n => agencies.includes(n.agency))
  const fields = FIELD_WORDS.filter(([pattern]) => pattern.test(text)).map(([, field]) => field)
  if (fields.length) tests.push(n => n.tags.some(tag => fields.includes(tag)))
  if (/사전규격/.test(text)) tests.push(n => n.stage === '사전규격')
  else if (/본공고/.test(text)) tests.push(n => n.stage === '본공고')
  const span = text.match(/(\d+)\s*(주|일)/)
  const days = /일주일/.test(text) ? 7 : span ? Number(span[1]) * (span[2] === '주' ? 7 : 1) : null
  if (days && /넘게|이상|남은|여유/.test(text)) tests.push(n => n.deadline !== null && daysLeft(n.deadline) > days)
  else if (/이번\s*주|임박|급한/.test(text)) tests.push(n => daysLeft(n.deadline) >= 0 && daysLeft(n.deadline) <= 7)
  const min = text.match(/(\d+(?:\.\d+)?)\s*억\s*(이상|넘는|넘게|초과)/)
  const max = text.match(/(\d+(?:\.\d+)?)\s*억\s*(이하|미만|아래)/)
  if (min) tests.push(n => /초과|넘/.test(min[2]) ? n.budget > Number(min[1]) * 1e8 : n.budget >= Number(min[1]) * 1e8)
  if (max) tests.push(n => /미만|아래/.test(max[2]) ? n.budget < Number(max[1]) * 1e8 : n.budget <= Number(max[1]) * 1e8)
  if (/참여할 수|참여 가능|참여 가능한|입찰 가능|지원 가능|자격 충족|낼 수 있/.test(text)) tests.push(n => n.status === 'active' || n.status === 'conditional')
  if (!tests.length) {
    const words = text.toLocaleLowerCase().split(/\s+/)
    tests.push(n => words.every(word => `${n.title} ${n.agency} ${n.tags.join(' ')} ${n.summary}`.toLocaleLowerCase().includes(word)))
  }
  return notices.filter(n => tests.every(test => test(n)))
}

/*
 * 전체 공고 거르기(API 7.1): 공고 상태 · 관심 분야 코드 · 참가 가능 지역 · 서비스 범위 · 대표 마감일 범위.
 * 값이 비어 있으면 그 조건은 거르지 않는다(API도 미지정이면 전체). 분야는 코드(businessFields)로 주고받는다
 */
export type NoticeFilter = { status?: NoticeStatus; industry?: string; region?: string; scope?: NonNullable<Notice['serviceScope']>; from?: string; to?: string }

export const NOTICE_STATUS_LABEL: Record<NoticeStatus, string> = { OPEN: '진행 중', CLOSED: '마감', CANCELLED: '취소', UNKNOWN: '마감 미확정' }
export const SERVICE_SCOPE_LABEL: Record<NonNullable<Notice['serviceScope']>, string> = { IN: '서비스 범위 안', OUT: '서비스 범위 밖' }

/** 공고의 관심 분야 코드(화면 이름 → 코드). AI 분류 전이면 분야도 아직 없다 */
export const noticeIndustries = (n: Notice) => n.serviceScope === null ? [] : n.tags.map(fieldCode).filter((code): code is string => !!code)

/** 지역 칩(17개 시 · 도). API 7.1 region[]에 이름으로 보낼지 코드로 보낼지는 BE2 확인 전 */
export const REGIONS = ['서울', '경기', '인천', '강원', '대전', '충북', '충남', '세종', '광주', '전북', '전남', '부산', '울산', '대구', '경북', '경남', '제주'] as const

/** 전체 공고의 고정 조건(버튼 없음): 지금 낼 수 있는 공고(진행 중 + 마감 미확정, API 7.1 status[]) */
export const LIST_STATUSES: NoticeStatus[] = ['OPEN', 'UNKNOWN']

/*
 * 전체 공고 거르기(11-02 두 줄). 고정 조건 + 분야 · 지역 칩. 같은 줄은 OR, 줄끼리 AND, 비어 있으면 그 줄은 거르지 않는다.
 * · 범위: SW·AI 사업(scope 고정). 범위 밖으로 확인된 공고만 빼고 분류 전(null)은 남긴다
 * · 분야(industry[]): 고른 분야 중 하나라도 맞는 공고. 분류 전 공고는 분야가 없어 칩을 고르면 빠진다
 * · 지역(region[], 참가 가능 지역): 지역 제한이 없는 공고(전국)와 고른 지역 업체만 받는 공고. 지역 조건을 모르는 공고(null)는 칩을 고르면 빠진다
 * 구체적인 칩을 고르면 모르는 값은 빠지고, '전체'일 때만 보인다(줄마다 같은 규칙)
 */
export type ListFilter = { industries: string[]; regions: string[] }

export const passesListFilter = (n: Notice, f: ListFilter) =>
  LIST_STATUSES.includes(n.noticeStatus)
  && n.serviceScope !== 'OUT'
  && (!f.industries.length || noticeIndustries(n).some(code => f.industries.includes(code)))
  && (!f.regions.length || n.region === '전국' || (n.region !== null && f.regions.includes(n.region)))

export function filterNotices(notices: Notice[], f: NoticeFilter): Notice[] {
  return notices.filter(n =>
    (!f.status || n.noticeStatus === f.status)
    && (!f.industry || noticeIndustries(n).includes(f.industry))
    && (!f.region || n.region === f.region)
    && (!f.scope || n.serviceScope === f.scope)
    // 마감일 범위를 고르면 마감 미확정 공고는 범위 안인지 알 수 없어 뺀다. 범위를 안 고르면 함께 나온다(API 7.1)
    && (!f.from || (n.deadline !== null && n.deadline >= f.from))
    && (!f.to || (n.deadline !== null && n.deadline <= f.to)))
}
