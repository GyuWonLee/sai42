import test from 'node:test'
import assert from 'node:assert/strict'
import { createElement } from 'react'
import { renderToStaticMarkup } from 'react-dom/server'
import { ApiError, apiBlob, setAccessToken } from '../src/shared/api/httpClient'
import { allPages } from '../src/shared/api/cursorPages'
import { createPreparationApi, type PreparationItem, type PreparationSummary } from '../src/features/preparation/api/preparationApi'
import { createSavedNoticeApi, type SavedNotice } from '../src/features/notices/api/savedNoticeApi'
import { createScheduleClock, koreanDate, requirementLabel } from '../src/features/preparation/lib/serverPreparation'
import { serverSchedule } from '../src/features/preparation/lib/serverSchedule'
import { isScheduleClosed, matchesScheduleItem, scheduleSpan, scheduleTone } from '../src/features/preparation/lib/preparationSchedule'
import PreparationDocumentStatus from '../src/features/preparation/components/PreparationDocumentStatus'
import NoticeServiceScope from '../src/features/notices/components/NoticeServiceScope'

const ok = (data: unknown) => new Response(JSON.stringify({ success: true, data, warnings: [] }), { headers: { 'Content-Type': 'application/json' } })
const summary = (patch: Partial<PreparationSummary> = {}): PreparationSummary => ({
  preparationId: 'prep-1', noticeId: 'unit-1', announcementId: 'announcement', noticeNo: '2026', title: '공고', noticeCancelled: false,
  currentNoticeVersionId: 'unit-version-2', status: 'IN_PROGRESS', checklistVerificationStatus: 'NOT_VERIFIED', requiredCount: 1,
  completedRequiredCount: 0, reconfirmationCount: 0, startedAt: '2026-11-07T00:00:00Z', startedByUserId: 'user', closedAt: null,
  lifecycleSeq: 1, version: 20, noticeStatus: 'UNKNOWN', noticeStatusReason: null, representativeDeadline: null, corrected: false, ...patch,
})
const item = (patch: Partial<PreparationItem> = {}): PreparationItem => ({
  itemId: 'item-1', itemKey: 'document', itemType: 'SUBMISSION_DOCUMENT', title: '증빙', description: null, required: false,
  requiredness: 'UNKNOWN', requirednessUnconfirmed: true, requiredCondition: null, dueAt: null, status: 'UNCHECKED', checked: false,
  creationSource: 'NOTICE', submissionRequirementId: 'req', assigneeUserId: null, displayOrder: 1, version: 7, documents: [], ...patch,
})

test('필수 여부 4종·조건부 선택·USER null·구형 NOTICE 누락을 구분한다', () => {
  assert.deepEqual(requirementLabel(item()), { label: '필수 여부 확인 필요', unconfirmed: true })
  assert.equal(requirementLabel(item({ requiredness: 'OPTIONAL', requirednessUnconfirmed: false })).label, '선택')
  assert.equal(requirementLabel(item({ requiredness: 'OPTIONAL', requiredCondition: '해당 실적 제시 시', requirednessUnconfirmed: false })).label, '조건부 선택')
  assert.equal(requirementLabel(item({ requiredness: 'CONDITIONAL', requiredCondition: '공동수급 시', required: true, requirednessUnconfirmed: false })).label, '조건 충족 시 필수')
  assert.equal(requirementLabel(item({ requiredness: 'MANDATORY', required: true, requirednessUnconfirmed: false })).label, '필수')
  assert.equal(requirementLabel(item({ creationSource: 'USER', requiredness: null, requirednessUnconfirmed: false, required: true })).label, '필수')
  assert.equal(requirementLabel(item({ creationSource: 'USER', requiredness: null, requirednessUnconfirmed: false, required: false })).label, '선택')
  assert.equal(requirementLabel(item({ requiredness: null, requirednessUnconfirmed: false })).unconfirmed, true)
})

