import test from 'node:test'
import assert from 'node:assert/strict'
import { processingOf, processingNote, directInputAt, type WorkspaceDocument, type Processing } from '../src/features/documents/lib/documents'

const document = (reason: string, status: Processing['status'] = 'UNSUPPORTED') => ({
  id: 'synthetic', name: '자료.pdf', kind: 'PROJECT_EVIDENCE', remote: {
    processing: { status, reason, nextAction: 'REPROCESS', directInputSection: null, candidateCount: null },
  },
} as WorkspaceDocument)

test('마스킹 미지원은 글자 없음과 구분하고 직접 입력을 안내한다', () => {
  const file = document('MASKING_UNSUPPORTED')
  const processing = processingOf(file)!
  assert.equal(processing.nextAction, 'DIRECT_INPUT')
  assert.match(processingNote(file, processing), /안전하게 가릴 수 없어/)
  assert.doesNotMatch(processingNote(file, processing), /글자를 찾지 못한/)
  assert.equal(directInputAt(processing)?.to, '/company?tab=records')
})

test('보안 거절과 옛 SECURITY 코드도 다시 읽기 대신 직접 입력으로 보낸다', () => {
  for (const reason of ['TRANSMISSION_SECURITY_REJECTED', 'SECURITY_INPUT_RESTRICTED', 'SECURITY_UNCLASSIFIED_INPUT']) {
    const file = document(reason, 'FAILED')
    const processing = processingOf(file)!
    assert.equal(processing.status, 'UNSUPPORTED')
    assert.equal(processing.nextAction, 'DIRECT_INPUT')
    assert.match(processingNote(file, processing), /직접 입력/)
  }
})

test('일반 처리 실패와 실제 글자 없음 안내는 유지한다', () => {
  const transient = processingOf(document('EXTRACTION_FAILED', 'FAILED'))!
  assert.equal(transient.status, 'FAILED')
  assert.equal(transient.nextAction, 'REPROCESS')
  const noText = document('NO_READABLE_TEXT')
  assert.match(processingNote(noText, processingOf(noText)!), /글자를 찾지 못한/)
})
