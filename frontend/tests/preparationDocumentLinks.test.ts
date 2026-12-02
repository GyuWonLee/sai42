import test from 'node:test'
import assert from 'node:assert/strict'
import { createElement } from 'react'
import { renderToStaticMarkup } from 'react-dom/server'
import { createPreparationApi, type PreparationItem, type PreparationSummary } from '../src/features/preparation/api/preparationApi'
import { linkSelectedDocuments, pendingDocumentSelections, type DocumentSelection } from '../src/features/preparation/lib/documentLinks'
import PreparationDocumentStatus from '../src/features/preparation/components/PreparationDocumentStatus'

const item = (itemId: string, override: Partial<PreparationItem> = {}): PreparationItem => ({
  itemId, itemKey: itemId, itemType: 'SUBMISSION_DOCUMENT', title: itemId, description: null,
  required: true, requiredness: 'MANDATORY', requirednessUnconfirmed: false, requiredCondition: null,
  dueAt: null, status: 'UNCHECKED', checked: false, creationSource: 'NOTICE', submissionRequirementId: null,
  assigneeUserId: null, displayOrder: 0, version: 1, documents: [], ...override,
})
const summary: PreparationSummary = {
  preparationId: 'prep', noticeId: 'unit', announcementId: 'notice', noticeNo: null, title: '공고',
  noticeCancelled: false, currentNoticeVersionId: 'v1', status: 'IN_PROGRESS', checklistVerificationStatus: 'NOT_VERIFIED',
  requiredCount: 4, completedRequiredCount: 1, reconfirmationCount: 0, startedAt: '2026-11-10T00:00:00Z',
  startedByUserId: 'me', closedAt: null, lifecycleSeq: 1, version: 2, noticeStatus: 'OPEN', noticeStatusReason: null,
  representativeDeadline: null, corrected: false,
}
const ok = (data: unknown) => new Response(JSON.stringify({ success: true, data, warnings: [] }), { headers: { 'Content-Type': 'application/json' } })

test('일괄 연결은 중복·기연결·삭제·해당 없음 항목을 제외하고 후보는 사용자 선택 후 연결한다', () => {
  const items = [
    item('a', { documents: [{ documentId: 'old', linkStatus: 'CONFIRMED', linkedAt: '' }, { documentId: 'candidate', linkStatus: 'PROPOSED', linkedAt: '' }] }),
    item('b'), item('excluded', { notApplicable: true }),
  ]
  const before = structuredClone(items)
  assert.deepEqual(pendingDocumentSelections(items, []), [])
  const choices = [
    { itemId: 'a', documentId: 'candidate' }, { itemId: 'a', documentId: 'candidate' },
    { itemId: 'a', documentId: 'old' }, { itemId: 'gone', documentId: 'file' }, { itemId: 'excluded', documentId: 'file' },
    { itemId: 'b', documentId: 'candidate' }, { itemId: 'a', documentId: 'another' },
  ]
  assert.deepEqual(pendingDocumentSelections(items, choices), [choices[0], choices[5], choices[6]])
  assert.deepEqual(items, before)
})

test('여러 자료를 기존 PUT으로 순차 연결하며 체크 여부와 서버 필수 집계는 바꾸지 않는다', async () => {
  const calls: { method: string; url: string; body: unknown }[] = []
  let inFlight = 0
  let maxInFlight = 0
  const client = createPreparationApi(async (url, options) => {
    inFlight++; maxInFlight = Math.max(maxInFlight, inFlight)
    calls.push({ method: options?.method ?? '', url: String(url), body: options?.body })
    await new Promise(resolve => setTimeout(resolve, 2))
    inFlight--
    return ok({ item: item('a', { checked: true, status: 'CHECKED' }), preparation: summary })
  })
  const selected = [{ itemId: 'a', documentId: 'file/1' }, { itemId: 'a', documentId: 'file/2' }, { itemId: 'b', documentId: 'file/1' }]
  const batch = await linkSelectedDocuments([...selected, selected[0]], choice => client.link('company', 'prep', choice.itemId, choice.documentId, true))
  assert.equal(maxInFlight, 1)
  assert.equal(batch.linked.length, 3)
  assert.equal(batch.failed.length, 0)
  assert.deepEqual(calls.map(call => call.method), ['PUT', 'PUT', 'PUT'])
  assert.ok(calls.every(call => call.body == null))
  assert.ok(calls[0].url.endsWith('/companies/company/preparations/prep/items/a/documents/file%2F1'))
  assert.ok(calls[2].url.endsWith('/items/b/documents/file%2F1'))
  assert.ok(batch.linked.every(result => result.change.item.checked))
  assert.deepEqual(batch.linked[0].change.preparation, summary)
})

test('중간 연결이 실패해도 나머지를 처리하고 실패한 자료만 재시도한다', async () => {
  const selected = ['first', 'failed', 'last'].map(documentId => ({ itemId: 'a', documentId }))
  const calls: DocumentSelection[] = []
  const error = new Error('temporary')
  const first = await linkSelectedDocuments(selected, async choice => {
    calls.push(choice)
    if (choice.documentId === 'failed') throw error
    return { item: item('a'), preparation: summary }
  })
  assert.deepEqual(calls, selected)
  assert.deepEqual(first.linked.map(link => link.documentId), ['first', 'last'])
  assert.equal(first.failed[0].error, error)
  calls.length = 0
  const retry = await linkSelectedDocuments(first.failed, async choice => { calls.push(choice); return { item: item('a'), preparation: summary } })
  assert.deepEqual(calls.map(choice => choice.documentId), ['failed'])
  assert.equal(retry.linked.length, 1)
  assert.equal(retry.failed.length, 0)
})

test('빈 선택은 연결 요청을 만들지 않는다', async () => {
  const result = await linkSelectedDocuments([], async () => { assert.fail('빈 선택으로 요청하면 안 됨') })
  assert.deepEqual(result, { linked: [], failed: [] })
})

test('연결 후 간결한 표시에서도 유효기간·재확인 경고는 유지하며 후보를 연결됨으로 표시하지 않는다', () => {
  const render = (linkStatus: 'CONFIRMED' | 'PROPOSED') => renderToStaticMarkup(createElement(PreparationDocumentStatus, {
    document: { documentId: 'file', linkedAt: '', linkStatus, validity: 'EXPIRED', validUntil: '2026-10-31', reviewPending: true },
    hasDeadline: true, compact: true,
  }))
  assert.match(render('CONFIRMED'), /연결됨/)
  assert.match(render('CONFIRMED'), /재확인 대기/)
  assert.match(render('CONFIRMED'), /유효기간/)
  assert.match(render('CONFIRMED'), /10월 31일|2026\.10\.31|2026-10-31/)
  assert.doesNotMatch(render('PROPOSED'), /연결됨/)
})
