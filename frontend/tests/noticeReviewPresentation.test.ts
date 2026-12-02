import assert from 'node:assert/strict'
import test from 'node:test'
import { createElement } from 'react'
import { renderToStaticMarkup } from 'react-dom/server'
import NoticeAnalysisReview, { NoticeReviewSummary } from '../src/features/notices/components/NoticeAnalysisReview'
import NoticeEligibilityConditions from '../src/features/notices/components/NoticeEligibilityConditions'
import { createReviewPreview } from '../src/features/notices/data/noticeReviewPreview'
import { createNoticePreview } from '../src/features/notices/data/noticeApiPreview'
import { analysisReview, analysisValue, eligibilityHeadline, groupEligibility } from '../src/features/notices/lib/noticeReviewPresentation'
import { displayTaskMatches, displayTaskNames } from '../src/features/notices/lib/noticeTaskText'
import NoticeSubmissionDetails, { submissionRequiredLabel } from '../src/features/notices/components/NoticeSubmissionDetails'

const example = (scenario = 'review-priority') => createReviewPreview(scenario, 'unit-1', 'version-1')
const render = (scenario: string) => renderToStaticMarkup(createElement(NoticeAnalysisReview, { analysis: example(scenario) }))

test('HWP 제어문자와 장식은 제거하고 과업 번호, 법령 인용, 기술명, 범위는 보존한다', () => {
  assert.deepEqual(displayTaskNames([
    '-'.repeat(120), '○ ※', '2.\u0001사용자\u0001인증 ┌ 및\t권한 구축.',
    '(★필독)\u0001투입인력 관련\r\n─────\n* 제안서 평가',
    '○ 「전자정부법」 제3조 · AI/R&D, C++, C# 및 10~20% 적용',
    '*.csv 파일 처리', '- 20℃ 이하 운영',
  ]), ['2. 사용자 인증 및 권한 구축', '(필독) 투입인력 관련\n제안서 평가',
    '「전자정부법」 제3조 · AI/R&D, C++, C# 및 10~20% 적용', '*.csv 파일 처리', '- 20℃ 이하 운영'])
  assert.deepEqual(displayTaskNames(null), [])
})

test('단독 목차 제목과 점선 쪽번호를 숨기고 같은 단어를 포함한 실질 과업은 남긴다', () => {
  assert.deepEqual(displayTaskNames([
    'Ⅶ. 별첨', '3. 공통 요구사항', '3.1 일반 요구사항 . . . . 37', '붙임 2', 'Ⅲ.', '2. 입찰(개찰) 일시 및 장소',
    'Ⅶ. 별첨\nCanvas LMS 코어 기반 AI 네이티브 LMS와 자체 UI·확장 계층 구축.',
    '3. 공통 요구사항에 맞춘 .NET 8.0 인증 모듈 개발.',
    '별첨 데이터와 Node.js v2.1 연동 …… 24',
    '코스·수강·콘텐츠 관리 . 및 수업 커뮤니케이션 구축 .',
  ]), [
    'Canvas LMS 코어 기반 AI 네이티브 LMS와 자체 UI·확장 계층 구축',
    '3. 공통 요구사항에 맞춘 .NET 8.0 인증 모듈 개발',
    '별첨 데이터와 Node.js v2.1 연동',
    '코스·수강·콘텐츠 관리 및 수업 커뮤니케이션 구축',
  ])
})