test('서버 기본 서류는 requiredness null이어도 필수 표시와 원값을 유지한다', async () => {
  const defaults = ['proposal', 'price', 'registration', 'security'].map(key => item({ itemId: key, itemKey: `default:${key}`, defaultItem: true, required: true, requiredness: null, requirednessUnconfirmed: false, submissionRequirementId: null }))
  const response = { preparation: summary({ requiredCount: 4 }), items: defaults, requirementSource: 'NOT_EXTRACTED', latestVerification: null }
  const detail = await createPreparationApi(async () => ok(response)).detail('company', 'prep-1')
  assert.equal(detail.preparation.requiredCount, 4)
  assert.ok(detail.items.every(i => i.requiredness === null && requirementLabel(i).label === '필수' && !requirementLabel(i).unconfirmed))
  assert.equal(requirementLabel(item({ defaultItem: false })).unconfirmed, true)
})

test('관리자 변경 재확인 대기는 연결 상태와 유효기간 상태를 함께 보존한다', () => {
  const document = { documentId: 'doc', linkStatus: 'CONFIRMED' as const, linkedAt: '2026-11-08T03:00:00Z', validity: 'UNKNOWN' as const, validUntil: null, reviewPending: true }
  const html = renderToStaticMarkup(createElement(PreparationDocumentStatus, { document, hasDeadline: true }))
  assert.match(html, /연결됨/)
  assert.match(html, /재확인 대기/)
  assert.match(html, /새 관리자의 서류 재확인/)
  assert.match(html, /유효기간 확인 필요/)
  assert.doesNotMatch(html, /정정 내용|준비 전/)
  for (const reviewPending of [false, undefined]) {
    const ordinary = renderToStaticMarkup(createElement(PreparationDocumentStatus, { document: { ...document, reviewPending }, hasDeadline: true }))
    assert.doesNotMatch(ordinary, /재확인 대기|새 관리자/)
  }
  assert.equal(document.linkStatus, 'CONFIRMED')
})

test('서류 유효기간은 서버 판정과 날짜 원값을 쓰고 마감 미정이면 오늘 기준으로 안내한다', () => {
  const document = { documentId: 'doc', linkStatus: 'CONFIRMED' as const, linkedAt: '2026-11-08T03:00:00Z', validity: 'EXPIRED' as const, validUntil: '2099-11-14' }
  const html = renderToStaticMarkup(createElement(PreparationDocumentStatus, { document, hasDeadline: true }))
  assert.match(html, /마감일 기준 만료/)
  assert.match(html, /<time dateTime="2099-11-14">2099-11-14<\/time>/)
  assert.match(html, /연결됨/)
  const before = renderToStaticMarkup(createElement(PreparationDocumentStatus, { document: { ...document, validity: 'NOT_YET_VALID' }, hasDeadline: false }))
  assert.match(before, /오늘 기준 유효기간 시작 전/)
  const missing = renderToStaticMarkup(createElement(PreparationDocumentStatus, { document: { documentId: 'old', linkStatus: 'PROPOSED', linkedAt: document.linkedAt }, hasDeadline: false }))
  assert.match(missing, /추천 · 확인 전/)
  assert.match(missing, /유효기간 확인 필요/)
})

test('분야 확인·범위 밖의 사유를 이스케이프하고 정상·미분류 반복 설명은 생략한다', () => {
  const scope = { status: 'REVIEW_REQUIRED' as const, reason: '경계 사례 <script>검토</script>', businessFieldCodes: ['AI'], rulesVersion: 'v1' }
  const review = renderToStaticMarkup(createElement(NoticeServiceScope, { scope, detailed: true }))
  assert.match(review, /분야 확인 필요/)
  assert.doesNotMatch(review, /서비스 범위 밖|추천 대상에서 제외|분야 분류 전|<script>/)
  assert.match(review, /&lt;script&gt;/)
  const unclassified = renderToStaticMarkup(createElement(NoticeServiceScope, { scope: null, detailed: true }))
  assert.equal(unclassified, '')
  const outside = renderToStaticMarkup(createElement(NoticeServiceScope, { scope: { ...scope, status: 'OUT_OF_SERVICE_SCOPE' }, detailed: true }))
  assert.match(outside, /서비스 범위 밖/)
  assert.match(outside, /경계 사례/)
  const inside = renderToStaticMarkup(createElement(NoticeServiceScope, { scope: { ...scope, status: 'IN_SERVICE_SCOPE' }, detailed: true }))
  assert.equal(inside, '')
})

