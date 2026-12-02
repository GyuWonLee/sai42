import { NOTICES } from '../data/notices'
import type { LinkedPreNotices, OrderPlanDetail, OrderPlanSummary, PreSpecDetail, PreSpecSummary } from './preNoticeApi'

/*
 * 시연(dev:demo) 가짜 서버 · 사전규격 · 발주계획(NTC-009, 11-12). 서버와 같은 주소 · 응답 모양.
 * 예시 공고 중 사전규격 단계인 것은 전체 공고(입찰공고)에서 빼고 여기 사전규격으로 보낸다(서버도 둘을 따로 준다).
 * 성남시 챗봇(n1)은 발주계획 → 사전규격 → 본공고로 이어진 예시
 */
const at = (day: string, time = '09:00') => `${day}T${time}:00+09:00`

const SPECS: PreSpecDetail[] = [
  {
    summary: { kind: 'PRE_SPEC', id: 'ps-n1', registrationNo: null, title: '성남시 AI 민원 상담 챗봇 구축 사업', businessDivisionName: '용역', noticeAgencyName: '성남시', demandAgencyName: '성남시', assignedBudget: 300_000_000, receivedAt: at('2026-10-08'), opinionDeadlineAt: at('2026-10-14', '18:00'), registeredAt: at('2026-10-08'), changedAt: null, linkedNoticeIds: ['n1'] },
    referenceNo: null, softwareBusiness: true, noticeNoListRaw: null,
    attachments: [{ seq: 1, url: null, downloadStatus: 'DOWNLOADED' }, { seq: 2, url: null, downloadStatus: 'DOWNLOADED' }],
    notices: [{ noticeId: 'n1', noticeNo: NOTICES.find(n => n.id === 'n1')?.bidNoticeNumber || null, linkMethod: 'NOTICE_NO', verificationStatus: 'VERIFIED', linkedAt: at('2026-10-19') }],
  },
  ...NOTICES.filter(n => n.stage === '사전규격').map((n): PreSpecDetail => ({
    summary: { kind: 'PRE_SPEC', id: `ps-${n.id}`, registrationNo: n.bidNoticeNumber || null, title: n.title, businessDivisionName: '용역', noticeAgencyName: n.agency, demandAgencyName: n.agency, assignedBudget: Number.isFinite(n.budget) ? n.budget : null, receivedAt: at(n.posted), opinionDeadlineAt: n.deadline ? at(n.deadline, '18:00') : null, registeredAt: at(n.posted), changedAt: null, linkedNoticeIds: [] },
    referenceNo: null, softwareBusiness: true, noticeNoListRaw: null,
    attachments: n.files.map((_, i) => ({ seq: i + 1, url: null, downloadStatus: i === 1 ? 'PENDING' : 'DOWNLOADED' })),
    notices: [],
  })),
]

const plan = (id: string, businessName: string, demandAgencyName: string, planYear: number, planMonth: number, totalAmount: number, publishedAt: string, linked: string[] = [], specificationText: string | null = null): OrderPlanDetail => ({
  summary: { kind: 'ORDER_PLAN', id, planUnifiedNo: null, planSequence: null, businessName, businessDivisionName: '용역', businessTypeName: null, demandAgencyName, planYear, planMonth, procurementMethod: 'SELF', contractMethodName: '협상에 의한 계약', totalAmount, publishedAt: at(publishedAt), changedAt: null, noticePublished: linked.length > 0, hasAttachment: false, detailUrl: null, linkedNoticeIds: linked },
  specificationText, usageText: null, remarks: null, noticeNoListRaw: null, amounts: [], specItems: [], products: [],
  notices: linked.map(noticeId => ({ noticeId, noticeNo: null, linkMethod: 'NOTICE_NO', verificationStatus: 'VERIFIED', linkedAt: null })),
})
const PLANS: OrderPlanDetail[] = [
  plan('op-1', 'AI 기반 민원 분류 고도화', '경기도', 2026, 12, 600_000_000, '2026-09-30', [], '민원 분류 모델 재학습과 상담 이력 연계'),
  plan('op-2', '행정 문서 검색 서비스 고도화', '서울특별시', 2027, 1, 450_000_000, '2026-10-02'),
  plan('op-3', '상담 기록 요약 AI 도입', '국민건강보험공단', 2027, 2, 900_000_000, '2026-10-10'),
  plan('op-n1', '성남시 AI 민원 상담 챗봇 구축 사업', '성남시', 2026, 10, 300_000_000, '2026-06-15', ['n1'], '민원 상담 챗봇 구축 및 새올 민원 시스템 연계'),
]

const matches = (keyword: string | null, ...texts: (string | null)[]) => !keyword || texts.some(text => text?.includes(keyword))
const page = <T,>(items: T[]) => ({ items, nextCursor: null, hasNext: false })

/** 사전규격 단계 예시 공고인지(전체 공고 목록에서 뺄 때) */
export const isDemoPreSpecNotice = (stage: string) => stage === '사전규격'

/** 요청 하나. 사전규격 · 발주계획 주소가 아니면 undefined */
export function handlePreNoticeDemo(method: string, path: string, query: URLSearchParams): unknown {
  if (method !== 'GET') return undefined
  const keyword = query.get('keyword')?.trim() || null
  let m: RegExpMatchArray | null
  if (path === '/pre-notices/pre-specs') return page<PreSpecSummary>(SPECS.map(s => s.summary).filter(s => matches(keyword, s.title, s.noticeAgencyName, s.demandAgencyName)))
  if (path === '/pre-notices/order-plans') return page<OrderPlanSummary>(PLANS.map(p => p.summary).filter(p => matches(keyword, p.businessName, p.demandAgencyName)))
  if ((m = path.match(/^\/pre-notices\/pre-specs\/([^/]+)$/))) return SPECS.find(s => s.summary.id === decodeURIComponent(m![1]))
  if ((m = path.match(/^\/pre-notices\/order-plans\/([^/]+)$/))) return PLANS.find(p => p.summary.id === decodeURIComponent(m![1]))
  if ((m = path.match(/^\/notices\/([^/]+)\/pre-notices$/))) {
    const noticeId = decodeURIComponent(m[1])
    return { noticeId, preSpecs: SPECS.map(s => s.summary).filter(s => s.linkedNoticeIds.includes(noticeId)), orderPlans: PLANS.map(p => p.summary).filter(p => p.linkedNoticeIds.includes(noticeId)) } satisfies LinkedPreNotices
  }
  return undefined
}
