import assert from 'node:assert/strict'
import test from 'node:test'
import { NOTICES } from '../src/features/notices/data/notices'
import { withoutCompanyEvidence, applyAnswers } from '../src/features/notices/lib/noticeAnswers'
import { nextQuestion, parseDeclaration } from '../src/features/chat/model/conversation'
import { noConditionsFound, recommendationGroup, recommendationReason, recommendationRecords, showsSingleBidNote } from '../src/features/notices/lib/recommendations'
import { focusedQualification, inquiryText, matchesQualificationDocument, qualificationDocumentPath } from '../src/features/notices/lib/qualificationGuide'
import type { WorkspaceDocument } from '../src/features/documents/lib/documents'
import { nextRequiredTask, prepItems, requiredPrepItems, receiptLabel } from '../src/features/preparation/lib/preparation'
import { filterNoticeQuery, filterNotices } from '../src/features/notices/lib/noticeSearch'
import { byDeadlineDate, dday, isUrgent, retryText } from '../src/features/notices/lib/noticeFormat'
import { answerFor } from '../src/features/chat/lib/noticeQuestions'
import { taskFitOf, TASK_FIT_LABEL } from '../src/features/notices/lib/taskFit'

const notice = (id: string) => NOTICES.find(n => n.id === id)!

test('전체 공고는 이전 검색 링크의 조건을 적용하며 검색어와 다른 결과를 전체로 표시하지 않는다', () => {
  assert.deepEqual(filterNoticeQuery(NOTICES, '업무 지침').map(n => n.id), ['n2'])
  const matches = filterNoticeQuery(NOTICES, '10억 이상 데이터 사업 중 참여할 수 있는 것')
  assert.ok(matches.length > 0)
  assert.ok(matches.every(n => n.budget >= 1e9 && n.tags.includes('데이터 구축·라벨링') && ['active', 'conditional'].includes(n.status)))
  assert.deepEqual(filterNoticeQuery(NOTICES, '없는사업xyz'), [])
  assert.equal(filterNoticeQuery(NOTICES, '').length, NOTICES.length)
})

test('추천 카드 실적은 상세와 같은 계약 자료를 쓰고 신규 회사에는 예시 실적을 노출하지 않는다', () => {
  const records = recommendationRecords(notice('n2'), true)
  assert.equal(records.length, 2)
  assert.equal(records[0].agency, '한국법제연구원')
  assert.equal(records[0].title, '공공 문서 지능형 검색 구축')
  assert.deepEqual(recommendationRecords(notice('n2'), false), [])
  assert.deepEqual(recommendationRecords(notice('n14'), true), [])
})

test('대표 실적은 공고 근거에 연결된 계약을 우선하고 공동수급 이력을 유지한다', () => {
  assert.equal(recommendationRecords(notice('n7'), true)[0].agency, '법무부')
  const [record] = recommendationRecords(notice('n5'), true)
  assert.equal(record.agency, '한국지능정보사회진흥원')
  assert.equal(record.note, '공동수급 대표사')
})

test('신규 추천 이유는 사업 입력과 관심 분야를 구분하며 보유 실적을 주장하지 않는다', () => {
  assert.match(recommendationReason(notice('n2'), '기업용 문서 검색과 질의응답 AI', []), /입력한 문서 검색/)
  assert.match(recommendationReason(notice('n10'), '', ['영상 분석']), /선택한 영상 분석/)
  assert.doesNotMatch(recommendationReason(notice('n2'), '', []), /충족|확인된|보유/)
})

test('등록 여부 질문은 미확인 조건만 순서대로 묻고 답변은 증빙과 구별한다', () => {
  const [fresh] = withoutCompanyEvidence([notice('n2')])
  assert.equal(nextQuestion(fresh, {})?.id, 'registration')
  const [first] = applyAnswers([fresh], { registration: 'yes' })
  assert.equal(nextQuestion(first, { registration: 'yes' })?.id, 'software')
  assert.equal(first.status, 'check')
  assert.match(first.quals.find(q => q.pending === 'registration')!.source, /증빙 확인 필요/)
  assert.equal(nextQuestion(fresh, {}, ['registration'])?.id, 'software')
  assert.equal(nextQuestion(notice('n2'), {}), undefined, '확보된 등록 정보는 다시 묻지 않는다')
  const [blocked] = applyAnswers([fresh], { registration: 'no' })
  assert.equal(blocked.status, 'no')
  assert.equal(nextQuestion(blocked, { registration: 'no' }), undefined)
})

