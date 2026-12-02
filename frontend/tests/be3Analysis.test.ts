import assert from 'node:assert/strict'
import test from 'node:test'
import type { api } from '../src/shared/api/httpClient'
import { createNoticeAnalysisApi, type AnalysisChangeEvent, type AnalysisEvaluationItem, type RecommendationCard } from '../src/features/notices/api/noticeAnalysisApi'
import { evidenceSourcesText, groupEvaluationItems, lastGroupChange } from '../src/features/notices/lib/analysisEvidence'
import { recommendationNotice } from '../src/features/home/lib/serverRecommendations'
import { NOTICES, type Notice } from '../src/features/notices/data/notices'
import { noticeDetailPath } from '../src/features/notices/lib/noticeDetailPath'
import { noticeAnalysisTarget } from '../src/features/notices/lib/noticeAnalysisState'
import { recommendationGroup, visibleHomeNotices } from '../src/features/notices/lib/recommendations'
import { fitScore } from '../src/features/notices/lib/fitScore'

test('BE3 경로: 추천 목록 · 변경 이력 · 분석 요청 · 작업 상태', async () => {
  const calls: string[] = []
  const request: typeof api = async <T>(method: Parameters<typeof api>[0], path: string) => {
    calls.push(`${method} ${path}`)
    return { data: (path.includes('/analysis/changes') ? { items: [], nextCursor: null, hasNext: false } : {}) as T, warnings: [] }
  }
  const client = createNoticeAnalysisApi(request)
  await client.recommendations('c1', { cursor: 'x', size: 100 })
  await client.changes('c1', 'n1')
  await client.request('c1', 'n1')
  await client.job('c1', 'j1')
  assert.deepEqual(calls, [
    'GET /companies/c1/recommendations?size=100&cursor=x',
    'GET /companies/c1/notices/n1/analysis/changes?size=20',
    'POST /companies/c1/notices/n1/analysis-jobs',
    'GET /companies/c1/analysis-jobs/j1',
  ])
})

const item = (id: string, extra: Partial<AnalysisEvaluationItem>): AnalysisEvaluationItem => ({ evaluationCriterionId: id, preparationStatus: 'READY', reason: '설명', ...extra })

test('공고 하나를 숨기면 추천의 두 신청 단위와 관심 분야의 공고가 함께 빠지고 해제하면 돌아온다', () => {
  const open: Notice = { ...NOTICES[0], id: 'announcement', noticeStatus: 'OPEN' }
  const cards: Notice[] = [
    { ...open, id: 'unit-a', parentNoticeId: open.id },
    { ...open, id: 'unit-b', parentNoticeId: open.id, noticeStatus: 'UNKNOWN' },
    open,
    { ...open, id: 'unit-c', parentNoticeId: 'other-announcement' },
    { ...open, id: 'closed', noticeStatus: 'CLOSED' },
  ]
  const ids = (hidden: Record<string, string>) => visibleHomeNotices(cards, hidden).map(n => n.id)
  assert.deepEqual(ids({ announcement: '' }), ['unit-c'])
  assert.deepEqual(ids({}), ['unit-a', 'unit-b', 'announcement', 'unit-c'])
})

test('평가 항목: 상위 항목은 묶음 제목, 합계는 leaf만, 배점이 빠지면 이상', () => {
  const { groups, total, incomplete } = groupEvaluationItems([
    item('p', { title: '기술평가', points: 80, leaf: false }),
    item('a', { title: 'A', points: 20, leaf: true, parentCriterionId: 'p' }),
    item('b', { title: null, points: null, leaf: true, parentCriterionId: 'p' }),
    item('c', { title: '가격', points: 20, leaf: true }),
  ])
  assert.equal(groups.length, 2)
  assert.equal(groups[0].head?.title, '기술평가')
  assert.deepEqual(groups[0].items.map(i => i.evaluationCriterionId), ['a', 'b'])
  assert.equal(groups[0].sum, 20)
  assert.equal(groups[0].incomplete, true)
  assert.equal(groups[1].head, null)
  assert.equal(total, 40)
  assert.equal(incomplete, true)
})

test('근거 출처: 빈 배열이면 숨김, 있으면 출처와 기준일', () => {
  assert.equal(evidenceSourcesText([]), null)
  assert.equal(evidenceSourcesText([{ sourceKind: 'PUBLIC_SOURCE', sourceCode: 'G2B_CONTRACT', basisDate: '2026-10-20' }]), '나라장터 계약·낙찰 정보 · 2026년 10월 20일 기준')
  assert.equal(evidenceSourcesText([{ sourceKind: 'MEMBER_INPUT', sourceCode: null, basisDate: null }]), '회사 직접 입력')
})

