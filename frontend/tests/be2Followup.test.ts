import test from 'node:test'
import assert from 'node:assert/strict'
import { createElement } from 'react'
import { renderToStaticMarkup } from 'react-dom/server'
import PreparationAssignee from '../src/features/preparation/components/PreparationAssignee'
import NoticeOriginalReference from '../src/features/notices/components/NoticeOriginalReference'
import { createPreparationApi, type PreparationItem } from '../src/features/preparation/api/preparationApi'
import { canSetNotApplicable, requirementLabel, itemDeadlineInput, itemDeadlineInstant } from '../src/features/preparation/lib/serverPreparation'
import { originalMetadata, resolveNoticeDownload } from '../src/features/notices/lib/noticeHistory'
import type { OriginalAccess } from '../src/features/notices/api/noticeExtrasApi'
import { ApiError } from '../src/shared/api/httpClient'
import type { MemberDirectory } from '../src/features/preparation/model/useMemberDirectory'

const directory: MemberDirectory = { members: [{ userId: 'other', name: '관리 회원', companyRole: 'ADMIN', me: false }, { userId: 'current-user', name: '현재 회원', companyRole: 'MEMBER', me: true }], loaded: true, loading: false, error: null, reload: () => undefined }

const ok = (data: unknown) => new Response(JSON.stringify({ success: true, data, warnings: [] }), { headers: { 'Content-Type': 'application/json' } })
const access = (): OriginalAccess => ({
  noticeId: 'notice', noticeVersionId: 'v2', sourceUrl: null,
  bidNoticeNumber: 'R26-001', noticeOrder: '00', title: '검색할 공고', organization: '검토 기관',
  attachments: [{ documentId: 'file', role: 'RFP', originalName: '공고문.pdf', mimeType: 'application/pdf', byteSize: 100, sourceUrl: null, available: true, downloadUrl: 'https://example.test/file?token=temporary', expiresAt: '2026-11-09T00:05:00Z', unavailableReason: null, failureReason: null, sameContentAs: null, viewStatus: null }],
})

test('기업을 떠난 담당자는 이력 ID가 남아도 미지정으로 표시하고 재지정할 수 있다', () => {
  for (const id of ['former-user', 'current-user']) {
    const item = { assigneeUserId: id, assigneeConnected: false, version: 3 }
    const html = renderToStaticMarkup(createElement(PreparationAssignee, { item, userId: 'current-user', directory, disabled: false, update: async () => true }))
    assert.match(html, /담당자 없음\(기업을 떠난 회원\)/)
    assert.match(html, /담당자 선택/)
    assert.match(html, /role="combobox"/)
    assert.match(html, /회원을 선택합니다/)
    assert.doesNotMatch(html, /다른 팀원 담당|내 담당 항목|담당 해제/)
    assert.equal(item.assigneeUserId, id)
  }
})

test('현재 담당자·담당자 없음·구형 응답을 구분한다', () => {
  const render = (assigneeUserId: string | null, assigneeConnected?: boolean | null) => renderToStaticMarkup(createElement(PreparationAssignee, { item: { assigneeUserId, assigneeConnected, version: 1 }, userId: 'current-user', directory, disabled: false, update: async () => true }))
  assert.match(render('current-user', true), /현재 회원 \(나\)/)
  assert.doesNotMatch(render('current-user', true), /내가 담당/)
  assert.doesNotMatch(render(null, null), /담당자 미지정/)
  assert.match(render(null, null), /담당자 지정/)
  assert.match(render('other', true), /관리 회원/)
  assert.match(render('other', true), /담당자 변경/)
  assert.doesNotMatch(render('other'), /기업을 떠난 회원/)
})

test('해당 없음은 새 필드를 제공한 기본 항목에만 노출한다', () => {
  assert.equal(canSetNotApplicable({ defaultItem: true }), false)
  assert.equal(canSetNotApplicable({ defaultItem: false, notApplicable: false }), false)
  assert.equal(canSetNotApplicable({ defaultItem: true, notApplicable: false }), true)
  assert.equal(canSetNotApplicable({ defaultItem: true, notApplicable: true }), true)
  const item: Pick<PreparationItem, 'creationSource' | 'required' | 'requiredness' | 'requirednessUnconfirmed' | 'requiredCondition' | 'defaultItem' | 'notApplicable'> = { creationSource: 'NOTICE', required: true, requiredness: null, requirednessUnconfirmed: false, requiredCondition: null, defaultItem: true, notApplicable: true }
  assert.equal(requirementLabel(item).label, '해당 없음')
  assert.equal(item.required, true)
  assert.equal(requirementLabel({ ...item, notApplicable: false }).label, '필수')
})

test('해당 없음·해제 요청은 체크와 섞지 않고 항목 버전을 보내며 서버 집계를 유지한다', async () => {
  const bodies: unknown[] = []
  const server = { item: { notApplicable: true, required: true, checked: false }, preparation: { requiredCount: 0, completedRequiredCount: 0, checklistVerificationStatus: 'RECONFIRMATION_REQUIRED' } }
  const client = createPreparationApi(async (_url, options) => { bodies.push(JSON.parse(String(options?.body))); return ok(server) })
  const result = await client.updateItem('company', 'preparation', 'item', { notApplicable: true, version: 4 })
  assert.deepEqual(result, server)
  await client.updateItem('company', 'preparation', 'item', { notApplicable: false, version: 5 })
  await client.updateItem('company', 'preparation', 'item', { assigneeUserId: 'new-user', version: 6 })
  assert.deepEqual(bodies, [{ notApplicable: true, version: 4 }, { notApplicable: false, version: 5 }, { assigneeUserId: 'new-user', version: 6 }])
})

