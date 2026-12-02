import assert from 'node:assert/strict'
import test from 'node:test'
import shapes from './fixtures/backendShapes.json' with { type: 'json' }
// 분석 흉내가 브라우저 타이머를 쓴다(node에는 window가 없다)
Object.assign(globalThis, { window: globalThis })
import { handleNoticeDemo } from '../src/features/notices/api/demoNoticeServer'
import { handleOperatorDemo } from '../src/features/admin/api/demoOperatorServer'
import { createReviewPreview } from '../src/features/notices/data/noticeReviewPreview'

/*
 * 가짜 서버(dev:demo) 응답이 실제 백엔드 응답과 같은 모양인지(11-12). 기준은 백엔드 응답 DTO의 칸 이름(fixtures/backendShapes.json).
 * - 가짜 서버가 백엔드에 없는 칸을 지어내면 실패(시연에만 보이는 값이 생긴다)
 * - 백엔드가 늘 주는 칸을 가짜 서버가 빼먹으면 실패(서버에서만 보이는 값이 생긴다). nonNull DTO는 값이 없을 때 빠질 수 있어 빠짐은 허용
 */
type Shape = { keys: string[]; nonNull?: boolean }
const SHAPES = shapes as unknown as Record<string, Shape>

function sameShape(name: string, value: unknown) {
  assert.ok(value && typeof value === 'object', `${name}: 응답이 객체가 아님`)
  const shape = SHAPES[name]
  const got = Object.keys(value as object)
  const extra = got.filter(key => !shape.keys.includes(key))
  const missing = shape.nonNull ? [] : shape.keys.filter(key => !got.includes(key))
  assert.deepEqual({ name, extra, missing }, { name, extra: [], missing: [] })
}

const get = (path: string, body: Record<string, unknown> = {}, method = 'GET') => handleNoticeDemo(method, path, body) as Record<string, unknown>
const op = (path: string, query = '', method = 'GET', body: Record<string, unknown> = {}) => handleOperatorDemo(method, path, body, new URLSearchParams(query)) as Record<string, unknown>

test('추천 목록(8.1) 응답 모양', () => {
  const page = get('/companies/demo/recommendations')
  sameShape('RecommendationPage', page)
  sameShape('RecommendationAnalysisState', page.analysisState)
  const card = (page.items as Record<string, unknown>[])[0]
  sameShape('RecommendationCard', card)
  sameShape('RecommendationScore', card.score)
  if (card.eligibilitySummary) sameShape('EligibilitySummary', card.eligibilitySummary)
})

test('분석 결과(8.2) · 요약 · 분석 요청 · 작업 상태 응답 모양', () => {
  const detail = get('/companies/demo/notices/n1/analysis')
  sameShape('AnalysisDetail', detail)
  const conditions = detail.eligibilityConditions as Record<string, unknown>[] | undefined
  if (conditions?.length) sameShape('EligibilityCondition', conditions[0])
  const grouped = createReviewPreview('review-groups', 'unit', 'version')
  sameShape('AnalysisDetail', grouped)
  for (const group of grouped.eligibilityGroups!) sameShape('EligibilityGroup', group)
  for (const leaf of grouped.eligibilityConditions!) sameShape('EligibilityCondition', leaf)
  const summaries = get('/companies/demo/notice-analysis-summaries/batch', { noticeIds: ['n1', 'n2'] }, 'POST') as unknown as Record<string, unknown>[]
  sameShape('AnalysisSummary', summaries[0])
  sameShape('AnalysisJobAccepted', get('/companies/demo/notices/n2/analysis-jobs', {}, 'POST'))
  sameShape('AnalysisJobStatus', get('/companies/demo/analysis-jobs/job-n2'))
})

test('숨긴 공고 · 읽음 상태 응답 모양', () => {
  sameShape('ReadState', get('/notices/n1/read-state'))
  const hidden = get('/users/me/hidden-notices') as { items: Record<string, unknown>[] }
  assert.ok(Array.isArray(hidden.items))
})

test('운영자 응답 모양', () => {
  sameShape('OperatorSummary', op('/operator/summary'))
  const items = (op('/operator/affiliation-verifications', 'status=OPERATOR_REVIEW_PENDING&requestType=AFFILIATION').items as Record<string, unknown>[])
  sameShape('OperatorListItem', items[0])
  const detail = op(`/operator/affiliation-verifications/${items[0].verificationId}`)
  sameShape('OperatorDetail', detail)
  sameShape('OperatorDocument', (detail.documents as Record<string, unknown>[])[0])
  sameShape('OperatorCompany', (op('/operator/companies').items as Record<string, unknown>[])[0])
})
