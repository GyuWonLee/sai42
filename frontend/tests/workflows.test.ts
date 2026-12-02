import assert from 'node:assert/strict'
import test from 'node:test'
import 'fake-indexeddb/auto'
import { NOTICES } from '../src/features/notices/data/notices'
import { applyAnswers, applyInquiries, withoutCompanyEvidence } from '../src/features/notices/lib/noticeAnswers'
import { nextQuestion, navigationFor, parseDeclaration, validateReceipt } from '../src/features/chat/model/conversation'
import { noticeDocuments } from '../src/features/preparation/lib/documentRequirements'
import { preparationDraft } from '../src/features/preparation/lib/preparationDraft'
import { deleteDocument, deletionImpact, directInputAt, fileIssue, fileStatus, inferKind, manualInputAt, manualNote, processingOf, readsAutomatically, mockExtraction, readDocuments, saveDocuments, validateFiles, type WorkspaceDocument } from '../src/features/documents/lib/documents'
import { lookupCompany, readCompanyLookup } from '../src/features/company/api/companyLookup'
import { answerFor } from '../src/features/chat/lib/noticeQuestions'
import { firstRecommendations } from '../src/features/notices/lib/recommendations'
import { documentReadiness } from '../src/features/documents/lib/documentReadiness'
import { prepItems, prepProgress } from '../src/features/preparation/lib/preparation'

const notice = (id: string) => NOTICES.find(n => n.id === id)!
const number = '1234567890'
const now = new Date('2026-10-22T09:00:00Z')
const fact = (value: unknown, extra = {}) => ({ value, source: '검토용 API', checkedAt: '2026-10-22T00:00:00Z', ...extra })
const doc = (id: string, patch: Partial<WorkspaceDocument> = {}): WorkspaceDocument => ({ id, name: '검토.txt', file: new Blob(['원본 바이트 보존 ✓'], { type: 'text/plain' }), kind: 'OTHER', updatedAt: now.toISOString(), ...patch })

test('가입 직후 추천은 제공한 사업 내용으로 좁히되 자격을 충족으로 바꾸지 않는다', () => {
  const fresh = withoutCompanyEvidence(NOTICES)
  const list = firstRecommendations(fresh, '기업용 문서 검색과 질의응답 AI', [])
  assert.ok(list.some(n => n.id === 'n2'))
  assert.ok(!list.some(n => n.id === 'n12'), '관계없는 네트워크 장비 공고를 첫 추천에 넣지 않는다')
  assert.ok(list.length <= 6)
  assert.ok(list.every(n => n.status === 'check'))
  assert.deepEqual(firstRecommendations(fresh, '', []), [], '회사 정보가 없으면 무작위 추천을 만들지 않는다')
  assert.ok(firstRecommendations(fresh, '', ['영상 분석']).some(n => n.id === 'n10'))
})

test('이 공고용 서류는 준비 항목에 연결한 자료만, 공통 서류는 자료함에서 종류와 이름으로 찾는다', () => {
  const requirement = { id: 'proposal', label: '제안서와 요약서', type: 'PORTFOLIO' as const, common: false }
  const file = doc('proposal', { kind: 'PORTFOLIO' })
  const links = { n1: { 'd:제안서와 요약서': ['proposal'] } }
  assert.equal(documentReadiness(requirement, 'n1', [file]), '등록된 자료 없음', '연결하지 않은 자료는 세지 않는다')
  assert.equal(documentReadiness(requirement, 'n2', [file], links), '등록된 자료 없음')
  assert.equal(documentReadiness(requirement, 'n1', [{ ...file, draftText: '초안' }], links), '등록된 자료 없음')
  assert.equal(documentReadiness(requirement, 'n1', [file], links), '내용 확인 필요')
  assert.equal(documentReadiness(requirement, 'n1', [{ ...file, reviewedAt: now.toISOString() }], links), '직접 확인 완료')
  const common = { id: 'sme', label: '중소기업 확인서', type: 'CERTIFICATE' as const, common: true, match: /중소/ }
  assert.equal(documentReadiness(common, 'n2', [doc('common', { name: '중소기업 확인서.pdf', kind: 'CERTIFICATE', reviewedAt: now.toISOString() })]), '직접 확인 완료')
  assert.equal(documentReadiness(common, 'n2', [doc('isms', { name: 'ISMS 인증서.pdf', kind: 'CERTIFICATE', reviewedAt: now.toISOString() })]), '등록된 자료 없음', '같은 인증서라도 이름이 다르면 다른 서류다')
})