test('나라장터 링크는 원문 주소를 먼저 쓰고, 없으면 공고번호 · 차수로 만들며 검색 정보를 함께 보인다', () => {
  const notice = { bidNoticeNumber: 'OLD', currentOrder: '01', title: '상세 공고', organization: null }
  const html = renderToStaticMarkup(createElement(NoticeOriginalReference, { access: access(), notice }))
  assert.match(html, /bidPbancNo=R26-001&amp;bidPbancOrd=00/)
  assert.match(html, /이 공고 나라장터에서 열기/)
  for (const value of ['R26-001', '검색할 공고', '검토 기관', '공고번호 복사']) assert.ok(html.includes(value), value)
  assert.doesNotMatch(html, /OLD|상세 공고/)
  const fallback = renderToStaticMarkup(createElement(NoticeOriginalReference, { access: null, notice }))
  assert.match(fallback, /bidPbancNo=OLD&amp;bidPbancOrd=01/)
  assert.match(fallback, /확인 필요/)
  const source = renderToStaticMarkup(createElement(NoticeOriginalReference, { access: access(), notice, source: 'https://www.g2b.go.kr/source' }))
  assert.match(source, /href="https:\/\/www\.g2b\.go\.kr\/source"/)
  // 차수를 모르면 000을 지어내지 않고 나라장터 첫 화면으로
  const noOrder = renderToStaticMarkup(createElement(NoticeOriginalReference, { access: null, notice: { ...notice, currentOrder: null } }))
  assert.doesNotMatch(noOrder, /bidPbancOrd/)
  assert.match(noOrder, /href="https:\/\/www\.g2b\.go\.kr\/"[^>]*>나라장터 열기/)
  const escaped = renderToStaticMarkup(createElement(NoticeOriginalReference, { access: { ...access(), title: '<script>alert(1)</script>' }, notice }))
  assert.doesNotMatch(escaped, /<script>/)
})

test('원문 표시 상태에 임시 다운로드 URL을 남기지 않는다', () => {
  const metadata = originalMetadata(access())
  assert.equal(metadata.bidNoticeNumber, 'R26-001')
  assert.doesNotMatch(JSON.stringify(metadata), /token=temporary|downloadUrl|expiresAt/)
})

test('PDF 변환 첨부는 변환본 URL로 내려받고 두 서명 URL 모두 목록에서 제외한다', async () => {
  const response = access()
  const pdfUrl = 'https://example.test/converted.pdf?token=preview'
  const originalUrl = 'https://example.test/original.hwp?token=source'
  response.attachments[0] = {
    ...response.attachments[0], originalName: '공고문.hwp', mimeType: 'application/x-hwp',
    downloadFormat: 'PDF', downloadUrl: pdfUrl, originalDownloadUrl: originalUrl,
  }
  const listings = [originalMetadata(response)]
  const download = await resolveNoticeDownload({ original: async () => response }, 'notice', 'v2', 'file', undefined, listing => listings.push(listing))
  assert.equal(download.url, pdfUrl)
  assert.equal(listings.length, 2)
  for (const { attachments: [file] } of listings) {
    assert.equal(file.originalName, '공고문.hwp')
    assert.equal(file.downloadFormat, 'PDF')
    for (const key of ['downloadUrl', 'originalDownloadUrl', 'expiresAt']) assert.equal(Object.hasOwn(file, key), false, key)
  }
})

test('다운로드마다 URL을 재발급하고 버전이 바뀌면 다른 파일로 대체하지 않는다', async () => {
  let calls = 0
  const client = { original: async () => { const result = access(); result.attachments[0].downloadUrl = `https://example.test/file?token=${++calls}`; return result } }
  assert.deepEqual(await resolveNoticeDownload(client, 'notice', 'v2', 'file'), { url: 'https://example.test/file?token=1', name: '공고문.pdf' })
  assert.equal((await resolveNoticeDownload(client, 'notice', 'v2', 'file')).url, 'https://example.test/file?token=2')
  await assert.rejects(resolveNoticeDownload(client, 'notice', 'v1', 'file', undefined, () => assert.fail('다른 차수 표시')),
    error => error instanceof ApiError && error.status === 412)
})

test('원본을 다시 발급할 수 없으면 최신 첨부 상태와 나라장터 대체 링크를 표시 상태에 반영한다', async () => {
  const latest = access()
  const file = latest.attachments[0]
  Object.assign(file, { available: false, downloadUrl: null, expiresAt: null, unavailableReason: 'STORAGE_UNAVAILABLE', sourceUrl: 'https://www.g2b.go.kr/file' })
  const listings: ReturnType<typeof originalMetadata>[] = []
  const controller = new AbortController()
  const client = { original: async (_id: string, signal?: AbortSignal) => { assert.equal(signal, controller.signal); return latest } }
  await assert.rejects(resolveNoticeDownload(client, 'notice', 'v2', 'file', controller.signal, listing => listings.push(listing)), /원본 파일/)
  assert.deepEqual(listings, [originalMetadata(latest)])
  assert.doesNotMatch(JSON.stringify(listings), /downloadUrl|expiresAt/)

  controller.abort()
  await assert.rejects(resolveNoticeDownload(client, 'notice', 'v2', 'file', controller.signal, () => assert.fail('취소된 요청 반영')),
    { name: 'AbortError' })
})

test('항목 기한 입력은 브라우저 시간대와 무관하게 한국 시간으로 왕복한다', () => {
  assert.equal(itemDeadlineInput('2026-11-08T17:30:00Z'), '2026-11-09T02:30')
  assert.equal(itemDeadlineInstant('2026-11-09T02:30'), '2026-11-08T17:30:00.000Z')
  assert.equal(itemDeadlineInput(null), '')
  assert.equal(itemDeadlineInstant(''), undefined)
})