test('요구사항 표 머리·식별자와 지정한 세 행을 공고 요약과 과업 판정에서 제외한다', () => {
  const hidden = [
    '세부 내용', '세부\uFFFD내용', '보안 위규 방지 및 교육', '보안 요구사항', '(57) 성능 요구사항',
    '요구사항 ID', '요구사항 ID', '상세 설명', '요구사항 ＩＤ ： SFR-001', 'PER–002',
    '3. 교내 연구교수 협의, 피드백 결과 보고서', '3. 교내 연구교수 협의,\n피드백 결과 보고서',
    'VII. 별첨', '가. 진행 중인 업무자료를 책상 등에 방치, 퇴근',
  ]
  const visible = [
    '보안 요구사항을 반영한 접근제어 구현', '보안 위규 방지 및 교육 프로그램 구축',
    '교내 연구교수 협의, 피드백 결과 보고서 자동 작성 기능 구축', '요구사항 ID 조회 기능 구축',
    '결과물의 수준이 계약 당시 구성안에 비추어 현저히 낮은 경우', '3:1 이중화 구성',
  ]
  const titles = [...hidden, ...visible]
  assert.deepEqual(displayTaskNames(titles), visible)
  const [sample] = example().taskMatches!
  const matches = titles.map((title, i) => ({ ...sample, title, requirementId: String(i) }))
  assert.deepEqual(displayTaskMatches(matches).map(task => task.requirementId), visible.map((_, i) => String(hidden.length + i)))
})

test('표의 머리와 깨진 문자를 걷어내고 과업명·근거의 마지막 마침표만 생략한다', () => {
  const title = '요구사항 ID │ SER-001 │ 상세 설명：OAuth 2.0\uFFFD및 .NET v2.1\uE000연동。'
  const reason = '등록된 실적만으로는 과업과 비교하기 어렵습니다. 관련 실적을 추가하면 다시 확인합니다． \u200B'
  const [sample] = example().taskMatches!
  const raw = { ...sample, title, reason }
  const [row] = displayTaskMatches([raw])
  assert.equal(row.title, 'OAuth 2.0 및 .NET v2.1 연동')
  assert.equal(row.reason, '등록된 실적만으로는 과업과 비교하기 어렵습니다. 관련 실적을 추가하면 다시 확인합니다')
  assert.equal(raw.reason, reason)
  assert.deepEqual(displayTaskNames(['상세 설명: 3:1 이중화 구성.', 'https://example.org/v1.2 연동.']), [
    '3:1 이중화 구성', 'https://example.org/v1.2 연동',
  ])
})

test('공고 종류와 행 번호에 관계없이 단독 분류명·양식·쪽번호를 양쪽 과업 목록에서 숨긴다', () => {
  const hidden = [
    '5. 테스트 자료 및 점검 기능', '테스트 자료 및 점검 기능', '시험 데이터·점검 기능',
    '10) 서비스 실행 환경', '서비스\n실행 환경', '시스템 운영 환경', '애플리케이션 실행 환경',
    '4. 기술 요구사항', '시스템 기능 요구사항(SFR, System Function Requirement)',
    '시스템 환경 요구사항 (ECR, Equipment Composition Requirement)', '제약사항 (COR, Constraint Requirement)',
    '요구사항 목록', '요구사항 총괄표', '구 분', 'ID', '비고', '시스템 구축 기본사항', '기능 공통 사항',
    '제안서 목차 및 작성지침', '[별지 제3호 서식] 참가신청서', '성 명 : (서명 또는 인)',
    '대표자 성명: 홍길동 (인)', '(인)', '- 14 -', 'Page 3 of 21', '18쪽',
    '클라우드 전환 요구사항', '(Cloud Transformation Requirement)', '(System Interface\nRequirement)',
    'Ⅲ. 제안 요청 사항', '요구사항수', '2. 요구사항 목록표 8', '[별지2] 핵심인력(PM) 이력사항 89',
    '(CTR)', 'CTR-001', '항 목', '적용계획/결과', '(날인 또는 서명)',
  ]
  const retained = [
    '서비스 실행 환경을 구축한다', '테스트 자료 및 점검 기능을 제공한다',
    '클라우드 인프라 요구사항(국내 리전·CDN·Object Storage)', '데이터베이스 이중화 및 벡터 확장(pgvector)',
    'API 연계', '별표 2에 따른 장비 구축', '전자서명(공동인증서) 연동', '투입 인력 3(인) 이상 상주',
  ]
  const combined = '구 분 │ ID │ ECR-005 │ 요구사항 명: ' + retained[3]
  const titles = [...hidden, ...retained, combined]
  assert.deepEqual(displayTaskNames(titles), retained)
  const [sample] = example().taskMatches!
  const matches = titles.map((title, index) => ({ ...sample, title, requirementId: String(index) }))
  assert.deepEqual(displayTaskMatches(matches).map(row => row.title), retained)
  assert.deepEqual(displayTaskNames(hidden), [])
  assert.deepEqual(displayTaskMatches(matches.slice(0, hidden.length)), [])
})

