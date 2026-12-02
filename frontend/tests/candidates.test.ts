import assert from 'node:assert/strict'
import test from 'node:test'
import { correctedValue, ready, sameCompany, shown } from '../src/features/documents/lib/candidates'
import type { Candidate } from '../src/features/documents/api/documentApi'

const field = (value: string | number | null) => ({ value, fieldStatus: 'EXTRACTED', sourceText: null, reviewReasons: null, rejectedReason: null })
const project = (fields: Record<string, string | number | null>): Candidate => ({ candidateId: 'c1', type: 'PROJECT', aiStatus: null, decidable: true, decision: null, profileItemId: null, fields: Object.fromEntries(Object.entries(fields).map(([k, v]) => [k, field(v)])) })
const cert: Candidate = { ...project({ certificationName: 'ISMS-P' }), type: 'CERTIFICATION' }

test('고쳐서 맞음은 바뀐 칸만, 금액은 숫자로, 비운 칸은 null로 보낸다(6.13)', () => {
  const c = project({ projectName: '상담 시스템 구축', totalAmount: 410000000, client: '국민건강보험공단' })
  assert.deepEqual(correctedValue(c, { decision: 'CORRECT', corrected: { projectName: '상담 시스템 구축', totalAmount: '300,000,000원', client: '' } }), { totalAmount: 300000000, client: null })
})

test('사업명을 못 읽은 실적은 맞음으로 보낼 수 없고, 고쳐서 사업명을 넣어야 한다', () => {
  const c = project({ projectName: null, client: '조달청' })
  assert.equal(ready(c, { decision: 'ACCEPT', corrected: {} }), false)
  assert.equal(ready(c, { decision: 'CORRECT', corrected: { client: '조달청 본청' } }), false)
  assert.equal(ready(c, { decision: 'CORRECT', corrected: { projectName: '전자조달 고도화' } }), true)
  assert.equal(ready(c, { decision: 'REJECT', corrected: {} }), true)
})

test('인증은 맞음 · 고쳐서 맞음에 인증 종류가 있어야 보낸다', () => {
  assert.equal(ready(cert, { decision: 'ACCEPT', corrected: {} }), false)
  assert.equal(ready(cert, { decision: 'ACCEPT', corrected: {}, certType: 'ISMS_P' }), true)
  assert.equal(ready(cert, { decision: 'REJECT', corrected: {} }), true)
})

test('문서의 회사 이름은 (주) · 주식회사 · 띄어쓰기를 빼고 우리 회사와 견준다', () => {
  assert.equal(sameCompany('(주)포티투마루', '주식회사 포티투마루'), true)
  assert.equal(sameCompany('포티투마루랩 주식회사', '포티투마루'), false)
  assert.equal(shown('totalAmount', 410000000), '410,000,000원')
  assert.equal(shown('shareRate', 0.4), '40%')
  assert.equal(shown('performanceStatus', 'COMPLETED'), '수행 완료')
})