test('재확인은 항목 version, 제출 확인은 준비 version과 단위 버전을 전송한다', async () => {
  const requests: { url: string; body: Record<string, unknown> }[] = []
  const client = createPreparationApi(async (url, init) => { requests.push({ url: String(url), body: JSON.parse(String(init?.body)) }); return ok({}) })
  await client.reconfirm('company', 'prep-1', item(), summary(), true)
  await client.verify('company', summary(), false)
  await client.verify('company', summary({ requiredCount: 0 }), true)
  assert.deepEqual(requests[0], { url: '/api/v1/companies/company/preparations/prep-1/items/item-1/reconfirmation', body: { noticeVersionId: 'unit-version-2', checked: true, version: 7 } })
  assert.deepEqual(requests[1].body, { noticeVersionId: 'unit-version-2', version: 20, noRequiredItemsConfirmed: false })
  assert.equal(requests[2].body.noRequiredItemsConfirmed, true)
})

test('시작 요청은 공고 ID를 보내고 STOPPED 기존 응답을 임의 재개하지 않는다', async () => {
  let request: RequestInit | undefined
  const client = createPreparationApi(async (_url, init) => { request = init; return ok({ preparationId: 'existing', created: false, status: 'STOPPED' }) })
  const result = await client.start('company', 'announcement')
  assert.deepEqual(JSON.parse(String(request?.body)), { noticeId: 'announcement' })
  assert.equal(result.status, 'STOPPED')
})

test('팀 준비 삭제는 준비 ID로 본문 없이 요청하고 개인 저장의 신청 단위 ID와 구분한다', async () => {
  const deleted = { preparationId: 'prep/1', noticeId: 'unit-1' }
  const client = createPreparationApi(async (url, init) => {
    assert.equal(String(url), '/api/v1/companies/company/preparations/prep%2F1')
    assert.equal(init?.method, 'DELETE')
    assert.equal(init?.body, undefined)
    return ok(deleted)
  })
  assert.deepEqual(await client.remove('company', deleted.preparationId), deleted)
})

test('409 신청 단위 선택과 412 최신 버전 세부 정보를 보존한다', async () => {
  for (const [status, code, details] of [[409, 'STATE_CONFLICT', { applicationUnitIds: ['unit-1', 'unit-2'] }], [412, 'NOTICE_VERSION_CHANGED', { currentNoticeVersionId: 'new-unit-version' }]] as const) {
    const client = createPreparationApi(async () => new Response(JSON.stringify({ success: false, error: { code, message: '변경 확인', details } }), { status }))
    await assert.rejects(client.start('company', 'announcement'), error => error instanceof ApiError && error.status === status && error.code === code && JSON.stringify(error.details) === JSON.stringify(details))
  }
})

test('저장 해제는 기업 문맥과 준비 유지 경고를 보존한다', async () => {
  let path = ''
  const client = createSavedNoticeApi(async url => { path = String(url); return new Response(JSON.stringify({ success: true, data: { saved: false }, warnings: [{ code: 'PREPARATION_REMAINS_ACTIVE', message: '준비는 유지됩니다.' }] })) })
  const result = await client.release('announcement', 'company')
  assert.equal(path, '/api/v1/users/me/saved-notices/announcement?companyId=company')
  assert.equal(result.warnings[0].code, 'PREPARATION_REMAINS_ACTIVE')
})

test('저장 목록은 끝까지 읽으며 반복 커서는 실패로 구분한다', async () => {
  const paths: string[] = []
  const items = await allPages<{ id: number }>('/items', undefined, async url => {
    paths.push(String(url))
    return ok(paths.length === 1 ? { items: [{ id: 1 }], hasNext: true, nextCursor: 'next:2' } : { items: [{ id: 2 }], hasNext: false, nextCursor: null })
  })
  assert.deepEqual(items, [{ id: 1 }, { id: 2 }])
  assert.match(paths[1], /cursor=next%3A2/)
  await assert.rejects(allPages('/items', undefined, async () => ok({ items: [], hasNext: true, nextCursor: 'same' })), error => error instanceof ApiError && error.code === 'INVALID_CURSOR')
})

