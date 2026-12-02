import test from 'node:test'
import assert from 'node:assert/strict'
import { createElement } from 'react'
import { renderToStaticMarkup } from 'react-dom/server'
import NoticeApiSummary from '../src/features/notices/components/NoticeApiSummary'
import NoticeListDeadline from '../src/features/notices/components/NoticeListDeadline'
import type { NoticeApiDetail } from '../src/features/notices/api/noticeApi'
import type { HiddenNoticeItem } from '../src/features/notices/api/hiddenNoticeApi'
import { hiddenNoticeRow } from '../src/features/notices/lib/hiddenNoticePresentation'
import { attachmentViewLabel, distinctHistoricalAttachments } from '../src/features/notices/lib/noticeHistory'

test('BID_CLOSE는 확정 입찰 마감으로 표시하고 잠정이라는 문구를 붙이지 않는다', () => {
  const html = renderToStaticMarkup(createElement(NoticeListDeadline, { notice: { status: 'OPEN', representativeDeadline: { type: 'BID_CLOSE', at: '2026-11-12T15:30:00Z', provisional: false } } }))
  assert.match(html, /입찰 마감/)
  assert.match(html, /11\. 13\./)
  assert.doesNotMatch(html, /대표 일정|신청 마감|잠정/)
})

test('사업 목적은 구형 응답에 값이 남아도 표시하지 않고 현재 공개 요약·과업만 표시한다', () => {
  const notice: NoticeApiDetail = {
    noticeId: 'n', bidNoticeNumber: null, currentVersionId: 'v2', currentOrder: '002', title: '공고', organization: null,
    status: 'OPEN', amount: null, representativeDeadline: null, oneLineSummary: null,
    basicSummary: { purpose: '이전 사업 목적', majorTasks: [] }, schedules: [], restrictions: [], jointContract: {}, originalUrl: null, applicationUnits: [], updatedAt: null,
  }
  const render = (n: NoticeApiDetail) => renderToStaticMarkup(createElement(NoticeApiSummary, { notice: n }))
  assert.equal(render(notice), '')
  const current = { ...notice, oneLineSummary: { summaryId: 'summary', noticeVersionId: 'v2', text: '공개 요약' }, basicSummary: { ...notice.basicSummary, majorTasks: ['검색 구축', '', '  '] } }
  assert.match(render(current), /사업 요약/)
  assert.match(render(current), /공개 요약/)
  assert.match(render(current), /검색 구축/)
  assert.doesNotMatch(render(current), /사업 목적|이전 사업 목적/)
  assert.doesNotMatch(render({ ...current, oneLineSummary: { ...current.oneLineSummary, noticeVersionId: 'v1' } }), /공개 요약|>사업 요약</)
})

test('숨긴 공고는 서버 상태를 따르고 UNKNOWN·null을 마감일로 진행 또는 마감 처리하지 않는다', () => {
  const base: HiddenNoticeItem = { noticeId: 'n', hiddenAt: '', accessible: true, notice: { bidNoticeNumber: 'R26', currentVersionId: 'v2', title: '공고', cancelled: false, organization: '서버 기관', status: 'UNKNOWN', statusReason: '검토 중', representativeDeadline: { type: 'BID_CLOSE', at: '2020-01-01T15:30:00Z', provisional: false } } }
  assert.equal(hiddenNoticeRow(base).group, 'unknown')
  assert.equal(hiddenNoticeRow(base).deadline, '2020-01-02')
  assert.equal(hiddenNoticeRow(base).agency, '서버 기관')
  assert.equal(hiddenNoticeRow(base).statusReason, '검토 중')
  assert.equal(hiddenNoticeRow({ ...base, notice: { ...base.notice!, status: 'OPEN' } }).group, 'open')
  assert.equal(hiddenNoticeRow({ ...base, notice: { ...base.notice!, status: 'CLOSED', representativeDeadline: null } }).group, 'closed')
  assert.equal(hiddenNoticeRow({ ...base, notice: { ...base.notice!, status: undefined, representativeDeadline: null } }).group, 'unknown')
  assert.equal(hiddenNoticeRow({ ...base, notice: { ...base.notice!, cancelled: true } }).status, 'CANCELLED')
  assert.equal(hiddenNoticeRow({ ...base, notice: null }).agency, '')
})

test('이전 첨부 중복은 현재 버전의 사용 가능한 첨부 ID에만 연결한다', () => {
  const old = [
    { documentId: 'old-1', sameContentAs: 'current-1' },
    { documentId: 'old-2', sameContentAs: 'unavailable' },
    { documentId: 'old-3', sameContentAs: 'missing' },
    { documentId: 'old-4', sameContentAs: null },
    { documentId: 'old-5', sameContentAs: 'old-4' },
  ]
  const current = [{ documentId: 'current-1', available: true }, { documentId: 'unavailable', available: false }]
  assert.deepEqual(distinctHistoricalAttachments(old, current).map(f => f.documentId), ['old-2', 'old-3', 'old-4', 'old-5'])
  assert.deepEqual(distinctHistoricalAttachments(old, []), old)
})

test('HWP 등 변환 대상은 준비 완료로 과장하지 않고 내용 판별 전의 null도 유지한다', () => {
  assert.equal(attachmentViewLabel('CONVERSION_PENDING'), '변환 후 보기')
  assert.equal(attachmentViewLabel('CONVERSION_PROCESSING'), '변환 중')
  assert.equal(attachmentViewLabel('CONVERSION_READY'), '미리보기 준비됨')
  assert.match(attachmentViewLabel('CONVERSION_FAILED')!, /변환 실패/)
  assert.match(attachmentViewLabel('NOT_SUPPORTED')!, /미리보기 미지원/)
  assert.equal(attachmentViewLabel(null), null)
  assert.equal(attachmentViewLabel('constructor'), null)
})