test('준비 체크리스트의 자료 링크는 공고와 서류 분류를 함께 전달한다', () => {
  for (const requirement of noticeDocuments(notice('n1'))) {
    const item = prepItems(notice('n1')).find(it => it.id === `d:${requirement.label}`)!
    const url = new URL(item.action!.to, 'http://local.test')
    assert.equal(url.searchParams.get('notice'), 'n1')
    assert.equal(url.searchParams.get('need'), requirement.id)
  }
})

test('예시 자격을 제거한 신규 회사는 답변 하나로 적합이 되지 않는다', () => {
  const fresh = withoutCompanyEvidence(NOTICES)
  const reviewed = applyAnswers(fresh, { isms: 'yes' })
  assert.ok(reviewed.every(n => n.status === 'check'))
  assert.ok(reviewed.every(n => n.evals.every(e => e.links.length === 0)))
  assert.ok(reviewed.every(n => n.tasks.every(t => t.result === '판단 불가')))
  assert.equal(reviewed.find(n => n.id === 'n6')!.quals.find(q => q.pending === 'isms')!.state, '충족')
  assert.ok(notice('n1').quals.some(q => q.state === '충족'), '원본 데이터는 수정하지 않는다')
})

test('보유 답변은 알려진 조건만 갱신하고 증빙 미확인 출처를 남긴다', () => {
  const result = applyAnswers(NOTICES, { isms: 'yes' }).find(n => n.id === 'n6')!
  assert.notEqual(result.status, 'check')
  assert.match(result.quals.find(q => q.pending === 'isms')!.source, /증빙 확인 필요/)
  assert.deepEqual(result.tasks, notice('n6').tasks)
})

test('기관 답변은 문의한 조건만 반영하며 신규 회사의 다른 미확인 조건을 채우지 않는다', () => {
  const initial = withoutCompanyEvidence([notice('n8')])
  const [result] = applyInquiries(initial, { n8: 'yes' })
  assert.equal(result.status, 'check')
  assert.equal(result.quals.filter(q => q.state === '정보 부족').length, initial[0].quals.filter(q => q.state === '정보 부족').length)
  const answered = result.quals.find(q => q.source.startsWith('발주기관 답변'))!
  assert.equal(answered.state, '충족')
  assert.match(answered.source, /증빙 확인 필요/)
  assert.deepEqual(result.tasks, initial[0].tasks)
})

test('기관 문의 대기와 인정·불인정을 구분하고 다른 공고에는 반영하지 않는다', () => {
  assert.deepEqual(applyInquiries(NOTICES, { n8: 'sent' }), NOTICES)
  const accepted = applyInquiries(NOTICES, { n8: 'yes' })
  assert.equal(accepted.find(n => n.id === 'n8')!.status, 'active')
  const partial = { ...notice('n8'), tasks: notice('n8').tasks.map(t => ({ ...t, result: '일부 대응' as const })) }
  assert.equal(applyInquiries([partial], { n8: 'yes' })[0].status, 'conditional')
  assert.equal(applyInquiries(NOTICES, { n8: 'no' }).find(n => n.id === 'n8')!.status, 'no')
  assert.deepEqual(accepted.find(n => n.id === 'n6'), notice('n6'))
  assert.ok(notice('n8').quals.some(q => q.state === '확인 필요'))
})

test('미보유와 미확인은 구분되고 보류 질문은 자동 반복하지 않는다', () => {
  assert.equal(parseDeclaration('아직 확인하지 못했습니다'), 'unknown')
  assert.equal(parseDeclaration('ISMS 인증은 없어요', 'isms'), 'no')
  assert.equal(nextQuestion(notice('n6'), {}, ['isms']), undefined)
  assert.equal(nextQuestion(notice('n6'), {})?.id, 'isms')
  assert.equal(nextQuestion(notice('n6'), { isms: 'yes' }), undefined)
})

