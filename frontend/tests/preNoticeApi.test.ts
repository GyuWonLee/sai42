import assert from 'node:assert/strict'
import test from 'node:test'
import { api, ApiError } from '../src/shared/api/httpClient'
import { createPreNoticeApi, preSpecAttachmentState, type PreSpecAttachment } from '../src/features/notices/api/preNoticeApi'

test('사전 탐색 정상 빈 목록은 그대로 유지하며 cursor는 해석하지 않고 전달한다', async () => {
  const calls: string[] = []
  const empty = { items: [], nextCursor: null, hasNext: false }
  const request: typeof api = async <T>(method: Parameters<typeof api>[0], path: string) => {
    assert.equal(method, 'GET'); calls.push(path); return { data: empty as T, warnings: [] }
  }
  const client = createPreNoticeApi(request)
  assert.deepEqual(await client.preSpecs({ keyword: '  민원  ', size: 20 }, 'cursor/+opaque='), empty)
  const url = new URL(calls[0], 'https://example.test')
  assert.equal(url.pathname, '/pre-notices/pre-specs')
  assert.equal(url.searchParams.get('cursor'), 'cursor/+opaque=')
  assert.equal(url.searchParams.get('keyword'), '민원')
  assert.deepEqual(await client.orderPlans(), empty)
  assert.ok(calls[1].startsWith('/pre-notices/order-plans?'))
})

test('사전 탐색 ID와 공고 ID는 각 API 경로로 보내고 연결 빈 배열을 추정으로 채우지 않는다', async () => {
  const calls: string[] = []
  const response = { noticeId: 'announcement', preSpecs: [], orderPlans: [] }
  const request: typeof api = async <T>(_method: Parameters<typeof api>[0], path: string) => {
    calls.push(path); return { data: response as T, warnings: [] }
  }
  const client = createPreNoticeApi(request)
  await client.preSpec('pre/spec')
  await client.orderPlan('plan/1')
  assert.deepEqual(await client.forNotice('announcement'), response)
  assert.deepEqual(calls, ['/pre-notices/pre-specs/pre%2Fspec', '/pre-notices/order-plans/plan%2F1', '/notices/announcement/pre-notices'])
})

test('사전 탐색의 cursor 오류·권한 오류·서버 오류를 정상 빈 목록으로 바꾸지 않는다', async () => {
  for (const status of [422, 403, 500]) {
    const error = new ApiError(status, 'REQUEST_ERROR', '조회 오류')
    const request: typeof api = async () => { throw error }
    const client = createPreNoticeApi(request)
    await assert.rejects(client.preSpecs({}, 'invalid'), cause => cause === error)
    await assert.rejects(client.orderPlans(), cause => cause === error)
  }
})

test('사전규격 첨부의 이전 응답과 새 수집 상태는 사용자 다운로드로 간주하지 않는다', () => {
  const old: PreSpecAttachment = { seq: 1, url: 'https://www.g2b.go.kr/attachment' }
  assert.deepEqual(preSpecAttachmentState(old), { label: '원문 첨부', sourceUrl: old.url })
  assert.equal(preSpecAttachmentState({ ...old, downloadStatus: null }).label, '원문 첨부')
  assert.equal(preSpecAttachmentState({ ...old, downloadStatus: 'PENDING' }).label, '파일 준비 중')
  assert.equal(preSpecAttachmentState({ ...old, downloadStatus: 'DOWNLOADED' }).label, '파일 준비됨')
  assert.equal(preSpecAttachmentState({ ...old, downloadStatus: 'FAILED' }).label, '원본 파일 확인 필요')
  assert.deepEqual(preSpecAttachmentState({ seq: 1, url: 'javascript:alert(1)', downloadStatus: 'URL_INVALID' }), { label: '원본 링크 확인 필요', sourceUrl: null })
  assert.equal(preSpecAttachmentState({ seq: 1, url: null, downloadStatus: 'DOWNLOADED' }).sourceUrl, null)
})

test('사전 탐색 조회 크기와 검색어 계약을 넘는 요청은 전송하지 않는다', () => {
  const request: typeof api = async () => { throw new Error('전송되면 안 됨') }
  const client = createPreNoticeApi(request)
  assert.throws(() => client.preSpecs({ size: 101 }), RangeError)
  assert.throws(() => client.orderPlans({ size: 0 }), RangeError)
  assert.throws(() => client.preSpecs({ keyword: '가'.repeat(101) }), RangeError)
})
