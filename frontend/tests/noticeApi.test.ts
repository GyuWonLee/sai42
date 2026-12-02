import assert from 'node:assert/strict'
import test from 'node:test'
import { createNoticeApi, formatNoticeAmount, formatNoticeDate, noticeActionTarget, noticeDeadlineLabel, noticeQueryString, noticeSort, NoticeApiError, originalNoticeUrl, publishedSummary, selectedApplicationUnit, type NoticeApiDetail, type NoticeGateway, type NoticePage } from '../src/features/notices/api/noticeApi'
import { createNoticePager } from '../src/features/notices/api/noticePaging'

const fixture = (id = 'announcement-1'): NoticeApiDetail => ({
  noticeId: id, bidNoticeNumber: 'R26-1', currentVersionId: 'announcement-revision-1', currentOrder: '003', title: '공고', organization: null,
  status: 'UNKNOWN', statusReason: 'DEADLINE_UNDETERMINED', representativeDeadline: null, amount: null, corrected: null, oneLineSummary: null,
  basicSummary: null, schedules: [], restrictions: [], jointContract: {}, originalUrl: null, applicationUnits: [], updatedAt: null,
})
const page = (ids: string[], nextCursor: string | null = null): NoticePage => ({ items: ids.map(fixture), nextCursor, hasNext: !!nextCursor })
const gateway = (list: NoticeGateway['list']): NoticeGateway => ({ list, detail: async id => fixture(id) })
const deferred = <T>() => {
  let resolve!: (value: T) => void
  const promise = new Promise<T>(done => { resolve = done })
  return { promise, resolve }
}

test('BE2 필터를 다중 값과 날짜 범위 그대로 전송한다', () => {
  assert.equal(noticeSort(null), 'PUBLISHED_DESC')
  assert.equal(noticeSort('budget'), 'AMOUNT_DESC')
  const query = { keyword: ' 검색 ', industry: ['AI', 'SW_SI'], region: ['서울특별시', '경기도'], scope: 'IN_SERVICE_SCOPE' as const, deadlineFrom: '2026-11-07', deadlineTo: '2026-11-30', status: ['OPEN', 'UNKNOWN'] as ('OPEN' | 'UNKNOWN')[] }
  const params = new URLSearchParams(noticeQueryString(query))
  assert.equal(params.get('sort'), 'PUBLISHED_DESC')
  assert.equal(params.get('keyword'), '검색')
  assert.deepEqual(params.getAll('industry'), ['AI', 'SW_SI'])
  assert.deepEqual(params.getAll('region'), ['서울특별시', '경기도'])
  assert.deepEqual(params.getAll('status'), ['OPEN', 'UNKNOWN'])
  assert.equal(params.get('scope'), 'IN_SERVICE_SCOPE')
  assert.equal(params.get('deadlineFrom'), '2026-11-07')
  assert.equal(params.get('deadlineTo'), '2026-11-30')
  assert.ok(!params.has('cursor'))
})

test('금액 없음·0·통화 없음·원화를 구분한다(통화가 없으면 숫자만, 11-08)', () => {
  assert.deepEqual(formatNoticeAmount(null), { value: '—', unit: '' })
  assert.deepEqual(formatNoticeAmount({ value: 0, currency: 'KRW' }), { value: '0', unit: '원' })
  assert.deepEqual(formatNoticeAmount({ value: 500_000_000, currency: null }), { value: '500,000,000', unit: '' })
  assert.deepEqual(formatNoticeAmount({ value: 500_000_000, currency: 'KRW' }), { value: '5', unit: '억 원' })
  assert.deepEqual(formatNoticeAmount({ value: 50, currency: 'USD' }), { value: '50', unit: 'USD' })
  assert.equal(formatNoticeAmount({ value: Number.MAX_SAFE_INTEGER + 1, currency: 'KRW' }).value, '확인 필요')
})

