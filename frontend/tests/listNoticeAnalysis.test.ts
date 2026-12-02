import assert from 'node:assert/strict'
import test from 'node:test'
import type { NoticeAnalysisDetail, NoticeAnalysisSummary } from '../src/features/notices/api/noticeAnalysisApi'
import { listNoticeKey, loadListAnalyses, readVerdicts, requestListAnalysis } from '../src/features/notices/lib/listNoticeAnalysis'

const notice = (noticeId: string) => ({ noticeId, currentVersionId: 'v1', status: 'OPEN' as const })
const unit = (applicationUnitId: string) => ({ applicationUnitId, currentVersionId: 'unit-v1', cancelled: false, title: null, currentOrder: null, sourceUnitKey: null })
const signal = () => new AbortController().signal

test('전체 공고 판정은 신청 단위 기준이다. 여러 단위나 취소된 단위를 임의로 분석하지 않는다', async () => {
  const first = notice('a'), multiple = notice('b'), cancelled = { ...notice('c'), status: 'CANCELLED' as const }
  const unavailable = { ...notice('d'), applicationUnits: [{ ...unit('cancelled-unit'), cancelled: true }] }
  const calls: string[] = []
  const verdict: NoticeAnalysisSummary = { noticeId: 'unit-a', currentValidity: 'CURRENT', jobStatus: 'SUCCEEDED', recommendationGroup: 'PRIORITY_REVIEW', eligibilityStatus: null, taskFit: null, representativeReason: null }
  const rows = await loadListAnalyses([first, multiple, cancelled, unavailable], {
    detail: async id => { calls.push(id); return { ...notice(id), applicationUnits: id === 'a' ? [unit('unit-a')] : [unit('unit-b1'), unit('unit-b2')] } },
  }, { summaries: async (company, ids) => { assert.equal(company, 'company'); assert.deepEqual(ids, ['unit-a']); return [verdict] }, detail: async () => assert.fail('완료된 공고는 추가 조회하지 않습니다') }, 'company', signal())
  assert.deepEqual(calls, ['a', 'b'])
  assert.deepEqual(rows[listNoticeKey(first)], { targetId: 'unit-a', verdict })
  assert.equal(rows[listNoticeKey(multiple)], 'choose-unit')
  assert.equal(rows[listNoticeKey(cancelled)], null)
  assert.equal(rows[listNoticeKey(unavailable)], null)
})

test('목록에서 요청할 때 서버가 허용한 분석 전 단위만 한 번 접수한다', async () => {
  const before: NoticeAnalysisDetail = { currentValidity: 'NO_RESULT', jobStatus: 'NOT_REQUESTED', analysisRequestable: true }
  const submitted: string[][] = []
  const run = (detail: NoticeAnalysisDetail) => requestListAnalysis({
    detail: async () => detail,
    request: async (company, id) => { submitted.push([company, id]); return { analysisJobId: 'j', jobStatus: 'QUEUED', dataBasis: 'COMPANY_SHARED' } },
  }, 'company', 'unit-a', signal())
  for (const changed of [{ jobStatus: 'PROCESSING' }, { analysisRequestable: false }, { analysisRequestable: null }, { currentValidity: 'CURRENT' }, { currentValidity: 'INVALIDATED' }] as const) {
    await run({ ...before, ...changed })
  }
  assert.deepEqual(submitted, [])
  assert.equal((await run(before)).jobStatus, 'QUEUED')
  assert.deepEqual(submitted, [['company', 'unit-a']])
})

test('다른 화면으로 나간 뒤에 뒤늦게 도착한 상세 응답으로 분석을 접수하지 않는다', async () => {
  const controller = new AbortController()
  await assert.rejects(requestListAnalysis({
    detail: async () => { controller.abort(); return { currentValidity: 'NO_RESULT', jobStatus: 'NOT_REQUESTED', analysisRequestable: true } },
    request: async () => assert.fail('화면을 떠난 후에 새 분석 요청이 발생했습니다'),
  }, 'company', 'unit', controller.signal), { name: 'AbortError' })
})

test('실패한 행만 요청 가능 여부를 확인하고, 한 행의 조회 실패가 다른 행을 가리지 않는다', async () => {
  const summary: NoticeAnalysisSummary = { noticeId: 'retry', jobStatus: 'FAILED', currentValidity: 'NO_RESULT', recommendationGroup: null, eligibilityStatus: null, taskFit: null, representativeReason: null }
  const calls: string[] = []
  const rows = await readVerdicts({
    summaries: async () => [summary, { ...summary, noticeId: 'unavailable' }, { ...summary, noticeId: 'current', currentValidity: 'CURRENT' }],
    detail: async (_, id) => {
      calls.push(id)
      if (id === 'unavailable') throw new Error('조회 실패')
      return { ...summary, analysisRequestable: true }
    },
  }, 'company', ['retry', 'unavailable', 'current'], signal())
  assert.deepEqual(calls, ['retry', 'unavailable'])
  assert.equal(rows.get('retry')?.requestable, true)
  assert.equal(rows.get('unavailable')?.jobStatus, 'FAILED')
  assert.equal(rows.get('unavailable')?.requestable, undefined)
  assert.equal(rows.get('current')?.currentValidity, 'CURRENT')
})

test('실패한 공고 재시도는 최신 상세가 새 요청을 허용할 때만 같은 신청 단위를 접수한다', async () => {
  const detail: NoticeAnalysisDetail = { currentValidity: 'NO_RESULT', jobStatus: 'FAILED', analysisRequestable: true }
  let count = 0
  const run = (data: NoticeAnalysisDetail) => requestListAnalysis({
    detail: async () => data,
    request: async (company, unitId) => {
      assert.deepEqual([company, unitId], ['company', 'unit'])
      count++
      return { analysisJobId: 'job', jobStatus: 'QUEUED', dataBasis: 'COMPANY_SHARED' }
    },
  }, 'company', 'unit', signal(), true)
  for (const change of [{ analysisRequestable: false }, { analysisRequestable: null }, { jobStatus: 'PROCESSING' }, { jobStatus: 'NOT_REQUESTED' }, { currentValidity: 'CURRENT' }, { currentValidity: 'INVALIDATED' }] as const) await run({ ...detail, ...change })
  assert.equal(count, 0)
  assert.equal((await run(detail)).jobStatus, 'QUEUED')
  assert.equal((await run({ ...detail, currentValidity: 'REVIEW_REQUIRED' })).jobStatus, 'QUEUED')
  assert.equal(count, 2)
})