test('변경 이력: 그룹이 바뀐 가장 최근 게시만', () => {
  const pub = (id: string, before: string | null, after: string, changeType = 'REPLACE'): AnalysisChangeEvent => ({
    eventId: id, eventType: 'ANALYSIS_PUBLISHED', occurredAt: '2026-11-10T03:00:00Z', trigger: 'COMPANY_PROFILE_CHANGED',
    publication: { changeType, before: before ? { analysisId: 'a', analysisVersion: 1, recommendationGroup: before, eligibilityStatus: null, taskFit: null, versions: { noticeVersionId: null, noticeVersionNo: null, companyProfileVersion: null } } : null,
      after: { analysisId: 'b', analysisVersion: 2, recommendationGroup: after, eligibilityStatus: null, taskFit: null, versions: { noticeVersionId: null, noticeVersionNo: null, companyProfileVersion: null } } },
  })
  assert.equal(lastGroupChange([pub('1', 'FIT_REVIEW', 'FIT_REVIEW'), pub('2', null, 'FIT_REVIEW', 'INITIAL')]), null)
  assert.deepEqual(lastGroupChange([pub('1', 'FIT_REVIEW', 'PRIORITY_REVIEW')]), { before: 'FIT_REVIEW', after: 'PRIORITY_REVIEW', at: '2026-11-10T03:00:00Z', trigger: '회사 정보 변경' })
})

test('추천 카드는 서버가 준 총점과 그룹 · 추정금액 · 충족 수 · 유사 실적 수를 표시한다', () => {
  const card: RecommendationCard = {
    recommendationId: 'r', noticeId: 'n', parentNoticeId: null, noticeVersionId: 'v', title: '공고', organization: '기관', group: 'FIT_REVIEW',
    eligibilityStatus: 'SATISFIED', taskFit: 'MEDIUM', representativeReason: '이유', needsCompanyInput: false, needsSourceReview: false,
    representativeDeadline: { type: 'BID_SUBMISSION', at: '2026-11-20T09:00:00Z' }, jobStatus: 'SUCCEEDED', currentValidity: 'CURRENT',
    dataBasis: 'COMPANY_SHARED', analysisVersion: 1, pendingNoticeCorrection: null, score: { official: 92, bonus: 15, total: 107 },
    amount: null, eligibilitySummary: { satisfied: 3, total: 4 }, relatedProjectCount: null,
  }
  const n = recommendationNotice(card)
  assert.equal(noticeDetailPath(n), '/notices/n')
  const recommended = recommendationNotice({ ...card, noticeId: 'second-unit', parentNoticeId: 'announcement' })
  assert.equal(recommended.id, 'second-unit')
  const link = new URL(noticeDetailPath(recommended, 'restrictions'), 'https://example.test')
  assert.equal(link.pathname, '/notices/announcement')
  assert.equal(link.searchParams.get('tab'), 'restrictions')
  const units = ['first-unit', 'second-unit'].map(id => ({
    applicationUnitId: id, currentVersionId: id + '-version', currentOrder: null, sourceUnitKey: null, title: null, cancelled: false,
  }))
  const detail = { noticeId: 'announcement', currentVersionId: 'v', applicationUnits: units }
  assert.deepEqual(noticeAnalysisTarget(detail, link.searchParams.get('unit') ?? ''), { noticeId: recommended.id, versionId: 'second-unit-version' })
  assert.equal(noticeAnalysisTarget(detail, 'other-notice-unit'), null)
  assert.equal(recommendationGroup(n), 'FIT_REVIEW')
  assert.equal(fitScore(n).total, 107)
  assert.equal(recommendationNotice({ ...card, score: null }).server?.score, null)
  assert.equal(n.deadline, '2026-11-20')
  assert.ok(Number.isNaN(n.budget))
  assert.deepEqual(n.server?.eligibility, { satisfied: 3, total: 4 })
  assert.equal(n.server?.relatedProjects, null)
  const withAmount = recommendationNotice({ ...card, amount: { value: 300_000_000, currency: 'KRW' }, relatedProjectCount: 0 })
  assert.equal(withAmount.budget, 300_000_000)
  assert.equal(withAmount.server?.relatedProjects, 0)
  assert.equal(recommendationGroup(recommendationNotice({ ...card, group: 'EXCLUDED_TASK_FIT' })), 'EXCLUDED')
})
