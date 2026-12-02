import { NOTICES } from './notices'
import { NoticeApiError, type NoticeApiDetail, type NoticeGateway, type NoticeRestriction } from '../api/noticeApi'

/** Synthetic conditions for layout/contract checks only. Not qualification results. */
const RESTRICTION_EXAMPLES: NoticeRestriction[] = [
  { type: 'LICENSE', groupId: 'license/1', operatorWithinGroup: 'OR', reviewRequired: false, apiOperation: 'getBidPblancListInfoLicenseLimit', items: [
    { limitNo: '1', name: '소프트웨어사업자(컴퓨터관련서비스사업)', code: '1468', raw: '소프트웨어사업자(컴퓨터관련서비스사업)/1468', parseStatus: 'SUCCEEDED' },
    { limitNo: '1', name: '정보통신공사업', code: '0036', raw: '정보통신공사업/0036', parseStatus: 'SUCCEEDED' },
  ] },
  { type: 'REGION', groupId: 'region', operatorWithinGroup: 'OR', reviewRequired: false, apiOperation: 'getBidPblancListInfoPrtcptPsblRgn', items: [
    { limitNo: null, name: '서울특별시', code: null, raw: '서울특별시', parseStatus: 'SUCCEEDED' },
    { limitNo: null, name: '경기도', code: null, raw: '경기도', parseStatus: 'SUCCEEDED' },
  ] },
]

function restrictionExamples(scenario: string): NoticeRestriction[] {
  if (scenario === 'restrictions') return RESTRICTION_EXAMPLES
  if (scenario === 'restrictions-review') return [
    RESTRICTION_EXAMPLES[0],
    { type: 'LICENSE', groupId: 'license/UNKNOWN', operatorWithinGroup: 'OR', reviewRequired: true, apiOperation: 'getBidPblancListInfoLicenseLimit', items: [
      { limitNo: '2', name: null, code: null, raw: '관련 업종 등록 및 공동수급 시 적용 조건은 공고문 참조', parseStatus: 'FAILED' },
    ] },
    RESTRICTION_EXAMPLES[1],
  ]
  return []
}

