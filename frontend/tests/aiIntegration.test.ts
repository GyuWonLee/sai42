import assert from 'node:assert/strict'
import test from 'node:test'
import { createElement } from 'react'
import { renderToStaticMarkup } from 'react-dom/server'
import { informationResponseText, informationStatusLabel, documentNeedsRefresh } from '../src/features/chat/lib/chatInformation'
import { taskCoverageText, taskResultLabel } from '../src/features/notices/lib/noticeReviewPresentation'
import { excludedScoreText } from '../src/features/notices/lib/noticeFitScore'
import NoticeAnalysisNotices from '../src/features/notices/components/NoticeAnalysisNotices'
import { createReviewPreview } from '../src/features/notices/data/noticeReviewPreview'

test('APPLIED statements, document uploads and replayed responses never imply a profile write', () => {
  assert.doesNotMatch(informationResponseText({ requestId: 'r', status: 'ANSWERED', applicationStatus: 'APPLIED', statementRecorded: true, profileApplied: false }), /회사 정보에 반영했습니다/)
  assert.match(informationResponseText({ requestId: 'r', status: 'ANSWERED', profileApplied: true }), /회사 정보에 반영했습니다/)
  assert.match(informationResponseText({ requestId: 'r', status: 'OPEN', applicationStatus: 'PENDING', nextAction: 'DOCUMENT_PROCESSING_AND_CONFIRMATION' }), /별도로 진행/)
  assert.match(informationResponseText({ requestId: 'r', status: 'ANSWERED', replayed: true }), /이미 접수/)
  assert.match(informationResponseText({ requestId: 'r', status: 'OPEN', applicationStatus: 'NOT_APPLICABLE' }), /정보 부족 상태는 유지/)
})

test('document extraction completion is separate from review and profile application', () => {
  assert.equal(informationStatusLabel('NOT_SEPARATELY_RECORDED'), '별도 상태 제공 안 됨')
  assert.equal(informationStatusLabel('PARTIALLY_APPLIED'), '일부 반영')
  assert.equal(informationStatusLabel('FUTURE_STATE'), '상태 확인 필요')
  const status = { documentId: 'd', uploadStatus: 'UPLOADED', processingStatus: 'READY', parsingStatus: 'NOT_SEPARATELY_RECORDED', extractionStatus: 'SUCCEEDED', confirmationStatus: 'PENDING', profileApplicationStatus: 'NOT_APPLIED' }
  assert.equal(documentNeedsRefresh(status), false)
  assert.equal(documentNeedsRefresh({ ...status, extractionStatus: 'PROCESSING' }), true)
  assert.equal(documentNeedsRefresh({ ...status, profileApplicationStatus: 'PENDING' }), true)
})

test('task coverage separates comparable, evidenced and non-comparable tasks including explicit zero', () => {
  const old = { totalTaskCount: 4, comparableTaskCount: 3, ratio: .75 }
  assert.equal(taskCoverageText(old), '핵심 과업 4개 중 3개 비교 가능')
  assert.equal(taskCoverageText({ ...old, evidencedTaskCount: 1, nonComparableTaskCount: 1 }), '핵심 과업 4개 중 1개 실적 근거 있음 · 1개 비교 불가')
  assert.equal(taskCoverageText({ ...old, evidencedTaskCount: 0, nonComparableTaskCount: 1 }), '핵심 과업 4개 중 0개 실적 근거 있음 · 1개 비교 불가')
  assert.equal(taskResultLabel({ relevance: null, comparable: false }), '비교 불가')
  assert.equal(taskResultLabel({ relevance: 'NO_EVIDENCE', comparable: true }), '관련 실적 없음')
})

test('excluded evaluation items show known count and points without guessing absent points or normalizing scores', () => {
  const score = { official: 40, bonus: 2, total: 42, notEvaluableItemCount: 2, notEvaluablePoints: 20 }
  assert.equal(excludedScoreText(score), '평가 불가 2개 항목(20점) 제외')
  assert.equal(excludedScoreText({ ...score, notEvaluablePoints: null }), '평가 불가 2개 항목 제외')
  assert.equal(excludedScoreText({ ...score, notEvaluableItemCount: 0 }), null)
  assert.equal(excludedScoreText(null), null)
})

test('bounded AI input notice displays only for an available analysis result', () => {
  const analysis = createReviewPreview('review-priority', 'n', 'v')
  analysis.recommendation!.taskFitCoverage.inputLimit = { type: 'PROJECTS_EXCLUDED', totalProjectCount: 250, sentProjectCount: 100, shortenedProjectCount: 10, message: '실적이 많아 최근 실적 100건만 비교했습니다(전체 250건).' }
  assert.match(renderToStaticMarkup(createElement(NoticeAnalysisNotices, { analysis })), /최근 실적 100건만 비교/)
  assert.doesNotMatch(renderToStaticMarkup(createElement(NoticeAnalysisNotices, { analysis: { ...analysis, currentValidity: 'INVALIDATED' } })), /최근 실적 100건만 비교/)
})