test('중복 과업은 처음 등장한 위치에 한 번 남기고 서로 다른 판정·근거·출처는 보존한다', () => {
  const title = '인증 API v2.1 연동'
  const wrapped = '인증 API\nv2.1 연동'
  assert.deepEqual(displayTaskNames([wrapped, '서비스 실행 환경', title + '.', '인증 API v2.0 연동']), [wrapped, '인증 API v2.0 연동'])
  const [sample] = example().taskMatches!
  const sources = [
    { sourceKind: 'PUBLIC_SOURCE', sourceCode: 'G2B', basisDate: '2026-11-15' },
    { sourceKind: 'MEMBER_INPUT', sourceCode: null, basisDate: null },
  ]
  const first = { ...sample, requirementId: 'first', title, reason: '연동 실적 확인.', relevance: 'DIRECT', comparable: true, companyEvidence: sources }
  const named = { ...sources[0], name: '특허 A' }
  const rows = displayTaskMatches([
    first, { ...first, requirementId: 'duplicate', title: wrapped, reason: '연동 실적 확인', companyEvidence: [...sources].reverse() },
    { ...first, requirementId: 'judgment', relevance: 'PARTIAL' }, { ...first, requirementId: 'reason', reason: '추가 검토 필요' },
    { ...first, requirementId: 'source', companyEvidence: [sources[0]] },
    { ...first, requirementId: 'named', companyEvidence: [named] },
    { ...first, requirementId: 'untitled-1', title: null }, { ...first, requirementId: 'untitled-2', title: null },
  ])
  assert.deepEqual(rows.map(row => row.requirementId), ['first', 'judgment', 'reason', 'source', 'named', 'untitled-1', 'untitled-2'])
  assert.equal(rows[0].reason, '연동 실적 확인')
  assert.equal(first.reason, '연동 실적 확인.')
})

test('구분선 행은 판정과 함께 숨기고 이름 미제공 과업의 근거와 서버 집계는 유지한다', () => {
  const analysis = example()
  const [first, second, third] = analysis.taskMatches!
  analysis.taskMatches = [
    { ...first, title: '─'.repeat(80), reason: '구분선의 판정 설명' },
    { ...second, title: '※ 클라우드\u0001전환', reason: '실적\u0001확인' },
    { ...third, title: null, reason: '이름 없는 과업의 근거' },
  ]
  const shown = displayTaskMatches(analysis.taskMatches)
  assert.deepEqual(shown.map(task => task.requirementId), [second.requirementId, third.requirementId])
  assert.equal(shown[0].title, '클라우드 전환')
  assert.equal(analysis.taskMatches[1].title, '※ 클라우드\u0001전환')
  const html = renderToStaticMarkup(createElement(NoticeAnalysisReview, { analysis }))
  assert.match(html, /실적 확인/)
  assert.match(html, /이름 없는 과업의 근거/)
  assert.doesNotMatch(html, /구분선의 판정 설명/)
  assert.match(html, /핵심 과업 4개 중 3개 실적 근거 있음 · 1개 비교 불가 · 표에 표시 2개/)
})

