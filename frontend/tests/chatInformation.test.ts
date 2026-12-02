import assert from 'node:assert/strict'
import test from 'node:test'
import { informationResponseText, informationStatusLabel, documentNeedsRefresh } from '../src/features/chat/lib/chatInformation'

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
