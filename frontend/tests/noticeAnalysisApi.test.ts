import assert from 'node:assert/strict'
import test from 'node:test'
import { api, ApiError } from '../src/shared/api/httpClient'
import { createNoticeAnalysisApi } from '../src/features/notices/api/noticeAnalysisApi'
import { noticeAnalysisState, noticeAnalysisTarget } from '../src/features/notices/lib/noticeAnalysisState'

test('분석 상세의 최소 NO_RESULT 응답은 정상 분석 전이며 판정·점수를 만들지 않는다', async () => {
  const calls: { method: string; path: string }[] = []
  const response = { noticeId: 'unit-1', currentValidity: 'NO_RESULT', jobStatus: 'NOT_REQUESTED', analysisRequestable: true }
  const request: typeof api = async <T>(method: Parameters<typeof api>[0], path: string) => {
    calls.push({ method, path }); return { data: response as T, warnings: [] }
  }
  const result = await createNoticeAnalysisApi(request).detail('company/1', 'unit-1')
  assert.deepEqual(calls, [{ method: 'GET', path: '/companies/company%2F1/notices/unit-1/analysis' }])
  assert.deepEqual(result, response)
  assert.deepEqual(noticeAnalysisState(result), { kind: 'before', label: '분석 전' })
  assert.ok(!('score' in result) && !('eligibilityConditions' in result) && !('recommendation' in result))
})

test('결과가 없더라도 진행·실패 상태는 분석 전으로 덮지 않으며 기존 결과도 보존한다', () => {
  assert.equal(noticeAnalysisState({ currentValidity: 'NO_RESULT', jobStatus: 'PROCESSING' }).label, '분석 중')
  assert.equal(noticeAnalysisState({ currentValidity: 'NO_RESULT', jobStatus: 'QUEUED' }).kind, 'processing')
  assert.equal(noticeAnalysisState({ currentValidity: 'NO_RESULT', jobStatus: 'QUEUED' }).label, '분석 대기 중')
  assert.equal(noticeAnalysisState({ currentValidity: 'CURRENT', jobStatus: 'QUEUED' }).label, '다시 분석 대기')
  assert.equal(noticeAnalysisState({ currentValidity: 'CURRENT', jobStatus: 'PROCESSING' }).label, '다시 분석 중')
  assert.equal(noticeAnalysisState({ currentValidity: 'NO_RESULT', jobStatus: 'FAILED' }).kind, 'failed')
  assert.equal(noticeAnalysisState({ currentValidity: 'CURRENT', jobStatus: 'FAILED' }).kind, 'ready')
  assert.equal(noticeAnalysisState({ currentValidity: 'INVALIDATED', jobStatus: 'SUCCEEDED' }).kind, 'invalid')
})

test('분석 요약은 POST batch의 실제 ID·서버 순서·null을 유지한다', async () => {
  let body: unknown
  let path = ''
  const request: typeof api = async <T>(method: Parameters<typeof api>[0], target: string, options?: Parameters<typeof api>[2]) => {
    assert.equal(method, 'POST'); path = target; body = options?.body
    return { data: ['unit-b', 'unit-a'].map(noticeId => ({ noticeId, jobStatus: 'NOT_REQUESTED', currentValidity: 'NO_RESULT', recommendationGroup: null, eligibilityStatus: null, taskFit: null, representativeReason: null })) as T, warnings: [] }
  }
  const client = createNoticeAnalysisApi(request)
  const result = await client.summaries('company-1', ['unit-a', 'unit-b'])
  assert.equal(path, '/companies/company-1/notice-analysis-summaries/batch')
  assert.deepEqual(body, { noticeIds: ['unit-a', 'unit-b'] })
  assert.deepEqual(result.map(item => [item.noticeId, item.eligibilityStatus]), [['unit-b', null], ['unit-a', null]])
  assert.equal(noticeAnalysisState(result[0]).label, '분석 전')
  assert.throws(() => client.summaries('company-1', Array(101).fill('unit')), RangeError)
})

test('실제 500·403·404 응답은 정상 NO_RESULT로 대체하지 않는다', async () => {
  for (const status of [500, 403, 404]) {
    const error = new ApiError(status, 'ERROR', '요청 오류')
    const request: typeof api = async () => { throw error }
    const client = createNoticeAnalysisApi(request)
    await assert.rejects(client.detail('company', 'notice'), cause => cause === error)
    await assert.rejects(client.summaries('company', ['notice']), cause => cause === error)
  }
})

test('조회 대상은 공고·단위를 구분하고 복수 신청 단위를 임의 선택하지 않는다', () => {
  const notice = { noticeId: 'announcement', currentVersionId: 'av', applicationUnits: [] as { applicationUnitId: string; currentVersionId: string; currentOrder: null; sourceUnitKey: null; title: null; cancelled: boolean }[] }
  assert.deepEqual(noticeAnalysisTarget(notice), { noticeId: 'announcement', versionId: 'av' })
  const one = { applicationUnitId: 'unit-1', currentVersionId: 'uv1', currentOrder: null, sourceUnitKey: null, title: null, cancelled: false }
  const two = { ...one, applicationUnitId: 'unit-2', currentVersionId: 'uv2' }
  assert.deepEqual(noticeAnalysisTarget({ ...notice, applicationUnits: [one] }), { noticeId: 'unit-1', versionId: 'uv1' })
  const multiple = { ...notice, applicationUnits: [one, two] }
  assert.equal(noticeAnalysisTarget(multiple), null)
  assert.equal(noticeAnalysisTarget(multiple, 'old-unit'), null)
  assert.deepEqual(noticeAnalysisTarget(multiple, 'unit-2'), { noticeId: 'unit-2', versionId: 'uv2' })
})