test('신청 단위가 없어도 저장·준비는 공고 ID, 분석은 선택 단위가 필요하다', () => {
  const notice = fixture()
  assert.equal(noticeActionTarget(notice, null, 'save'), notice.noticeId)
  assert.equal(noticeActionTarget(notice, null, 'prepare'), notice.noticeId)
  assert.equal(noticeActionTarget(notice, null, 'analyze'), null)
})

test('준비는 서버 단위 해석을 이용하고 명시적인 선택·분석은 단위 ID를 보존한다', () => {
  const notice = fixture()
  notice.applicationUnits = [{ applicationUnitId: 'unit-1', currentVersionId: 'unit-revision', currentOrder: '001', sourceUnitKey: '1', title: '1분류', cancelled: false }]
  assert.equal(selectedApplicationUnit(notice, null), null)
  assert.equal(noticeActionTarget(notice, 'stale-unit', 'analyze'), null)
  assert.equal(noticeActionTarget(notice, notice.noticeId, 'prepare'), notice.noticeId)
  assert.equal(noticeActionTarget(notice, 'unit-1', 'save'), notice.noticeId)
  assert.equal(noticeActionTarget(notice, 'unit-1', 'analyze'), 'unit-1')
  assert.equal(noticeActionTarget(notice, 'stale-unit', 'prepare'), null)
  assert.equal(noticeActionTarget(notice, 'unit-1', 'prepare'), 'unit-1')
  notice.applicationUnits.push({ ...notice.applicationUnits[0], applicationUnitId: 'unit-2' })
  assert.equal(noticeActionTarget(notice, null, 'prepare'), notice.noticeId)
})

test('취소 단위의 신규 분석·준비만 차단한다', () => {
  const notice = fixture()
  notice.applicationUnits = [{ applicationUnitId: 'unit-1', currentVersionId: 'unit-revision', currentOrder: '001', sourceUnitKey: '1', title: '1분류', cancelled: true }]
  assert.equal(noticeActionTarget(notice, 'unit-1', 'analyze'), null)
  assert.equal(noticeActionTarget(notice, 'unit-1', 'prepare'), null)
  assert.equal(noticeActionTarget(notice, 'unit-1', 'save'), notice.noticeId)
  notice.applicationUnits[0].cancelled = false
  notice.status = 'CANCELLED'
  assert.equal(noticeActionTarget(notice, 'unit-1', 'prepare'), null)
})

test('채택 요약의 공고 버전이 현재 버전과 일치해야 노출한다', () => {
  const notice = fixture()
  notice.oneLineSummary = { summaryId: 'summary-1', noticeVersionId: 'previous-version', text: '요약' }
  assert.equal(publishedSummary(notice), null)
  notice.oneLineSummary.noticeVersionId = notice.currentVersionId
  assert.equal(publishedSummary(notice), '요약')
})

test('한국 시간으로 표시하며 알 수 없는 일정 종류와 원문을 만들어내지 않는다', () => {
  assert.match(formatNoticeDate('2026-11-05T15:30:00Z'), /11\. 06\./)
  assert.equal(formatNoticeDate(null), '확인 필요')
  assert.equal(noticeDeadlineLabel({ type: 'NEW_TYPE', at: '2026-11-06T00:00:00Z', provisional: false }), '대표 일정')
  assert.equal(originalNoticeUrl('javascript:alert(1)'), null)
  assert.equal(originalNoticeUrl(null), null)
})

test('Bearer와 cursor를 전송하고 응답 null과 서버 순서를 보존한다', async () => {
  const requests: { url: string; init?: RequestInit }[] = []
  const api = createNoticeApi({ getAccessToken: () => 'test-token', fetcher: async (url, init) => {
    requests.push({ url: String(url), init })
    return new Response(JSON.stringify({ success: true, data: page(['b', 'a']) }), { status: 200 })
  } })
  const result = await api.list({ sort: 'AMOUNT_DESC', size: 10 }, 'opaque:next')
  assert.equal(new URL(requests[0].url, 'http://local').searchParams.get('cursor'), 'opaque:next')
  assert.equal(new Headers(requests[0].init?.headers).get('Authorization'), 'Bearer test-token')
  assert.equal(requests[0].init?.credentials, 'include')
  assert.deepEqual(result.items.map(item => item.noticeId), ['b', 'a'])
  assert.equal(result.items[0].amount, null)
})

