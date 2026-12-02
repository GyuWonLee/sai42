import assert from 'node:assert/strict'
import test from 'node:test'
import { CONTRACTS, contractAmount } from '../src/features/company/data/company'
import { NOTICES } from '../src/features/notices/data/notices'
import { recommendationRecords } from '../src/features/notices/lib/recommendations'
import { applyAnswers, applyInquiries, withoutCompanyEvidence } from '../src/features/notices/lib/noticeAnswers'
import { answerFor } from '../src/features/chat/lib/noticeQuestions'
import { taskMatchLabel } from '../src/features/notices/lib/noticeFormat'
import { evaluationDocumentAction } from '../src/features/notices/lib/evaluationGuide'
import { nextRequiredTask, prepItems } from '../src/features/preparation/lib/preparation'

const notice = (id: string) => NOTICES.find(n => n.id === id)!

test('같은 분야여도 해당 공고에 연결한 실적만 센다: 경기도 1건, 서울특별시 2건', () => {
  assert.deepEqual(recommendationRecords(notice('n4'), true).map(r => r.id), ['klri-search'])
  assert.deepEqual(recommendationRecords(notice('n2'), true).map(r => r.id), ['klri-search', 'moj-qa'])
  assert.match(notice('n4').quals.find(q => q.name.startsWith('최근'))!.evidence, /계약 1건/)
  assert.equal(notice('n4').status, 'no', '실적 보유가 지역 제한을 해소하지 않는다')
})

test('전체 공고의 실적 건수·명세·평가 근거는 존재하는 고유 계약에 연결된다', () => {
  const expected = [2, 2, 2, 1, 1, 2, 2, 2, 1, 0, 1, 0, 0, 0, 1, 0, 1, 2, 2, 2]
  for (const [index, n] of NOTICES.entries()) {
    const records = recommendationRecords(n, true)
    assert.equal(records.length, expected[index], n.id)
    assert.equal(new Set(n.recordIds).size, n.recordIds.length)
    assert.ok(n.recordIds.every(id => CONTRACTS.some(record => record.id === id)))
    const evalRecords = n.evals.find(e => e.item === '유사 사업 수행 실적')!.links
    assert.deepEqual(evalRecords.map(link => link.recordId), records.map(record => record.id))
    assert.ok(n.tasks.every(task => (task.recordIds ?? []).every(id => n.recordIds.includes(id))))
    for (const record of records) {
      assert.ok(evalRecords.some(link => link.title.includes(record.title)))
      // 조건 0건이 정상으로 확인된 공고는 실적 조건이 없어 조건 근거에 계약이 붙지 않는다
      if (!n.conditionsVerifiedNone) assert.ok(n.quals.some(qual => qual.evidence.includes(record.title)))
    }
  }
})

test('2건 요약은 숨긴 대표 1건이 아니라 두 계약명을 대화에서도 모두 제공한다', () => {
  const n = notice('n1'), answer = answerFor(n, '관련 실적은 몇 건이고 어떤 사업이야?')
  assert.match(answer.text, /유사 실적 2건/)
  assert.match(answer.text, /AI 민원 상담 챗봇 고도화/)
  assert.match(answer.text, /지능형 상담 시스템 구축/)
  assert.doesNotMatch(answer.text, /외 1건/)
  assert.match(n.why, /2024년/)
  assert.doesNotMatch(n.why, /작년/)
})

test('공동수급 데이터 실적을 디지털 트윈 수행 경험으로 바꾸지 않는다', () => {
  const n = notice('n9'), [record] = recommendationRecords(n, true)
  assert.equal(record.id, 'nia-data')
  assert.equal(record.note, '공동수급 대표사')
  assert.equal(n.status, 'conditional')
  assert.equal(n.tasks[0].result, '불일치')
  assert.deepEqual(n.tasks[0].recordIds, [])
  assert.deepEqual(n.evals.find(e => e.item === '유사 시스템 구축 경험')!.links, [])
  assert.match(answerFor(n, '관련 실적 알려줘').text, /공동수급 대표사/)
})

test('공동수급 실적은 전체 계약금이 아니라 우리 몫을 금액으로 보인다', () => {
  const record = CONTRACTS.find(c => c.id === 'nia-data')!
  assert.deepEqual(contractAmount(record), { main: '우리 몫 3.6억 원', total: '전체 9억 원 · 지분 40%' })
  assert.deepEqual(contractAmount({ ...record, share: { rate: null, attributed: null } }), { main: '우리 몫 미확인', total: '전체 9억 원' })
  assert.deepEqual(contractAmount(CONTRACTS.find(c => c.id === 'nhis-consultation')!), { main: '4.1억 원' })
})

test('회사소개서만 있는 영상 분석 공고는 실적 0건·자격 확인 필요다', () => {
  const n = notice('n10')
  assert.equal(n.status, 'check')
  assert.equal(n.quals.filter(q => q.state === '정보 부족').length, 1)
  assert.deepEqual(recommendationRecords(n, true), [])
  assert.equal(taskMatchLabel(n.tasks[0].result, n.tasks[0].strength), '기술 자료만 확인')
  assert.equal(n.evals.find(e => e.item === '유사 사업 수행 실적')!.links.length, 0)
  assert.doesNotMatch(n.why, /자격은 충족/)
  assert.match(answerFor(n, '자격은 어때?').text, /영상 분석 시스템 구축 실적: 입력 필요/)
  assert.equal(nextRequiredTask(n, [])?.group, '참여 자격')
})