test('같은 공고의 여러 준비를 합치지 않고 준비 완료와 개인 저장을 보존한다', () => {
  const saved: SavedNotice = { savedNoticeId: 'saved', noticeId: 'announcement', savedAt: '2026-11-07T00:00:00Z', currentCompany: true, companyId: 'company', accessible: true, notice: { bidNoticeNumber: '2026', currentVersionId: 'parent-version', title: '공고', cancelled: false, status: 'UNKNOWN', statusReason: null, representativeDeadline: null, corrected: false }, preparations: [] }
  const rows = serverSchedule([summary(), summary({ preparationId: 'prep-2', noticeId: 'unit-2', status: 'COMPLETED', requiredCount: 0 })], [saved])
  assert.equal(rows.length, 2)
  assert.equal(new Set(rows.map(row => row.id)).size, 2)
  assert.equal(rows[1].lifecycle, 'completed')
  assert.ok(rows.every(row => row.notice.id === 'announcement' && row.notice.posted === null && row.notice.deadline === null))
  assert.ok(rows.every(row => matchesScheduleItem(row, 'saved')))
  assert.match(rows[1].description!, /필수 0\/0/)
  const cancelledSaved = serverSchedule([], [{ ...saved, notice: { ...saved.notice!, cancelled: true } }])[0]
  assert.equal(scheduleTone(cancelledSaved), 'red')
  assert.match(cancelledSaved.description!, /취소/)
})

test('한국 날짜 경계와 실시간 달력을 사용하고 UNKNOWN을 임의 마감 처리하지 않는다', () => {
  assert.equal(createScheduleClock(new Date('2026-11-07T14:59:00Z')).dayIso(0), '2026-11-07')
  const clock = createScheduleClock(new Date('2026-11-07T15:01:00Z'))
  assert.equal(clock.dayIso(0), '2026-11-08')
  assert.equal(clock.daysLeft('2026-11-09'), 1)
  assert.equal(koreanDate('2026-11-07T15:01:00Z'), '2026-11-08')
  const row = serverSchedule([summary({ representativeDeadline: { type: 'APPLICATION', at: '2026-11-01T00:00:00Z', provisional: true } })], [])[0]
  assert.match(row.description!, /마감\(잠정\)/)
  assert.equal(isScheduleClosed(row.notice, clock), false)
  assert.equal(scheduleSpan(row.notice, 0, 21, clock), null)
})

test('준비·저장 목록은 각 서버 요약의 기관을 표시하고 null을 예시 값으로 채우지 않는다', () => {
  const saved: SavedNotice = { savedNoticeId: 'saved', noticeId: 'saved-notice', savedAt: '', currentCompany: true, companyId: 'company', accessible: true, notice: { bidNoticeNumber: null, currentVersionId: 'v1', title: '저장 공고', organization: '저장 기관', cancelled: false, status: 'OPEN', statusReason: null, representativeDeadline: { type: 'BID_CLOSE', at: '2026-11-15T03:00:00Z', provisional: false }, corrected: false }, preparations: [] }
  const rows = serverSchedule([summary({ organization: '준비 기관' })], [saved])
  assert.deepEqual(rows.map(row => row.notice.agency), ['준비 기관', '저장 기관'])
  assert.ok(rows.every(row => !row.description?.includes('잠정')))
  assert.equal(serverSchedule([summary({ organization: null })], [])[0].notice.agency, '')
  assert.equal(serverSchedule([], [{ ...saved, notice: { ...saved.notice!, organization: null } }])[0].notice.agency, '')
})

test('준비 목록의 정상 빈 배열을 시연 항목으로 채우지 않는다', async () => {
  assert.deepEqual(await createPreparationApi(async () => ok([])).list('company'), [])
  assert.deepEqual(serverSchedule([], []), [])
})