test('상세 조회에는 공고 ID를 사용하고 신청 단위는 응답으로 받는다', async () => {
  let path = ''
  const api = createNoticeApi({ fetcher: async url => { path = String(url); return new Response(JSON.stringify({ success: true, data: fixture() })) } })
  const result = await api.detail('announcement-1')
  assert.equal(path, '/api/v1/notices/announcement-1')
  assert.deepEqual(result.applicationUnits, [])
})

test('401·403·404·409·422·서버 오류를 예시 데이터로 대체하지 않는다', async () => {
  for (const status of [401, 403, 404, 409, 422, 503]) {
    const api = createNoticeApi({ fetcher: async () => new Response(JSON.stringify({ success: false, error: { code: 'TEST' } }), { status }) })
    await assert.rejects(api.list({}), error => error instanceof NoticeApiError && error.status === status)
  }
})

test('동시에 온 페이지 요청은 중복 실행하지 않고 cursor로 이어 받는다', async () => {
  const pending = deferred<NoticePage>()
  const cursors: (string | null | undefined)[] = []
  const pager = createNoticePager(gateway(async (_, cursor) => { cursors.push(cursor); return cursor ? page(['b', 'c']) : pending.promise }), { sort: 'PUBLISHED_DESC' })
  const first = pager.load()
  await pager.load()
  assert.equal(cursors.length, 1)
  pending.resolve(page(['a', 'b'], 'cursor-1'))
  await first
  await pager.load()
  assert.deepEqual(cursors, [null, 'cursor-1'])
  assert.deepEqual(pager.getSnapshot().items.map(item => item.noticeId), ['a', 'b', 'c'])
  assert.equal(pager.getSnapshot().hasNext, false)
})

test('정렬 변경 시 cursor를 초기화하고 이전 요청의 늦은 응답을 버린다', async () => {
  const delayed = deferred<NoticePage>()
  const requests: { sort: string | undefined; cursor: string | null | undefined }[] = []
  const api = gateway(async (query, cursor) => { requests.push({ sort: query.sort, cursor }); return query.sort === 'PUBLISHED_DESC' ? delayed.promise : page(['new']) })
  const previous = createNoticePager(api, { sort: 'PUBLISHED_DESC' })
  const first = previous.load()
  previous.dispose()
  const current = createNoticePager(api, { sort: 'AMOUNT_DESC' })
  await current.load()
  delayed.resolve(page(['stale']))
  await first
  assert.equal(previous.getSnapshot().items.length, 0)
  assert.deepEqual(current.getSnapshot().items.map(item => item.noticeId), ['new'])
  assert.deepEqual(requests, [{ sort: 'PUBLISHED_DESC', cursor: null }, { sort: 'AMOUNT_DESC', cursor: null }])
})

test('추가 조회 실패 시 기존 목록을 유지하고 같은 cursor로 재시도한다', async () => {
  let fails = true
  const pager = createNoticePager(gateway(async (_, cursor) => {
    if (!cursor) return page(['a'], 'next')
    if (fails) throw new NoticeApiError(503)
    assert.equal(cursor, 'next')
    return page(['b'])
  }), {})
  await pager.load()
  await pager.load()
  assert.equal(pager.getSnapshot().items.length, 1)
  assert.ok(pager.getSnapshot().error)
  fails = false
  await pager.load()
  assert.deepEqual(pager.getSnapshot().items.map(item => item.noticeId), ['a', 'b'])
})

test('반복 cursor는 무한 요청하지 않고 오류로 멈춘다', async () => {
  const pager = createNoticePager(gateway(async () => page(['a'], 'same-cursor')), {})
  await pager.load()
  await pager.load()
  assert.ok(pager.getSnapshot().error instanceof NoticeApiError)
  assert.equal(pager.getSnapshot().items.length, 1)
})