test('OR의 미충족 대안이 전체 판정에 영향을 주지 않고 개수는 해당하는 세부 조건만 센다', () => {
  const analysis = example('review-groups')
  const leaves = analysis.eligibilityConditions!
  leaves[2] = { ...leaves[2], status: 'PARTICIPATION_RESTRICTED' }
  leaves.push({ ...leaves[0], conditionId: 'na', requirement: '공동수급 시 적용', notApplicable: true, status: null })
  assert.deepEqual(eligibilityHeadline(analysis), { status: 'ready', text: '충족', count: '판정 조건 4개 중 3개 충족 · 원문 참고 3건' })
  const html = renderToStaticMarkup(createElement(NoticeEligibilityConditions, { conditions: leaves, groups: analysis.eligibilityGroups, onOpen() {} }))
  assert.match(html, /aria-level="4"><strong>다음을 모두 충족/)
  assert.match(html, /aria-level="5"><strong>다음 중 하나 이상 충족<\/strong><span data-eligibility="SATISFIED">충족/)
  assert.match(html, /정보통신공사업 등록 · 참여 제한 · 검토 내용 보기/)
  assert.match(html, /공동수급 시 적용 · 해당 없음/)
})

test('같은 원문 확인 상태라도 OR 조건은 판정에 남고 참고 줄에는 공개된 사유와 원문만 나온다', () => {
  const analysis = example('review-groups')
  const leaves = analysis.eligibilityConditions!
  const renderConditions = () => renderToStaticMarkup(createElement(NoticeEligibilityConditions, { conditions: leaves, groups: analysis.eligibilityGroups, onOpen() {} }))
  const [judged, references] = renderConditions().split('<details')
  assert.match(judged, /정보통신공사업 등록 · 원문 확인 필요 · 검토 내용 보기/)
  assert.doesNotMatch(judged, /공동수급체 구성원 5개사 이하/)
  assert.doesNotMatch(references, /정보통신공사업 등록/)
  assert.equal(groupEligibility(leaves).attention.length, 1)
  assert.match(references, /공동수급 협정서 제출 방법<\/strong><p>공고에 비교 정보가 없습니다/)
  assert.match(references, /계약 체결 후 착수계 제출<\/strong><p>참가 자격의 필수 조건이 아닙니다/)
  assert.match(references, /공동수급체 구성원 5개사 이하<\/strong><p>공동수급으로 참여할 때만 해당하는 조건입니다\./)
  assert.match(references, /공고 원문 4쪽<\/span><blockquote>계약 체결 후 7일 이내에 착수계를 제출한다/)
  assert.doesNotMatch(references, /판정 기준일|등록된 회사 정보|COMPARISON_MISSING|NOT_MANDATORY|<dl|<button/)
  for (const leaf of leaves.filter(c => c.referenceOnly)) {
    leaf.reason = null
    leaf.noticeEvidence = null
  }
  const redacted = renderConditions().split('<details')[1]
  assert.match(redacted, /원문 참고 3건/)
  assert.doesNotMatch(redacted, /필수 조건이 아닙니다|공고에 비교 정보가 없습니다|공동수급으로 참여할 때만|원문 [0-9]+쪽|<blockquote/)
})

test('원문 참고 27건은 접어 두고 세 판정 조건과 원문 링크를 구분한다', () => {
  const analysis = example()
  const judged = analysis.eligibilityConditions!
  const references = Array.from({ length: 27 }, (_, index) => ({
    ...judged[0], referenceOnly: true, conditionId: `ref-${index}`, requirement: `원문 조항 ${index + 1}`,
    status: 'SOURCE_REVIEW_REQUIRED', reason: 'COMPARISON_MISSING', parentRuleId: 'ref-group',
    requiredValue: null, companyValue: null, referenceDate: null, referenceDateType: null, suggestedAction: null,
  }))
  analysis.eligibilityConditions = [...judged, ...references]
  assert.equal(eligibilityHeadline(analysis).count, '판정 조건 3개 중 3개 충족 · 원문 참고 27건')
  assert.equal(groupEligibility(analysis.eligibilityConditions).attention.length, 0)
  const html = renderToStaticMarkup(createElement(NoticeEligibilityConditions, {
    conditions: analysis.eligibilityConditions, onOpen() {}, originalUrl: 'https://example.org/notice',
    groups: [{ ruleId: 'ref-group', parentRuleId: null, logicalOperator: 'UNKNOWN', status: null, notApplicable: false }],
  }))
  const start = html.indexOf('<details')
  assert.ok(start > 0)
  assert.doesNotMatch(html.slice(0, start), /원문 조항|조건 간 관계/)
  assert.match(html.slice(start), /<details[^>]*><summary>원문 참고 27건<\/summary>/)
  assert.doesNotMatch(html.slice(start), /<details[^>]* open/)
  assert.match(html.slice(start), /원문 조항 27/)
  assert.match(html.slice(start), /href="https:\/\/example.org\/notice"/)
  analysis.eligibilityConditions = references
  assert.equal(eligibilityHeadline(analysis).count, '판정 조건 0개 · 원문 참고 27건')
  assert.equal(groupEligibility([{ ...references[0], referenceOnly: undefined }]).attention.length, 1)
})

