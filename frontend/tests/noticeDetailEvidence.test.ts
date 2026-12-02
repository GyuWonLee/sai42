import assert from 'node:assert/strict'
import test from 'node:test'
import { NOTICES } from '../src/features/notices/data/notices'
import { CONTRACTS, contractAmount } from '../src/features/company/data/company'
import { noticeEvidence, evidenceUrl } from '../src/features/notices/lib/noticeEvidence'
import { noticeSkillEvidence } from '../src/features/notices/lib/noticeSkillEvidence'

const notice = NOTICES.find(n => n.id === 'n2')!

test('공개 상세의 문서 선택에 회사 자격·실적·분석 근거가 섞이지 않는다', () => {
  const refs = noticeEvidence(notice, false)
  assert.ok(refs.some(ref => ref.id === 'purpose'))
  assert.ok(refs.some(ref => ref.id.startsWith('qual-')))
  assert.equal(refs.filter(ref => /^(company-qual-|record-|task-evidence-)/.test(ref.id)).length, 0)
})

test('사용할 수 없는 자격 근거는 팝업과 문서 선택 양쪽에서 제외한다', () => {
  for (const access of ['BLOCKED', 'DELETED', 'NOT_FOUND', 'LOOKUP_FAILED'] as const) {
    const n = { ...notice, quals: notice.quals.map((q, index) => index === 1 ? { ...q, evidenceAccess: access } : q) }
    const refs = noticeEvidence(n, true)
    assert.ok(refs.some(ref => ref.id === 'qual-0'))
    assert.ok(!refs.some(ref => ref.id === 'qual-1' || ref.id === 'company-qual-1'))
    assert.ok(!refs.some(ref => ref.text === n.quals[1].clause))
  }
})

test('원문 접근 불가 상태에서는 저장된 URL이 있어도 외부 링크를 만들지 않는다', () => {
  const n = { ...notice, sourceAvailable: false, files: notice.files.map(f => ({ ...f, url: 'https://example.com/source.pdf' })) }
  assert.ok(noticeEvidence(n, true).every(ref => !evidenceUrl(ref)))
})

test('상세 근거도 공동수급 전체 금액과 회사 귀속 금액을 구분한다', () => {
  const n = NOTICES.find(item => item.id === 'n9')!
  const refs = noticeEvidence(n, true)
  for (const id of n.recordIds) {
    const record = CONTRACTS.find(item => item.id === id)!
    const ref = refs.find(item => item.id === 'record-' + id)!
    const amount = contractAmount(record)
    assert.ok(ref.text.includes(amount.main))
    if (amount.total) assert.ok(ref.text.includes(amount.total))
  }
})

test('기술 조건과 과업의 연결 데이터가 없으면 자격 충족만으로 경험을 체크하지 않는다', () => {
  assert.ok(notice.quals.every(q => q.state === '충족'))
  for (let index = 0; index < notice.outline.skills.length; index++) {
    assert.equal(noticeSkillEvidence(notice, index, true).confirmed, false)
  }
})

test('쪽 정보 없는 근거에 임의의 페이지를 붙이지 않고 안전한 문서 URL만 사용한다', () => {
  const purpose = noticeEvidence(notice).find(ref => ref.id === 'purpose')!
  assert.equal(purpose.page, undefined)
  assert.equal(evidenceUrl({ ...purpose, url: 'javascript:alert(1)' }), undefined)
  assert.equal(evidenceUrl({ ...purpose, url: 'https://example.com/rfp.pdf', page: 4 }), 'https://example.com/rfp.pdf#page=4')
})