/** Development-only, explicitly labelled contract examples. Never a network-error fallback. */
export function createNoticePreview(scenario = ''): NoticeGateway {
  const review = scenario.startsWith('review-')
  const showFields = review || scenario === 'fields' || scenario === 'restrictions' || scenario === 'restrictions-review'
  const examples: NoticeApiDetail[] = NOTICES.slice(0, 13).map((notice, index) => ({
    noticeId: `00000000-0000-4000-8000-${String(index + 1).padStart(12, '0')}`,
    bidNoticeNumber: review ? 'R26EXAMPLE001' : notice.bidNoticeNumber,
    currentVersionId: `10000000-0000-4000-8000-${String(index + 1).padStart(12, '0')}`,
    currentOrder: notice.order,
    title: review ? '법령 문서 지능형 검색 시스템 고도화' : notice.title,
    organization: review ? '법제처' : index === 3 ? null : notice.agency,
    status: review ? 'OPEN' : index === 5 ? 'CANCELLED' : 'UNKNOWN',
    statusReason: review || index === 5 ? null : 'DEADLINE_UNDETERMINED',
    amount: review ? { value: 980000000, currency: 'KRW' } : index === 2 ? null : { value: notice.budget, currency: showFields ? 'KRW' : null },
    representativeDeadline: review ? { type: 'APPLICATION', at: '2026-11-24T09:00:00Z', provisional: true } : null,
    corrected: null,
    oneLineSummary: null,
    basicSummary: scenario === 'review-no-tasks' ? null : review ? { purpose: '법령과 해석 사례를 문장으로 검색하고, 답변의 근거까지 함께 확인하는 시스템을 만듭니다.', majorTasks: ['자연어 기반 법령 검색·질의응답', '기존 업무 시스템과 API 연계', '시범 운영 및 유지관리'], contractMethod: '제한경쟁', submissionMethod: '전자제출' } : showFields ? { purpose: notice.outline.purpose, majorTasks: notice.outline.scope, contractMethod: '제한경쟁', submissionMethod: '전자제출' } : null,
    baseAmounts: review ? [{ classificationNo: '1', amount: { value: 970000000, currency: 'KRW' }, raw: '970000000', openedAt: '2026-11-17T00:00:00Z', reservePriceRange: { minRate: -2, maxRate: 2 } }] : [],
    schedules: review ? [
      { itemId: 'example-begin', type: 'BID_SUBMISSION', role: 'NON_CANDIDATE', sourceField: 'bidBeginDt', startsAt: '2026-11-17T00:00:00Z', endsAt: null, required: false, raw: '2026/11/17 09:00', interpretationStatus: 'SUCCEEDED' },
      { itemId: 'example-deadline', type: 'APPLICATION', role: 'DEADLINE_CANDIDATE', sourceField: 'bidClseDt', startsAt: null, endsAt: '2026-11-24T09:00:00Z', required: true, raw: '2026/11/24 18:00', interpretationStatus: 'SUCCEEDED' },
      { itemId: 'example-opening', type: 'OTHER', role: 'NON_CANDIDATE', sourceField: 'opengDt', startsAt: '2026-11-25T02:00:00Z', endsAt: null, required: false, raw: '2026/11/25 11:00', interpretationStatus: 'SUCCEEDED' },
    ] : [], restrictions: review ? [RESTRICTION_EXAMPLES[0]] : restrictionExamples(scenario),
    jointContract: review ? { available: true, methodName: '공동이행방식', agreementCloseAt: '2026/11/23 18:00', agreementReceiptMethod: '전자접수', memberCount: '3', memberRegionLimited: 'N', dutyRegions: [], regionDutyRate: null } : {}, originalUrl: null,
    applicationUnits: review ? [{ applicationUnitId: `20000000-0000-4000-8000-${String(index + 1).padStart(12, '0')}`, currentVersionId: `21000000-0000-4000-8000-${String(index + 1).padStart(12, '0')}`, currentOrder: '001', sourceUnitKey: '1', title: '문서 검색 시스템 구축', cancelled: false }] : scenario === 'units' ? [
      { applicationUnitId: `20000000-0000-4000-8000-${String(index + 1).padStart(12, '0')}`, currentVersionId: 'unit-revision-1', currentOrder: '000', sourceUnitKey: '1', title: `${notice.title} · 1분류`, cancelled: false },
      { applicationUnitId: `30000000-0000-4000-8000-${String(index + 1).padStart(12, '0')}`, currentVersionId: 'unit-revision-2', currentOrder: '000', sourceUnitKey: '2', title: `${notice.title} · 2분류`, cancelled: true },
    ] : [],
    updatedAt: '2026-11-05T01:00:00Z',
  }))
  return {
    async list(query, cursor, signal) {
      signal?.throwIfAborted()
      if (scenario === 'error') throw new NoticeApiError(503)
      if (scenario === 'unauthorized') throw new NoticeApiError(401)
      if (scenario === 'empty') return { items: [], nextCursor: null, hasNext: false }
      const sort = query.sort ?? 'PUBLISHED_DESC'
      const [cursorSort, position = '0'] = cursor?.split(':') ?? [sort, '0']
      if (cursorSort !== sort) throw new NoticeApiError(422)
      const keyword = query.keyword?.trim().toLocaleLowerCase() ?? ''
      const statuses = Array.isArray(query.status) ? query.status : query.status ? [query.status] : []
      const items = (review ? examples.slice(0, 1) : examples).filter(item => (!statuses.length || statuses.includes(item.status)) && `${item.title} ${item.organization ?? ''}`.toLocaleLowerCase().includes(keyword))
        .sort((a, b) => sort === 'AMOUNT_DESC' ? (a.amount === null ? b.amount === null ? 0 : 1 : b.amount === null ? -1 : b.amount.value - a.amount.value) || a.noticeId.localeCompare(b.noticeId) : a.noticeId.localeCompare(b.noticeId))
      const start = Number(position)
      const next = start + (query.size ?? 20)
      return { items: items.slice(start, next), nextCursor: next < items.length ? `${sort}:${next}` : null, hasNext: next < items.length }
    },
    async detail(id, signal) {
      signal?.throwIfAborted()
      if (scenario === 'error') throw new NoticeApiError(503)
      if (scenario === 'unauthorized') throw new NoticeApiError(401)
      if (scenario === 'unfinalized') throw new NoticeApiError(409)
      const item = examples.find(item => item.noticeId === id)
      if (!item) throw new NoticeApiError(404)
      return item
    },
  }
}