test('관계 미확인과 제외 묶음은 각각 원문 안내와 제외 의미를 표시하고 빈 그룹도 판정을 유지한다', () => {
  const groups = example('review-groups').eligibilityGroups!
  const html = renderToStaticMarkup(createElement(NoticeEligibilityConditions, { conditions: [], groups: [
    { ...groups[0], logicalOperator: 'UNKNOWN', status: 'SOURCE_REVIEW_REQUIRED' },
    { ...groups[1], logicalOperator: 'NOT', notApplicable: true, status: null },
  ], onOpen() {} }))
  assert.match(html, /조건 간 관계를 확인할 수 없습니다. 원문을 확인해 주세요./)
  assert.match(html, /다음에 해당하면 참가 불가<\/strong><span>해당 없음/)
  assert.doesNotMatch(html, /다음을 모두 충족|세부 자격 조건은 아직/)
})

test('묶음 필드가 없는 응답도 조건을 표시하고 결과가 없으면 개수를 표시하지 않는다', () => {
  const analysis = example('review-info')
  const html = renderToStaticMarkup(createElement(NoticeEligibilityConditions, { conditions: analysis.eligibilityConditions!, onOpen() {} }))
  assert.match(html, /충족한 조건 2개 보기/)
  assert.match(html, /최근 5년 문서 검색 시스템 구축 실적 · 회사 정보 확인 필요/)
  assert.equal(eligibilityHeadline(example('review-before')).count, null)
})

test('서버의 추천 그룹과 두 판정 축을 표시하고 비교 개수를 적합도 점수로 바꾸지 않는다', () => {
  const html = render('review-priority')
  const summary = renderToStaticMarkup(createElement(NoticeReviewSummary, { analysis: example(), onReview() {} }))
  assert.match(summary, /우선 검토/)
  assert.match(summary, /참여 자격/)
  assert.match(html, /4개 중 3개 실적 근거 있음 · 1개 비교 불가/)
  assert.match(html, /적합도 높음/)
  assert.doesNotMatch(html, /83점|100%|3개 일치|유사 실적 3건/)
  assert.equal((html.match(/<table\b/g) ?? []).length, 1)
  assert.match(html, /<tbody aria-label="참여 자격"/)
  assert.match(html, /<tbody aria-label="과업 연관성"/)
  assert.match(html, /<tbody aria-label="평가 준비"/)
  assert.doesNotMatch(html, /data-reading-scene=|aria-expanded=/)
})

test('정보 부족은 충족으로 추정하지 않고 해당 없음도 충족 수에 넣지 않는다', () => {
  const analysis = example('review-info')
  const list = groupEligibility([...analysis.eligibilityConditions!, { ...analysis.eligibilityConditions![0], conditionId: 'na', status: null, notApplicable: true }])
  assert.equal(list.attention.length, 1)
  assert.equal(list.satisfied.length, 2)
  assert.equal(list.notApplicable.length, 1)
  assert.match(render('review-info'), /회사 정보 확인 필요/)
})