test('자격 상태는 전체 공고의 실제 조건과 일치한다', () => {
  for (const n of NOTICES) {
    // 조건을 하나도 찾지 못한 공고는 충족이 아니라 확인 필요(FE-02)
    // 정상으로 확인된 0건(서버 값)만 충족이다
    if (!n.quals.some(q => q.state !== '해당 없음')) { assert.ok(n.conditionsVerifiedNone ? ['active', 'conditional'].includes(n.status) : n.status === 'check', n.id); continue }
    const unmet = n.quals.some(q => q.state === '미충족')
    const pending = n.quals.some(q => q.state === '정보 부족' || q.state === '확인 필요')
    if (unmet) assert.equal(n.status, 'no', n.id)
    else if (pending) assert.equal(n.status, 'check', n.id)
    else assert.ok(['active', 'conditional'].includes(n.status), n.id)
  }
})

test('자료가 없는 신규 회사에 예시 계약·기관 문의의 예시 실적도 남기지 않는다', () => {
  for (const n of withoutCompanyEvidence(NOTICES)) {
    assert.deepEqual(recommendationRecords(n, true), [])
    assert.ok(n.tasks.every(task => task.recordIds?.length === 0))
    assert.ok(n.evals.every(item => item.links.length === 0))
    assert.ok(!prepItems(n).some(item => item.id === 'e:입찰 가격' || item.id === 'e:사업 이해도'))
    assert.ok(n.quals.every(qual => !/국민건강보험공단|서울시|실적 2건/.test(qual.evidence)))
    assert.match(answerFor(n, '관련 실적 몇 건?').text, /확인된 유사 실적은 없습니다/)
  }
})

test('인증 답변과 기관 답변은 기존 실적 건수를 늘리지 않는다', () => {
  const [isms] = applyAnswers([notice('n6')], { isms: 'yes' })
  assert.equal(isms.status, 'conditional')
  assert.deepEqual(isms.recordIds, notice('n6').recordIds)
  assert.equal(isms.tasks[0].result, '일부 대응')
  const [accepted] = applyInquiries([notice('n8')], { n8: 'yes' })
  const [rejected] = applyInquiries([notice('n8')], { n8: 'no' })
  assert.equal(accepted.status, 'active')
  assert.equal(rejected.status, 'no')
  assert.deepEqual(accepted.recordIds, notice('n8').recordIds)
  assert.deepEqual(rejected.recordIds, notice('n8').recordIds)
})

test('하나의 답변으로 다른 미확인 조건까지 자격 충족 처리하지 않는다', () => {
  const n = notice('n6')
  const withMissingRecord = { ...n, quals: n.quals.map(q => q.name.startsWith('최근') ? { ...q, state: '정보 부족' as const } : q) }
  const [answered] = applyAnswers([withMissingRecord], { isms: 'yes' })
  assert.equal(answered.status, 'check')
  assert.doesNotMatch(answered.why, /참여 자격은 충족/)
})

test('없는 공시 사업보고서·분야와 무관한 AI 특허를 평가 근거로 제시하지 않는다', () => {
  assert.ok(NOTICES.every(n => n.evals.every(e => e.links.every(link => !/사업보고서/.test(link.title)))))
  for (const id of ['n9', 'n10', 'n12', 'n13', 'n14']) {
    assert.ok(notice(id).evals.every(e => e.links.every(link => !/특허/.test(link.title))))
  }
})

test('평가 자료 동선: 실적만 자료함에 올리고, 신용 · 인력은 회사 정보에 직접 넣는다(11-05 BE1 자동 추출 범위)', () => {
  const n = notice('n1')
  const action = (item: string) => evaluationDocumentAction(n.id, n.evals.find(e => e.item === item)!)
  const evidence = new URL(action('유사 사업 수행 실적').to, 'http://local.test')
  assert.equal(evidence.pathname, '/documents')
  assert.equal(evidence.searchParams.get('notice'), n.id)
  assert.equal(evidence.searchParams.get('kind'), 'PROJECT_EVIDENCE')
  assert.equal(action('유사 사업 수행 실적').label, '실적 자료 등록')
  assert.deepEqual(action('기업 신용도'), { to: '/company?tab=finance', label: '재무 탭에서 신용등급 입력' })
  assert.deepEqual(action('사업 관리·투입 인력'), { to: '/company?tab=staff', label: '인력 정보 입력' })
})

test('자격 충족과 수행 실적 보유는 제출 서류 준비 완료를 뜻하지 않는다', () => {
  const n = notice('n1')
  assert.equal(n.status, 'active')
  assert.equal(recommendationRecords(n, true).length, 2)
  assert.equal(nextRequiredTask(n, [])?.group, '제출 서류')
  assert.equal(prepItems(n).filter(item => item.group === '제출 서류' && !item.optional).length, 7)
})