test('서버 완료·재확인·취소를 색상에 반영하며 체크 개수만으로 완료를 만들지 않는다', () => {
  const rows = serverSchedule([
    summary({ requiredCount: 4, completedRequiredCount: 4 }),
    summary({ status: 'COMPLETED', checklistVerificationStatus: 'VERIFIED' }),
    summary({ status: 'COMPLETED', checklistVerificationStatus: 'RECONFIRMATION_REQUIRED' }),
    summary({ status: 'COMPLETED', reconfirmationCount: 1 }),
    summary({ status: 'COMPLETED', noticeStatus: 'OPEN', noticeCancelled: true }),
    summary({ status: 'STOPPED' }),
  ], [])
  assert.deepEqual(rows.map(row => scheduleTone(row)), ['yellow', 'green', 'yellow', 'yellow', 'red', 'red'])
  assert.equal(rows[4].notice.noticeStatus, 'CANCELLED')
  assert.match(rows[2].description!, /재확인 필요/)
})

test('게시일이 없는 서버 준비도 실제 시작일부터 마감까지 막대를 그린다', () => {
  const clock = createScheduleClock(new Date('2026-11-09T00:00:00Z'))
  const row = serverSchedule([summary({
    startedAt: '2026-11-08T15:30:00Z',
    representativeDeadline: { type: 'APPLICATION', at: '2026-12-01T09:00:00Z', provisional: true },
  })], [])[0]
  assert.equal(row.notice.posted, null, '준비 시작일을 공고 게시일로 바꾸지 않는다')
  assert.equal(row.notice.preparationStarted, '2026-11-09')
  const span = scheduleSpan(row.notice, -14, 21, clock)!
  assert.ok(span.width > 0, '마감이 표시 범위 밖이어도 현재 준비 기간은 보인다')
  assert.equal(span.cutEnd, true)
  assert.equal(span.cutStart, false)
  assert.match(row.description!, /마감\(잠정\)/)
  assert.equal(scheduleSpan({ ...row.notice, preparationStarted: null }, 0, 21, clock), null)
})

test('첨부 200은 blob, 변환 대기는 JSON 오류의 viewStatus를 보존한다', async () => {
  setAccessToken('test-token')
  let headers: Headers | undefined
  const blob = await apiBlob('/content', { fetcher: async (_url, init) => { headers = new Headers(init?.headers); return new Response('%PDF-test', { headers: { 'Content-Type': 'application/pdf' } }) } })
  assert.equal(blob.type, 'application/pdf')
  assert.equal(headers?.get('Authorization'), 'Bearer test-token')
  assert.equal(await blob.text(), '%PDF-test')
  await assert.rejects(apiBlob('/content', { fetcher: async (_url, init) => new Headers(init?.headers).get('Accept')?.split(',').includes('application/json') ? new Response(JSON.stringify({ success: false, error: { code: 'DOCUMENT_VIEW_NOT_AVAILABLE', details: { viewStatus: 'CONVERSION_PENDING' } } }), { status: 409, headers: { 'Content-Type': 'application/json' } }) : new Response(null, { status: 406 }) }), error => error instanceof ApiError && error.details.viewStatus === 'CONVERSION_PENDING')
  setAccessToken(null)
})

test('첨부 조회도 만료 토큰을 갱신한 뒤 새 토큰으로 한 번 재시도한다', async t => {
  const tokens: (string | null)[] = []
  let refreshed = 0
  setAccessToken('old-token')
  t.mock.method(globalThis, 'fetch', async (url: string, init?: RequestInit) => {
    if (url.endsWith('/auth/token/refresh')) { refreshed++; return ok({ accessToken: 'new-token' }) }
    tokens.push(new Headers(init?.headers).get('Authorization'))
    return tokens.length === 1 ? new Response(JSON.stringify({ success: false, error: { code: 'TOKEN_EXPIRED' } }), { status: 401 }) : new Response('image', { headers: { 'Content-Type': 'image/png' } })
  })
  t.after(() => setAccessToken(null))
  assert.equal((await apiBlob('/content')).type, 'image/png')
  assert.equal(refreshed, 1)
  assert.deepEqual(tokens, ['Bearer old-token', 'Bearer new-token'])
})
