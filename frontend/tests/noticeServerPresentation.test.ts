import assert from 'node:assert/strict'
import test from 'node:test'
import { createElement } from 'react'
import { renderToStaticMarkup } from 'react-dom/server'
import NoticeListDeadline from '../src/features/notices/components/NoticeListDeadline'
import NoticeAnalysisNotices from '../src/features/notices/components/NoticeAnalysisNotices'
import NoticeServiceScope from '../src/features/notices/components/NoticeServiceScope'
import type { NoticeAnalysisDetail } from '../src/features/notices/api/noticeAnalysisApi'
import { canRecordNoticeRead } from '../src/features/notices/lib/noticeReadAccess'
import { noticeJointContractFacts } from '../src/features/notices/lib/noticeJointContract'

test('마감 날짜가 있어도 취소·마감 상태와 잠정 여부를 함께 표시한다', () => {
  for (const [status, label] of [['CANCELLED', '취소'], ['CLOSED', '마감']] as const) {
    const html = renderToStaticMarkup(createElement(NoticeListDeadline, { notice: { status, representativeDeadline: { type: 'APPLICATION', at: '2026-12-02T09:00:00Z', provisional: true } } }))
    assert.match(html, new RegExp(`data-state="${status}">${label}`))
    assert.match(html, /잠정/)
    assert.match(html, /dateTime="2026-12-02T09:00:00Z"/)
  }
})

test('마감 미확정과 UNKNOWN 상태를 진행·제한 없음으로 바꾸지 않는다', () => {
  const html = renderToStaticMarkup(createElement(NoticeListDeadline, { notice: { status: 'UNKNOWN', representativeDeadline: null } }))
  assert.match(html, /상태 확인 필요/)
  assert.match(html, /마감 확인 필요/)
  assert.doesNotMatch(html, /진행 중|지원 가능/)
})

test('열람 기록은 연결 회원과 관리자 후보만 호출 가능하다', () => {
  assert.equal(canRecordNoticeRead('verified'), true)
  assert.equal(canRecordNoticeRead('candidate'), true)
  for (const state of ['joining', 'detached', undefined] as const) assert.equal(canRecordNoticeRead(state), false)
})

test('분야 분류의 정상·빈 값은 반복 배지를 만들지 않고 예외 사유만 표시한다', () => {
  const scope = { status: 'IN_SERVICE_SCOPE' as const, reason: '공공 SW', businessFieldCodes: ['SW'], rulesVersion: '1' }
  assert.equal(renderToStaticMarkup(createElement(NoticeServiceScope, { scope, detailed: true })), '')
  assert.equal(renderToStaticMarkup(createElement(NoticeServiceScope, { scope: null })), '')
  const html = renderToStaticMarkup(createElement(NoticeServiceScope, { scope: { ...scope, status: 'OUT_OF_SERVICE_SCOPE', reason: '건설 분야' }, detailed: true }))
  assert.match(html, /서비스 범위 밖/)
  assert.match(html, /건설 분야/)
  assert.doesNotMatch(html, /자격|미충족/)
})

test('공동수급은 제공된 원문 필드만 보여 주고 빈 값을 허용·제한 없음으로 채우지 않는다', () => {
  assert.deepEqual(noticeJointContractFacts(null), [])
  assert.deepEqual(noticeJointContractFacts({}), [])
  assert.deepEqual(noticeJointContractFacts({ available: false, methodName: '이전 값' }), [])
  for (const methodName of ['(없음)공동수급불허', ' 공동수급  허용\n(3개사 이하) ']) {
    assert.deepEqual(noticeJointContractFacts({ methodName }), [{ label: '공동수급 방식', value: methodName }])
  }
  assert.deepEqual(noticeJointContractFacts({ methodName: '  ', cmmnSpldmdMethdNm: null }), [])
  assert.deepEqual(noticeJointContractFacts({ methodName: '  ', cmmnSpldmdMethdNm: '(없음)공동수급불허' }), [
    { label: '공동수급 방식', value: '(없음)공동수급불허' },
  ])
  assert.deepEqual(noticeJointContractFacts({ methodName: '공동이행', agreementCloseAt: '2026-12-01 18:00', agreementReceiptMethod: '전자문서', memberCount: '3', memberRegionLimited: 'N', dutyRegions: ['서울', '경기'], regionDutyRate: '49%' }), [
    { label: '공동수급 방식', value: '공동이행' }, { label: '협정서 접수 마감', value: '2026-12-01 18:00' },
    { label: '협정서 접수 방식', value: '전자문서' }, { label: '공동수급 구성원 수', value: '3' },
    { label: '구성원 지역 제한', value: '없음' }, { label: '의무 공동수급 지역', value: '서울 · 경기' }, { label: '지역 의무 비율', value: '49%' },
  ])
})

test('정정 신호 객체에서 변경 항목만 표시하며 미지의 코드와 중복을 처리한다', () => {
  const analysis: NoticeAnalysisDetail = { analysisId: 'a', currentValidity: 'CURRENT', jobStatus: 'SUCCEEDED', pendingNoticeCorrection: { order: '002', detectedAt: '2026-11-09T03:00:00Z', changedFields: ['schedule/BID_CLOSE', 'amount/ESTIMATED_PRICE', 'documents', 'documents', 'new/field', 'constructor'] } }
  const html = renderToStaticMarkup(createElement(NoticeAnalysisNotices, { analysis }))
  assert.match(html, /정정 전 공고 기준/)
  assert.match(html, /입찰 마감 일시 · 추정가격 · 첨부 문서 · 기타 항목/)
  assert.equal((html.match(/첨부 문서/g) ?? []).length, 1)
  assert.doesNotMatch(html, /disabled|button/)
  assert.equal(renderToStaticMarkup(createElement(NoticeAnalysisNotices, { analysis: { ...analysis, pendingNoticeCorrection: null } })), '')
})

test('핵심 과업 0건은 분석 전·일부 미확정과 구분하고 비율을 계산하지 않는다', () => {
  const base: NoticeAnalysisDetail = { analysisId: 'a', currentValidity: 'CURRENT', jobStatus: 'SUCCEEDED', recommendation: { group: 'ENRICHMENT_REQUIRED', eligibilityStatus: 'SATISFIED', taskFit: 'UNDETERMINED', taskFitCoverage: { comparableTaskCount: 0, totalTaskCount: 0, ratio: null } } }
  const render = (analysis: NoticeAnalysisDetail) => renderToStaticMarkup(createElement(NoticeAnalysisNotices, { analysis }))
  assert.match(render(base), /핵심 과업이 없는 공고/)
  assert.match(render({ ...base, currentValidity: 'REVIEW_REQUIRED' }), /핵심 과업이 없는 공고/)
  assert.equal(render({ ...base, analysisId: null, currentValidity: 'NO_RESULT', recommendation: null }), '')
  assert.equal(render({ ...base, recommendation: { ...base.recommendation!, taskFitCoverage: { comparableTaskCount: 0, totalTaskCount: 2, ratio: 0 } } }), '')
  assert.equal(render({ ...base, recommendation: { ...base.recommendation!, taskFit: 'HIGH' } }), '')
  assert.doesNotMatch(render(base), /0%|NaN|자격 미충족/)
})