test('설명 요청이나 다른 항목의 답변은 회사 사실을 바꾸지 않는다', () => {
  for (const q of ['인증이 있으면 유리한가요?', '인증을 보유하려면 어떻게 해?', 'ISMS 인증 설명해줘']) assert.equal(parseDeclaration(q, 'isms'), undefined)
  assert.equal(parseDeclaration('ISMS 인증 있어요', 'small'), undefined)
  assert.equal(parseDeclaration('소기업입니다', 'isms'), undefined)
  assert.equal(parseDeclaration('인증을 보유하고 있어요', 'isms'), 'yes')
  assert.equal(parseDeclaration('중기업입니다', 'small'), 'no')
})

test('화면 이동 명령은 현재 공고를 유지하되 금지 표현에는 반응하지 않는다', () => {
  assert.equal(navigationFor('자료함 열어줘', 'n6'), '/documents?notice=n6&from=review')
  assert.equal(navigationFor('진행 상황 보여줘', 'n6'), '/prepare?notice=n6')
  assert.equal(navigationFor('회사 정보 확인해줘'), '/company')
  assert.equal(navigationFor('자료함 열지 마'), undefined)
  assert.equal(navigationFor('자료함에 어떤 서류가 필요해?'), undefined)
})

test('사전규격에는 가격 입찰서를 일괄 요구하지 않는다', () => {
  const early = noticeDocuments(notice('n2'))
  assert.ok(early.every(d => d.optional))
  assert.ok(!early.some(d => d.id === 'price'))
  const final = noticeDocuments(notice('n1'))
  assert.ok(final.some(d => d.id === 'price'))
  assert.ok(final.some(d => d.id === 'production'))
})

test('대화의 서류 안내도 사전규격과 본공고를 구분한다', () => {
  const early = answerFor(notice('n6'), '제출 서류가 뭐야?').text
  assert.match(early, /사전규격 의견서 \(선택\)/)
  assert.match(early, /본공고가 나오면/)
  assert.doesNotMatch(early, /가격 입찰서|보안 서약서/)
  const final = answerFor(notice('n1'), '제출 서류가 뭐야?').text
  assert.match(final, /가격 입찰서/)
  assert.match(final, /직접생산확인증명서/)
  assert.doesNotMatch(final, /사전규격 의견서|\(선택\)/)
})

test('초안은 해당 공고의 답변만 포함하고 빈 항목은 채워 넣지 않는다', () => {
  const content = preparationDraft(notice('n6'), { company: '검토 기업', bizNo: '000-00-00000', description: '문서 검색 서비스를 개발합니다.' }, {}, [{ id: 'one', text: '상담 데이터는 익명화 후 사용합니다.', at: now.toISOString() }], { small: '다른 공고의 기업 구분 답변' })
  assert.match(content, /검토 기업/)
  assert.match(content, /문서 검색 서비스를 개발합니다. · 회사 입력 정보/)
  assert.match(content, /상담 데이터는 익명화/)
  assert.match(content, /확인 필요/)
  assert.ok(!content.includes('다른 공고의 기업 구분 답변'))
  assert.match(content, /공식 제출 양식/)
})

test('접수 기록에는 미래 날짜나 존재하지 않는 날짜를 허용하지 않는다', () => {
  const receipt = { date: '2026-10-22', number: '', note: '' }
  assert.equal(validateReceipt(receipt, '2026-10-22'), '')
  for (const date of ['', '2026-02-30', '2026-10-23']) assert.notEqual(validateReceipt({ ...receipt, date }, '2026-10-22'), '')
})

test('기업 조회는 요청한 사업자번호의 정보만 허용한다', () => {
  assert.equal(readCompanyLookup({ businessNumber: '9876543210', fields: { name: fact('다른 기업') } }, number, now), undefined)
  assert.equal(readCompanyLookup('<html>Vite fallback</html>', number, now), undefined)
})

test('출처 없는 값·만료 값·미래 값은 기업정보에 섞지 않는다', () => {
  const data = readCompanyLookup({ businessNumber: number, fields: { name: fact('검토 기업'), region: fact('서울', { source: '' }), technology: fact('AI', { validUntil: '2026-10-21' }), industry: fact('소프트웨어', { checkedAt: '2026-12-01' }), founded: fact(2030) } }, number, now)!
  assert.deepEqual(Object.keys(data.fields), ['name'])
  assert.equal(data.fields.name!.value, '검토 기업')
})