test('등록 여부 질문 중 인증이나 기업 구분 답변으로 상태를 바꾸지 않는다', () => {
  assert.equal(parseDeclaration('등록되어 있어요', 'registration'), 'yes')
  assert.equal(parseDeclaration('아직 등록 전이에요', 'software'), 'no')
  assert.equal(parseDeclaration('ISMS 인증 있어요', 'registration'), undefined)
  assert.equal(parseDeclaration('소기업이에요', 'software'), undefined)
  assert.equal(parseDeclaration('등록 방법 알려줘', 'registration'), undefined)
})

test('조건의 자료 링크는 동일 공고와 정확한 조건을 복원한다', () => {
  const n = notice('n2'), qual = n.quals.find(q => /경쟁입찰/.test(q.name))!
  const path = new URL(qualificationDocumentPath(n, qual), 'http://local.test')
  assert.equal(path.searchParams.get('notice'), n.id)
  assert.equal(path.searchParams.get('kind'), 'CERTIFICATE')
  assert.equal(focusedQualification(n, path.searchParams), qual)
  path.searchParams.set('condition', '공고에 없는 조건')
  assert.equal(focusedQualification(n, path.searchParams), undefined)
  assert.equal(focusedQualification(undefined, path.searchParams), undefined)
})

test('기관 문의 문장은 확인된 적 없는 회사 실적을 지어내지 않는다', () => {
  const n = notice('n8'), qual = n.quals.find(q => q.state === '확인 필요')!
  const text = inquiryText(n, qual)
  assert.ok(text.includes(qual.clause))
  assert.doesNotMatch(text, /당사는|보유하고|수행했습니다/)
})

test('같은 등록증 분류라도 다른 조건에 연결한 자료를 섞지 않는다', () => {
  const n = notice('n2'), registration = n.quals.find(q => /경쟁입찰/.test(q.name))!, software = n.quals.find(q => /소프트웨어사업자/.test(q.name))!
  const file: WorkspaceDocument = { id: 'registration', name: '경쟁입찰참가자격 등록증 · scan.pdf', file: new Blob(['검토 자료']), kind: 'CERTIFICATE', updatedAt: '2026-10-23' }
  assert.equal(matchesQualificationDocument(file, registration), true)
  assert.equal(matchesQualificationDocument(file, software), false)
  assert.equal(matchesQualificationDocument({ ...file, kind: 'OTHER' }, registration), false)
  assert.equal(matchesQualificationDocument({ ...file, draftText: '초안' }, registration), false)
})

test('사전규격 선택 자료와 평가 보완은 필수 할 일에 포함하지 않는다', () => {
  const early = notice('n5')
  assert.ok(prepItems(early).some(it => it.optional))
  assert.ok(requiredPrepItems(early).every(it => it.group === '참여 자격'))
  assert.equal(nextRequiredTask(early, []), undefined)
  assert.equal(receiptLabel(early), '의견 제출 기록')
  const final = notice('n1')
  assert.ok(requiredPrepItems(final).some(it => it.label === '가격 입찰서'))
  assert.ok(requiredPrepItems(final).every(it => it.group !== '평가 근거'))
  assert.equal(receiptLabel(final), '입찰 접수 기록')
})