test('공개되지 않은 사유와 회사 값은 예시 또는 과업 제목으로 보충하지 않는다', () => {
  const html = render('review-public')
  assert.match(html, /공공 정보 기준/)
  assert.doesNotMatch(html, /문서 검색·질의응답 구축 경험을|2024년|시범 운영 경험/)
  assert.equal(analysisReview(example('review-public'))?.reason, null)
  assert.equal(analysisValue({ source: 'private', value: 'secret' }), null)
})

test('핵심 과업 없음과 분석 전을 구분하고 자격 판정은 유지한다', () => {
  assert.match(render('review-no-tasks'), /판단 보류/)
  assert.match(render('review-no-tasks'), /핵심 과업이 없는 공고/)
  assert.match(render('review-no-tasks'), /소프트웨어사업자 등록 · 충족/)
  assert.equal(analysisReview(example('review-before')), null)
  assert.equal(render('review-before'), '')
  const summary = renderToStaticMarkup(createElement(NoticeReviewSummary, { analysis: example('review-before'), onReview() {} }))
  assert.match(summary, /분석 전/)
  assert.doesNotMatch(summary, /충족|높음|0%/)
})

test('정정 대기에서도 기존 결과를 보여 주며 바뀐 항목과 재확인 상태를 표시한다', () => {
  const html = render('review-correction')
  assert.match(html, /소프트웨어사업자 등록/)
  assert.match(html, /근거 있음/)
  assert.match(html, /정정 전 공고 기준/)
  assert.match(html, /입찰 마감 일시 · 추정가격 · 첨부 문서/)
  assert.match(html, /다시 확인하고 있습니다/)
})

test('무효화된 결과는 요약에 남겨두지 않고 알 수 없는 코드는 확인 상태로 표시한다', () => {
  const base = example()
  assert.equal(analysisReview({ ...base, currentValidity: 'INVALIDATED' }), null)
  const unknown = analysisReview({ ...base, recommendation: { ...base.recommendation!, group: 'constructor', taskFit: 'new-grade', eligibilityStatus: 'new-state' } })
  assert.equal(unknown?.group, '검토 결과')
  assert.equal(unknown?.eligibility, '확인 필요')
  assert.equal(unknown?.taskFit, '판단 보류')
  const html = renderToStaticMarkup(createElement(NoticeReviewSummary, { analysis: { ...base, reasons: [] }, onReview() {} }))
  assert.doesNotMatch(html, /문서 검색·질의응답 구축 경험/)
})

test('개발 예시는 공고와 신청 단위 ID를 분리하고 잠정 마감을 보존한다', async () => {
  const notice = await createNoticePreview('review-priority').detail('00000000-0000-4000-8000-000000000001')
  assert.notEqual(notice.noticeId, notice.applicationUnits[0].applicationUnitId)
  assert.equal(notice.representativeDeadline?.provisional, true)
  assert.equal(notice.schedules.length, 3)
  assert.equal(notice.originalUrl, null)
})

test('제출 항목은 requiredness와 조건을 보존하고 확인 전을 선택으로 확정하지 않는다', () => {
  const items = example().submissionItems!
  const html = renderToStaticMarkup(createElement(NoticeSubmissionDetails, { items }))
  assert.match(html, /조건부 필수/)
  assert.match(html, /공동수급으로 참여하는 경우/)
  assert.match(html, /2026\. 11\. 23\. 18:00/)
  assert.equal(submissionRequiredLabel({ ...items[0], required: false, requiredness: 'UNKNOWN' }), '필수 여부 확인 필요')
  assert.equal(renderToStaticMarkup(createElement(NoticeSubmissionDetails, { items: null })), '')
})

test('평가 준비 상태는 점수로 바꾸지 않고 비공개 사유는 숨긴다', () => {
  assert.match(render('review-priority'), /<tbody aria-label="평가 준비"/)
  assert.match(render('review-priority'), /준비 필요/)
  assert.doesNotMatch(render('review-priority'), /예상 점수|80점|100%/)
  assert.doesNotMatch(render('review-public'), /투입 인력 계획을 준비/)
})