test('부분 조회와 빈 결과, 통신 실패를 서로 구분한다', async () => {
  const makeFetch = (body: unknown) => (async () => new Response(JSON.stringify(body), { status: 200 })) as typeof fetch
  const checkedAt = new Date().toISOString()
  const partial = await lookupCompany(number, { fetcher: makeFetch({ businessNumber: number, fields: { name: { value: '검토 기업', source: '조회', checkedAt } } }) })
  assert.equal(partial.kind, 'found')
  assert.equal((await lookupCompany(number, { fetcher: makeFetch({ businessNumber: number, fields: {} }) })).kind, 'empty')
  assert.equal((await lookupCompany(number, { fetcher: (async () => { throw new Error('offline') }) as typeof fetch })).kind, 'unavailable')
})

test('조회 타임아웃은 요청을 취소하고 직접 입력 가능한 실패 상태를 돌려준다', async () => {
  let aborted = false
  const fetcher = ((_url: unknown, init: RequestInit) => new Promise<Response>((_resolve, reject) => init.signal!.addEventListener('abort', () => { aborted = true; reject(new Error('aborted')) }))) as typeof fetch
  assert.equal((await lookupCompany(number, { fetcher, timeoutMs: 5 })).kind, 'unavailable')
  assert.equal(aborted, true)
})

test('빈 파일·과대 파일·과다 파일·허용 밖 형식은 저장 전에 거절한다(API 6.12)', () => {
  assert.throws(() => validateFiles([]))
  assert.throws(() => validateFiles([{ name: '빈 파일.pdf', size: 0 }]))
  assert.throws(() => validateFiles([{ name: '큰 파일.pdf', size: 20 * 1024 * 1024 + 1 }]))
  assert.doesNotThrow(() => validateFiles([{ name: '딱 20MB.pdf', size: 20 * 1024 * 1024 }]))
  assert.throws(() => validateFiles(Array.from({ length: 21 }, () => ({ name: '파일.pdf', size: 1 }))))
  for (const name of ['자료.pdf', '자료.PDF', '자료.hwpx', '자료.hwp', '자료.HWP', '자료.docx', '자료.png', '자료.jpg', '자료.JPEG']) assert.equal(fileIssue({ name, size: 100 }), null, name)
  for (const name of ['자료', '준비메모.md', '자료.zip', '자료.gif']) assert.match(fileIssue({ name, size: 100 }) ?? '', /PDF·DOCX·HWPX·HWP·PNG·JPEG/, name)
})

test('SDK 지원 HWP를 포함한 실적 증빙 · 인증서 문서의 자동 읽기 안내', () => {
  for (const name of ['실적.pdf', '실적.docx', '실적.hwpx', '실적.hwp']) assert.equal(readsAutomatically({ kind: 'PROJECT_EVIDENCE', name }), true, name)
  assert.equal(readsAutomatically({ kind: 'CERTIFICATE', name: 'ISMS.pdf' }), true)
  // 사진 파일은 인증서라도 '읽는 중'을 약속하지 않고 직접 입력으로 보낸다
  for (const name of ['ISMS.png', 'ISMS.jpg', 'ISMS.jpeg']) {
    assert.equal(readsAutomatically({ kind: 'CERTIFICATE', name }), false, name)
    assert.match(manualNote({ kind: 'CERTIFICATE', name }) ?? '', /사진 파일/, name)
  }
  for (const kind of ['FINANCIAL', 'PORTFOLIO', 'OTHER'] as const) assert.equal(readsAutomatically({ kind, name: '자료.pdf' }), false, kind)
  assert.match(manualNote({ kind: 'FINANCIAL', name: '재무제표.pdf' }) ?? '', /재무 탭/)
  assert.equal(manualInputAt('CERTIFICATE')?.to, '/company?tab=procurement')
  // 기타(사업자등록증 등)는 채울 칸이 없는 제출 서류라 직접 입력으로 보내지 않는다
  assert.equal(manualInputAt('OTHER'), undefined)
  assert.match(manualNote({ kind: 'OTHER', name: '사업자등록증.pdf' }) ?? '', /참여 준비/)
})