test('비밀번호는 8~16자의 영문 대소문자 · 숫자 · 특수문자 32자만, 세 종류 각 1자 이상 받는다', async () => {
  const { passwordMissing, passwordProblem } = await import('../src/features/auth/lib/signupFlow')
  assert.equal(passwordProblem('sai42-demo'), null)
  assert.equal(passwordProblem('Aa1!"#$%&\'()*+,'), null)
  assert.equal(passwordProblem(('a1-./:;<=>?@[\\]^_`{|}~').slice(0, 16)), null)
  assert.equal(passwordProblem('abcdefgh'), 'mix')
  assert.equal(passwordProblem('abcd1234'), 'mix')
  assert.deepEqual(passwordMissing('abcd1234'), ['특수문자'])
  assert.deepEqual(passwordMissing('!!!!!!!!'), ['영문', '숫자'])
  assert.equal(passwordProblem('short7!'), 'length')
  assert.equal(passwordProblem('a'.repeat(17)), 'length')
  assert.equal(passwordProblem('비밀번호12345678'), 'chars')
  assert.equal(passwordProblem('pass word12'), 'chars')
})

test('추천 그룹은 자격 판정과 과업 대응으로 ①~④를 나눈다', async () => {
  const { recommendationGroup, GROUP_LABEL } = await import('../src/features/notices/lib/recommendations')
  const byId = (id: string) => NOTICES.find(n => n.id === id)!
  assert.equal(recommendationGroup(byId('n1')), 'PRIORITY_REVIEW')
  assert.equal(recommendationGroup(byId('n5')), 'FIT_REVIEW')
  assert.equal(recommendationGroup(byId('n7')), 'CHECK_BEFORE_REVIEW')
  assert.equal(recommendationGroup(byId('n6')), 'ENRICHMENT_REQUIRED')
  assert.equal(recommendationGroup(byId('n12')), 'EXCLUDED')
  assert.equal(GROUP_LABEL.PRIORITY_REVIEW, '우선 검토', "'모두 적합'은 선정 보장처럼 읽혀 쓰지 않는다")
  assert.equal(GROUP_LABEL.FIT_REVIEW, '과업 검토 필요')
})

test('로그인 실패는 원인과 상관없이 같은 오류이고, 15분에 10번을 넘으면 막는다', async () => {
  const { checkLogin, LOGIN_WINDOW_MS } = await import('../src/features/auth/lib/signupFlow')
  const now = 1_000_000_000
  assert.deepEqual(checkLogin('demo', 'sai42-demo', 'sai42-demo', [], now), { ok: true })
  assert.deepEqual(checkLogin('demo', 'wrong-pass', 'sai42-demo', [], now), { ok: false, code: 'LOGIN_FAILED' })
  assert.deepEqual(checkLogin(null, 'sai42-demo', 'sai42-demo', [], now), { ok: false, code: 'LOGIN_FAILED' })
  assert.deepEqual(checkLogin('created', 'Mine!2026', 'sai42-demo', [], now), { ok: true })
  const ten = Array.from({ length: 10 }, (_, i) => now - i * 60_000)
  const blocked = checkLogin('demo', 'sai42-demo', 'sai42-demo', ten, now)
  assert.equal(blocked.ok, false)
  assert.equal(!blocked.ok && blocked.code, 'TOO_MANY_REQUESTS')
  assert.deepEqual(checkLogin('demo', 'sai42-demo', 'sai42-demo', ten.map(t => t - LOGIN_WINDOW_MS), now), { ok: true })
})

test('마감 미확정 공고는 상태를 따로 두고, 거르지 않으면 목록에 남고, 마감순에서 맨 뒤로 간다(API 7.1)', () => {
  const unknown = notice('n15')
  assert.equal(unknown.deadline, null)
  assert.equal(unknown.noticeStatus, 'UNKNOWN')
  assert.ok(filterNotices(NOTICES, {}).includes(unknown), '상태를 고르지 않으면 함께 나온다')
  assert.deepEqual(filterNotices(NOTICES, { status: 'UNKNOWN' }).map(n => n.id), ['n15'])
  assert.ok(!filterNotices(NOTICES, { status: 'OPEN' }).includes(unknown), '진행 중으로 바꿔 보이지 않는다')
  assert.ok(!filterNotices(NOTICES, { from: '2026-10-01' }).includes(unknown), '마감일 범위를 고르면 범위 안인지 알 수 없어 뺀다')
  assert.equal(dday(null), '마감일 확인 필요')
  assert.equal(isUrgent(null), false)
  assert.deepEqual(['2026-11-01', null, '2026-10-25'].sort(byDeadlineDate), ['2026-10-25', '2026-11-01', null])
  assert.ok(!filterNoticeQuery(NOTICES, '마감 10일 넘게 남은 공고').includes(unknown), '마감일을 모르면 남은 날을 세지 않는다')
})

