import assert from 'node:assert/strict'
import test from 'node:test'
import { NOTICES } from '../src/features/notices/data/notices'
import type { WorkspaceDocument } from '../src/features/documents/lib/documents'
import { preparationChecklistRows } from '../src/features/preparation/lib/preparationChecklistPreview'

const notice = NOTICES.find(item => item.id === 'n1')!
const registration = 'd:경쟁입찰참가자격 등록증'
const file: WorkspaceDocument = { id: 'registration-file', name: '경쟁입찰참가자격 등록증.pdf', kind: 'CERTIFICATE', file: new Blob(['example']), updatedAt: '2026-10-21T00:00:00Z', reviewedAt: '2026-10-21T00:00:00Z' }

test('자격 충족과 관련 실적만으로 서류 준비를 자동 완료하지 않는다', () => {
  const rows = preparationChecklistRows(notice, { checked: [] })
  assert.ok(rows.some(row => row.id === registration))
  assert.ok(rows.some(row => row.label === '소프트웨어사업자 신고 확인자료'))
  assert.ok(rows.every(row => !row.checked && !row.found))
})

test('확인을 마친 실제 자료만 자동 체크하고 처리 중·실패 자료는 제외한다', () => {
  for (const processing of ['processing', 'failed', 'done'] as const) {
    const row = preparationChecklistRows(notice, { checked: [], files: [{ ...file, processing }] }).find(row => row.id === registration)!
    assert.equal(row.checked, processing === 'done')
    assert.equal(!!row.found, processing === 'done')
  }
})

test('직접 체크와 추가 항목은 보존하고 정정 재확인 항목은 완료에서 뺀다', () => {
  const options = { checked: [registration, 'd:가격 입찰서', 'u:pt'], pending: ['d:가격 입찰서'], custom: [{ id: 'u:pt', label: '발표 자료', optional: false, by: '담당자' }] }
  const rows = preparationChecklistRows(notice, options)
  assert.equal(rows.find(row => row.id === registration)?.checked, true)
  assert.equal(rows.find(row => row.id === 'd:가격 입찰서')?.checked, false)
  assert.equal(rows.find(row => row.id === 'u:pt')?.checked, true)
  assert.equal(preparationChecklistRows(notice, { checked: [] }).find(row => row.id === registration)?.checked, false)
})

test('사전규격에는 입찰 제출 서류나 필수 자격 증빙을 추가하지 않는다', () => {
  const preliminary = NOTICES.find(item => item.id === 'n2')!
  const rows = preparationChecklistRows(preliminary, { checked: [] })
  assert.ok(rows.length > 0)
  assert.ok(rows.every(row => row.optional))
  assert.equal(rows.some(row => row.label === '가격 입찰서' || row.id === registration), false)
})