test('처리 중 · 실패 · 일부 확인 자료는 직접 확인 완료로 보이지 않는다', () => {
  assert.equal(fileStatus(doc('p', { processing: 'processing' })), '처리 중')
  assert.equal(fileStatus(doc('f', { processing: 'failed' })), '처리 실패')
  const extraction = mockExtraction({ kind: 'PROJECT_EVIDENCE' })
  assert.ok(extraction.values.length > 0)
  assert.equal(fileStatus(doc('x', { processing: 'done', extraction: { ...extraction, status: 'partial' } })), '일부 확인')
  assert.equal(fileStatus(doc('y', { processing: 'done', extraction: { ...extraction, status: 'confirmed' }, reviewedAt: now.toISOString() })), '직접 확인 완료')
})

test('처리 상태는 서버 값 여섯 가지(API 6.12-1)로 보이고, 직접 입력은 넣을 칸이 있을 때만 보낸다', () => {
  const evidence = { name: '실적.pdf', kind: 'PROJECT_EVIDENCE' as const }
  const extraction = mockExtraction({ kind: 'PROJECT_EVIDENCE' })
  assert.equal(processingOf(doc('a', { ...evidence, processing: 'processing' }))?.status, 'PROCESSING')
  assert.equal(processingOf(doc('b', { ...evidence, processing: 'failed' }))?.nextAction, 'REPROCESS')
  assert.equal(processingOf(doc('c', { ...evidence, processing: 'done', extraction }))?.nextAction, 'CONFIRM_VALUES')
  assert.equal(processingOf(doc('d', { ...evidence, processing: 'done', extraction: { ...extraction, status: 'confirmed' }, reviewedAt: now.toISOString() }))?.status, 'CONFIRMED')
  assert.equal(directInputAt(processingOf(doc('e', { ...evidence, processing: 'done', extraction: { ...extraction, values: [] } })))?.to, '/company?tab=records')
  assert.equal(processingOf(doc('f', { name: 'ISMS.png', kind: 'CERTIFICATE' }))?.reason, 'OCR_UNAVAILABLE')
  // 포트폴리오 · 기타는 서버가 직접 입력 칸을 주지 않는다(보관만)
  for (const kind of ['PORTFOLIO', 'OTHER'] as const) assert.equal(directInputAt(processingOf(doc(kind, { name: '자료.pdf', kind }))), undefined, kind)
  assert.equal(directInputAt(processingOf(doc('g', { name: '재무제표.pdf', kind: 'FINANCIAL' })))?.to, '/company?tab=finance')
  // 서버 자료는 서버 값을 그대로 쓰고, 아직 주지 않으면 짐작하지 않는다
  const remote = { documentId: 'r', viewStatus: 'ORIGINAL', canManage: true, uploadedBy: null }
  assert.equal(processingOf(doc('h', { ...evidence, remote })), null)
  const failed = { status: 'FAILED' as const, nextAction: 'REPROCESS' as const, reason: 'AI_TIMEOUT', directInputSection: null, candidateCount: null }
  assert.equal(fileStatus(doc('i', { ...evidence, remote: { ...remote, processing: failed } })), '처리 실패')
})

test('삭제 영향은 확인을 마친 자료로 판정한 공고와 연결한 준비 항목만 센다', () => {
  const registration = doc('reg', { name: '경쟁입찰참가자격 등록증.pdf', kind: 'CERTIFICATE' })
  assert.equal(deletionImpact(registration, [notice('n1')]).judged.length, 0, '확인 전 자료는 판정에 쓰지 않는다')
  assert.deepEqual(deletionImpact({ ...registration, reviewedAt: now.toISOString() }, [notice('n1'), notice('n2')]).judged.map(n => n.id), ['n1'], '사전규격(n2)은 등록증을 요구하지 않는다')
  assert.equal(deletionImpact(registration, [], { n1: { 'd:가격 입찰서': ['reg'], 'd:보안 서약서': ['other'] } }).linkedItems, 1)
})