test('쓸 수 없는 근거는 인용문 · 쪽 위치를 어디에도 내지 않고 판정은 그대로 둔다(API 3.12)', () => {
  const n = notice('n15')
  const record = n.quals.find(q => q.name.startsWith('최근'))!
  assert.equal(record.evidenceAccess, 'BLOCKED')
  assert.equal(record.state, '충족', '근거를 숨겨도 판정은 바꾸지 않는다')
  const answer = answerFor(n, '실적 요건을 다시 설명해 줘')
  assert.ok(!answer.text.includes(record.clause), '답에 원문 조항을 옮기지 않는다')
  assert.deepEqual(answer.evidence, [{ document: '공고 원문', access: 'BLOCKED' }], '문서 쪽 · 위치 · 인용을 담지 않는다')
  assert.ok(!inquiryText(n, record).includes(record.clause))
  assert.ok(inquiryText(n, record).includes(record.name))
  const visible = notice('n2').quals.find(q => q.name.startsWith('최근'))!
  assert.equal(answerFor(notice('n2'), '실적 요건을 다시 설명해 줘').evidence[0].quote, visible.clause, '쓸 수 있는 근거는 그대로 보여 준다')
})

test('마감 미확정 공고에 마감을 물으면 날짜를 지어내지 않고 원문 후보를 알려 준다', () => {
  const text = answerFor(notice('n15'), '마감 언제야?').text
  assert.match(text, /아직 정해지지 않았습니다/)
  assert.match(text, /11월 6일/)
  assert.match(text, /11월 9일/)
})

test('점수를 못 내면 빈 값으로 두고 0점으로 바꾸지 않는다(BE3 FE-05)', () => {
  for (const n of NOTICES) {
    const fit = taskFitOf(n)
    if (fit.fit === 'UNDETERMINED') assert.equal(fit.score, null, n.id)
    else assert.equal(typeof fit.score, 'number', n.id)
  }
  // 공고에서 과업을 하나도 못 찾은 경우(분모 0)도 0점이 아니라 확인 불가 · 빈 점수
  assert.deepEqual(taskFitOf({ tasks: [] }), { fit: 'UNDETERMINED', comparable: 0, total: 0, ratio: 0, score: null })
  assert.equal(TASK_FIT_LABEL.UNDETERMINED, '확인 불가')
  // 비교할 근거가 없는 과업은 0점으로 세지 않고 분모에서 뺀다
  const mixed = taskFitOf({ tasks: [
    { task: 'a', result: '대응 확인', evidence: '', strength: '공공 기록' },
    { task: 'b', result: '판단 불가', evidence: '', strength: '자료 없음' },
  ] })
  assert.equal(mixed.score, 1)
})

test('추천 그룹은 BE3에 보낸 기준표(자격 × 과업 적합성)를 따른다', () => {
  const group = (id: string) => recommendationGroup(notice(id))
  assert.equal(group('n1'), 'PRIORITY_REVIEW', '충족 · 높음 = ①')
  assert.equal(group('n5'), 'FIT_REVIEW', '충족 · 보통 = ②')
  assert.equal(group('n7'), 'CHECK_BEFORE_REVIEW', '확인 필요 · 높음 = ③')
  assert.equal(group('n6'), 'ENRICHMENT_REQUIRED', '확인 필요 · 보통 = ④')
  assert.equal(group('n9'), 'EXCLUDED', '과업 낮음은 제외')
  assert.equal(group('n12'), 'EXCLUDED', '참여 제한은 제외')
  assert.equal(group('n16'), 'ENRICHMENT_REQUIRED', '조건 0건(확인 필요) · 과업 확인 불가 = ④')
  for (const n of NOTICES) if (taskFitOf(n).fit === 'UNDETERMINED' && n.status === 'no') assert.equal(recommendationGroup(n), 'EXCLUDED', '확인 불가라도 참여 제한이면 ④가 아니라 제외')
})

test('조건 0건은 충족으로 보이지 않고, 과업 0건은 원문 확인으로 안내한다(FE-02 · FE-03)', () => {
  const n = notice('n16')
  assert.ok(noConditionsFound(n))
  assert.equal(n.status, 'check')
  assert.deepEqual(taskFitOf(n), { fit: 'UNDETERMINED', comparable: 0, total: 0, ratio: 0, score: null })
  assert.match(answerFor(n, '자격 요건은?').text, /참여 자격을 확인하지 못했습니다/)
  assert.match(answerFor(n, '왜 추천됐어?').text, /공고에서 비교할 과업을 찾지 못했습니다/)
})

test('단독 참여 안내는 공동수급 허용 공고에서 ① 우선 검토가 아닐 때만 붙는다(FE-01)', () => {
  assert.equal(showsSingleBidNote(notice('n1')), false, '① 우선 검토면 안 붙는다')
  assert.equal(showsSingleBidNote(notice('n7')), false, '단독 참여만 허용하는 공고는 안 붙는다')
  assert.equal(showsSingleBidNote(notice('n8')), true)
})

test('실패 뒤 다시 시도 안내는 retryable 세 값을 나눈다(BE3 FE-04 회신)', () => {
  assert.equal(retryText(true), '잠시 후 다시 시도해 주세요.')
  assert.equal(retryText(false), '현재 다시 시도할 수 없습니다.')
  assert.equal(retryText(null), '재시도 가능 여부를 확인할 수 없습니다.')
  assert.doesNotMatch(retryText(false), /담당자/, '운영 접수 상태 없이 담당자 확인을 약속하지 않는다')
})

test('확인 불가 안내는 사유 코드 표에서 고르고, 해요체 · 내부 용어를 쓰지 않는다(10-29 BE3 회신)', async () => {
  const { REASON, reasonText } = await import('../src/features/notices/lib/reasonCodes')
  assert.equal(Object.keys(REASON).length, 6)
  for (const [code, r] of Object.entries(REASON)) {
    assert.doesNotMatch(`${r.text} ${r.next ?? ''}`, /요\.|검토 증거|가중치|분석 입력/, code)
  }
  assert.equal(REASON.COMPANY_INFORMATION_INSUFFICIENT.action, 'ADD_RECORDS', '회사 자료가 부족할 때만 실적 추가')
  assert.ok(Object.entries(REASON).filter(([code]) => code.startsWith('NOTICE_')).every(([, r]) => r.action === 'SOURCE'), '공고 쪽 원인은 원문 확인')
  assert.equal(REASON.ANALYSIS_INPUT_REVIEW_REQUIRED.action, null)
  assert.equal(answerFor(notice('n16'), '자격 요건은?').text, reasonText('ELIGIBILITY_ZERO_CONDITIONS_UNVERIFIED'))
})

test('조건 0건이 정상으로 확인되면 충족이고 원문 확인 안내를 띄우지 않는다(10-29 BE3 회신)', async () => {
  const { conditionsVerifiedNone } = await import('../src/features/notices/lib/recommendations')
  const verified = notice('n17'), unverified = notice('n16')
  assert.equal(noConditionsFound(verified), false)
  assert.equal(conditionsVerifiedNone(verified), true)
  assert.ok(['active', 'conditional'].includes(verified.status))
  assert.doesNotMatch(answerFor(verified, '자격 요건은?').text, /확인하지 못했습니다/)
  assert.equal(noConditionsFound(unverified), true, '증명이 없는 0건은 그대로 원문 확인 필요')
})