test('준비 완료는 원문 대조와 필수 항목, 정정 항목 재확인이 모두 끝나야 한다(API 7.5 · 7.6)', () => {
  const n = notice('n7')
  const all = prepItems(n).filter(it => !it.auto).map(it => it.id)
  const base = { checks: { n7: all }, customItems: {}, reconfirmed: {}, verifications: {} }
  const before = prepProgress(n, base)
  assert.equal(before.verified, false)
  assert.equal(before.completed, false, '다 체크해도 원문 대조 전이면 준비 중')
  const verified = prepProgress(n, { ...base, verifications: { n7: { key: before.key, at: '2026-10-27', by: '김싸피', noRequired: false } } })
  assert.equal(verified.verified, true)
  assert.equal(verified.completed, verified.left.length === 0)
  const added = prepProgress(n, { ...base, customItems: { n7: [{ id: 'u:pt', label: '발표 자료', optional: false, by: '김싸피' }] }, verifications: { n7: { key: before.key, at: '2026-10-27', by: '김싸피', noRequired: false } } })
  assert.equal(added.verified, false, '항목을 추가하면 원문 대조를 다시 받는다')
  const unchecked = prepProgress(n, { ...base, checks: { n7: all.slice(1) }, verifications: { n7: { key: before.key, at: '2026-10-27', by: '김싸피', noRequired: false } } })
  assert.equal(unchecked.verified, true, '체크만 바꾸면 대조는 그대로')

  const corrected = notice('n1')
  const items = prepItems(corrected).filter(it => !it.auto).map(it => it.id)
  const progress = prepProgress(corrected, { checks: { n1: items }, customItems: {}, reconfirmed: {}, verifications: {} })
  assert.deepEqual(progress.pending.sort(), ['d:가격 입찰서', 'd:제안서와 요약서'], '예산 정정은 가격 입찰서와 제안서를 다시 확인한다')
  assert.ok(progress.left.some(it => it.id === 'd:가격 입찰서'), '재확인 전 체크는 완료로 세지 않는다')
  const reconfirmed = prepProgress(corrected, { checks: { n1: items }, customItems: {}, reconfirmed: { n1: progress.pending }, verifications: {} })
  assert.equal(reconfirmed.pending.length, 0)
  assert.ok(!reconfirmed.left.some(it => it.id === 'd:가격 입찰서'))
})

test('자료 종류는 API 다섯 가지로 파일 이름에서 미리 고른다', () => {
  assert.equal(inferKind('ISMS 인증서.pdf'), 'CERTIFICATE')
  assert.equal(inferKind('유사 사업 실적증명서.pdf'), 'PROJECT_EVIDENCE')
  assert.equal(inferKind('2025 재무제표.pdf'), 'FINANCIAL')
  assert.equal(inferKind('회사 소개서.pdf'), 'PORTFOLIO')
  assert.equal(inferKind('scan001.pdf'), 'OTHER')
  assert.equal(inferKind('사업자등록증_사본.pdf'), 'OTHER')
  assert.equal(inferKind('조달청_경쟁입찰참가자격등록증.pdf'), 'CERTIFICATE')
  assert.equal(fileStatus(doc('c', { reviewedAt: now.toISOString() })), '직접 확인 완료')
})

test('IndexedDB는 원본 바이트를 보존하고 회사별로 자료를 분리한다', async () => {
  const scope = `test-${crypto.randomUUID()}`, original = doc('original')
  await saveDocuments(scope, [original])
  const stored = await readDocuments(scope)
  assert.equal(stored.length, 1)
  assert.equal(await stored[0].file.text(), await original.file.text())
  assert.deepEqual(await readDocuments(`${scope}-other-company`), [])
  const replacement = { ...original, file: new Blob(['교체한 자료']) }
  await saveDocuments(scope, [replacement])
  assert.equal((await readDocuments(scope)).length, 1)
  assert.equal(await (await readDocuments(scope))[0].file.text(), '교체한 자료')
  await deleteDocument(scope, original.id)
  assert.deepEqual(await readDocuments(scope), [])
  await saveDocuments(scope, [original])
  assert.equal(await (await readDocuments(scope))[0].file.text(), await original.file.text())
})

test('새 초안은 기존 편집 버전을 덮어쓰지 않는다', async () => {
  const scope = `draft-${crypto.randomUUID()}`
  await saveDocuments(scope, [doc('v1', { draftText: '직접 수정한 내용', file: new Blob(['직접 수정한 내용']) })])
  await saveDocuments(scope, [doc('v2', { draftText: '추가 답변을 포함한 새 초안', file: new Blob(['추가 답변을 포함한 새 초안']) })])
  const files = await readDocuments(scope)
  assert.equal(files.length, 2)
  assert.equal(files.find(f => f.id === 'v1')!.draftText, '직접 수정한 내용')
})
