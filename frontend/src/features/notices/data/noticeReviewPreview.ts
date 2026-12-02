import type { AnalysisEligibilityCondition, NoticeAnalysisDetail } from '../api/noticeAnalysisApi'
import type { NoticeFitScoreValue } from '../lib/noticeFitScore'

/** 8.1 score-shaped layout fixture, deliberately separate from the current 8.2 response. */
export function createReviewScorePreview(scenario: string): NoticeFitScoreValue | null {
  if (scenario === 'review-priority' || scenario === 'review-correction') return { official: 82.5, bonus: 3, total: 85.5 }
  if (scenario === 'review-info') return { official: 65, bonus: 3, total: 68 }
  return null
}

/** Synthetic 8.2 fixtures, dynamically loaded only by the explicit development preview. */
export function createReviewPreview(scenario: string, noticeId: string, noticeVersionId: string): NoticeAnalysisDetail {
  const condition = (number: number, requirement: string, requiredValue: string, companyValue: string, reason: string): AnalysisEligibilityCondition => ({
    conditionId: `41000000-0000-4000-8000-${String(number).padStart(12, '0')}`,
    parentRuleId: null, referenceOnly: false, category: number === 1 ? 'INDUSTRY' : number === 2 ? 'COMPANY_SIZE' : 'PROJECT_EXPERIENCE',
    requirement, requiredValue, companyValue, status: 'SATISFIED', notApplicable: false,
    referenceDate: '2026-11-24', referenceDateType: 'BID_CLOSE', reason,
    noticeEvidence: null, companyEvidence: [], suggestedAction: null,
  })
  const result: NoticeAnalysisDetail = {
    noticeId, noticeVersionId, analysisId: '40000000-0000-4000-8000-000000000001',
    jobStatus: 'SUCCEEDED', currentValidity: 'CURRENT', dataBasis: 'COMPANY_SHARED', analysisVersion: 1,
    analyzedAt: '2026-11-10T00:00:00Z', pendingNoticeCorrection: null,
    recommendation: { group: 'PRIORITY_REVIEW', eligibilityStatus: 'SATISFIED', taskFit: 'HIGH', score: { official: 32, bonus: 0, total: 32, notEvaluableItemCount: 3, notEvaluablePoints: 60 }, taskFitCoverage: { comparableTaskCount: 3, totalTaskCount: 4, ratio: 0.75, evidencedTaskCount: 3, nonComparableTaskCount: 1 } },
    reasons: [{ code: 'EXAMPLE_RELATED_WORK', text: '문서 검색·질의응답 구축 경험을 이번 사업에 활용할 수 있습니다.', ref: { type: 'REQUIREMENT_RESULT', id: '42000000-0000-4000-8000-000000000001' } }],
    eligibilityGroups: [],
    eligibilityConditions: [
      condition(1, '소프트웨어사업자 등록', '소프트웨어사업자(컴퓨터관련서비스사업), 업종코드 1468', '소프트웨어사업자 등록 확인', '등록된 업종이 공고의 소프트웨어사업자 요건에 해당합니다.'),
      condition(2, '중소기업 확인', '유효한 중소기업 확인서', '중소기업 확인서 · 2027년 3월 31일까지 유효', '입찰 마감일 기준으로 확인서의 유효기간이 남아 있습니다.'),
      condition(3, '최근 5년 문서 검색 시스템 구축 실적', '최근 5년 이내 문서 검색·질의응답 시스템 구축 실적', '2024년 공공 문서 검색 시스템 구축', '등록된 실적의 수행 범위에서 문서 검색과 질의응답 시스템 구축 경험이 확인됩니다.'),
    ],
    taskMatches: [
      { requirementId: '43000000-0000-4000-8000-000000000001', title: '자연어 문서 검색 · 근거 기반 답변', relevance: 'DIRECT', reason: '자연어 문서 검색과 근거 기반 답변 생성은 기존 공공 문서 검색 시스템에서 수행한 업무입니다.', companyEvidence: [{ sourceKind: 'PUBLIC_SOURCE', sourceCode: 'G2B_CONTRACT', basisDate: '2026-10-20' }] },
      { requirementId: '43000000-0000-4000-8000-000000000002', title: '외부 시스템 연계 · 통합 인증', relevance: 'DIRECT', reason: '업무 포털 고도화 과정에서 외부 시스템 API 연계와 통합 인증을 구축한 경험이 있습니다.', companyEvidence: [] },
      // 원천 텍스트를 다시 읽지 못하면 이름이 null
      { requirementId: '43000000-0000-4000-8000-000000000003', title: null, relevance: 'PARTIAL', reason: '시범 운영 경험은 있으나, 이번 사업의 운영 지원 범위는 별도 확인이 필요합니다.', companyEvidence: [] },
      // 11-12 BE3: 비교 불가 과업(relevance null, 이유 문구)
      { requirementId: '43000000-0000-4000-8000-000000000004', title: '운영 지원 및 기타 과업', relevance: null, comparable: false, nonComparableReason: 'NOTICE_TEXT_AMBIGUOUS', reason: '과업 범위가 분명하지 않아 비교하기 어렵습니다. 공고 원문에서 과업 내용을 확인해 주세요.', companyEvidence: [] },
    ],
    requiredActions: [], companyStrengths: [],
    // 상위 항목(leaf=false)은 묶음 제목, 배점 합계는 leaf만. 이름 · 배점이 null일 수 있다
    evaluationItems: [
      { evaluationCriterionId: '45000000-0000-4000-8000-000000000010', title: '기술평가', points: 80, unit: 'POINT', parentCriterionId: null, leaf: false, preparationStatus: 'NOT_EVALUATED', reason: '하위 항목으로 평가합니다.', companyEvidence: [] },
      { evaluationCriterionId: '45000000-0000-4000-8000-000000000001', title: '유사 사업 수행 실적', points: 20, unit: 'POINT', parentCriterionId: '45000000-0000-4000-8000-000000000010', leaf: true, preparationStatus: 'READY', reason: '등록된 유사 사업의 수행 범위를 설명할 자료가 확인됩니다.', companyEvidence: [{ sourceKind: 'PUBLIC_SOURCE', sourceCode: 'G2B_CONTRACT', basisDate: '2026-10-20' }] },
      { evaluationCriterionId: '45000000-0000-4000-8000-000000000002', title: '운영 지원 체계', points: 30, unit: 'POINT', parentCriterionId: '45000000-0000-4000-8000-000000000010', leaf: true, preparationStatus: 'PREPARATION_REQUIRED', reason: '제안하는 운영 지원 체계와 투입 인력 계획을 준비해야 합니다.', companyEvidence: [] },
      { evaluationCriterionId: '45000000-0000-4000-8000-000000000003', title: null, points: null, unit: null, parentCriterionId: '45000000-0000-4000-8000-000000000010', leaf: true, preparationStatus: 'SOURCE_REVIEW_REQUIRED', reason: '공고 원문에서 평가 내용을 확인해야 합니다.', companyEvidence: [] },
      { evaluationCriterionId: '45000000-0000-4000-8000-000000000004', title: '가격평가', points: 20, unit: 'POINT', parentCriterionId: null, leaf: true, preparationStatus: 'NOT_APPLICABLE', reason: '입찰 가격으로 평가하는 항목입니다.', companyEvidence: [] },
    ],
    submissionItems: [
      { submissionItemId: '46000000-0000-4000-8000-000000000001', name: '제안서', description: '구축 범위, 추진 일정, 운영 지원 계획', required: true, requiredness: 'MANDATORY', requiredCondition: null, phase: null, deadline: '2026-11-24T09:00:00Z', formats: ['PDF'] },
      { submissionItemId: '46000000-0000-4000-8000-000000000002', name: '유사 사업 실적 확인 자료', description: '발주기관, 수행 기간 및 수행 범위가 포함된 실적 자료', required: true, requiredness: 'MANDATORY', requiredCondition: null, phase: null, deadline: '2026-11-24T09:00:00Z', formats: ['PDF'] },
      { submissionItemId: '46000000-0000-4000-8000-000000000003', name: '공동수급 협정서', description: null, required: true, requiredness: 'CONDITIONAL', requiredCondition: '공동수급으로 참여하는 경우', phase: null, deadline: '2026-11-23T09:00:00Z', formats: null },
    ],
  }
  if (scenario === 'review-groups') {
    const all = '41100000-0000-4000-8000-000000000001'
    const either = '41100000-0000-4000-8000-000000000002'
    result.eligibilityGroups = [
      { ruleId: all, parentRuleId: null, logicalOperator: 'AND', notApplicable: false, status: 'SATISFIED' },
      { ruleId: either, parentRuleId: all, logicalOperator: 'OR', notApplicable: false, status: 'SATISFIED' },
    ]
    result.eligibilityConditions = [
      { ...condition(1, '소프트웨어사업자 신고', '소프트웨어사업자 신고', '신고 확인', '신고 내역을 확인했습니다.'), parentRuleId: all },
      { ...condition(2, '직접생산확인증명', '유효한 직접생산확인증명서', '증명서 확인', '유효한 증명서를 확인했습니다.'), category: 'CERTIFICATION', parentRuleId: either },
      { ...condition(3, '정보통신공사업 등록', '정보통신공사업 등록', '', '공고 원문에서 적용 범위를 확인해 주세요.'), category: 'INDUSTRY', parentRuleId: either, companyValue: null, status: 'SOURCE_REVIEW_REQUIRED' },
      { ...condition(4, '중소기업', '중소기업 확인서', '중소기업 확인', '유효한 중소기업 확인서가 있습니다.'), category: 'COMPANY_SIZE' },
      { ...condition(5, '공동수급 협정서 제출 방법', '', '', 'COMPARISON_MISSING'), parentRuleId: all, referenceOnly: true, status: 'SOURCE_REVIEW_REQUIRED', requiredValue: null, companyValue: null, referenceDate: null, referenceDateType: null },
      { ...condition(6, '계약 체결 후 착수계 제출', '', '', 'NOT_MANDATORY'), referenceOnly: true, status: 'SOURCE_REVIEW_REQUIRED', requiredValue: null, companyValue: null, referenceDate: null, referenceDateType: null,
        noticeEvidence: { quote: '계약 체결 후 7일 이내에 착수계를 제출한다.', page: 4 } },
      { ...condition(7, '공동수급체 구성원 5개사 이하', '', '', 'CONSORTIUM_ONLY'), referenceOnly: true,
        status: 'SOURCE_REVIEW_REQUIRED', requiredValue: null, companyValue: null, referenceDate: null, referenceDateType: null },
    ]
  }
  if (scenario === 'review-info' || scenario === 'review-public') {
    result.recommendation = { ...result.recommendation!, group: 'ENRICHMENT_REQUIRED', eligibilityStatus: 'COMPANY_INFO_REQUIRED' }
    result.reasons = [{ code: 'EXAMPLE_MISSING_DOCUMENT', text: '과업 경험은 연결되지만, 실적 확인 자료를 먼저 확인해야 합니다.', ref: { type: 'ELIGIBILITY_RESULT', id: '44000000-0000-4000-8000-000000000001' } }]
    result.eligibilityConditions![2] = { ...result.eligibilityConditions![2], status: 'COMPANY_INFO_REQUIRED', companyValue: null, reason: '등록된 회사 정보에서 수행 범위를 확인할 수 있는 실적 자료가 부족합니다.', suggestedAction: { type: 'ADD_INFORMATION', requestedField: 'project', documentType: 'PROJECT_EVIDENCE' } }
    result.requiredActions = [{ code: 'EXAMPLE_ADD_PROJECT', text: '문서 검색 구축 실적의 수행 범위와 완료 시점을 확인해 주세요.', ref: { type: 'ELIGIBILITY_RESULT', id: '44000000-0000-4000-8000-000000000001' } }]
  }
  if (scenario === 'review-correction') {
    result.currentValidity = 'REVIEW_REQUIRED'
    result.pendingNoticeCorrection = { order: '002', detectedAt: '2026-11-10T01:00:00Z', changedFields: ['schedule/BID_CLOSE', 'amount/ESTIMATED_PRICE', 'documents'] }
  }
  if (scenario === 'review-public') {
    result.dataBasis = 'PUBLIC_ONLY'
    result.reasons = []; result.requiredActions = []
    result.eligibilityConditions = result.eligibilityConditions!.map(c => ({ ...c, companyValue: null, reason: null, noticeEvidence: null, suggestedAction: { type: 'VERIFY_AFFILIATION' } }))
    // 근거를 볼 수 없어도 reason은 정해진 문구로 온다
    result.taskMatches = result.taskMatches!.map(t => ({ ...t, reason: '공공 정보 기준이라 회사 근거를 볼 수 없습니다.', companyEvidence: [] }))
    result.evaluationItems = result.evaluationItems!.map(item => ({ ...item, reason: '공공 정보 기준이라 회사 근거를 볼 수 없습니다.', companyEvidence: [] }))
  }
  if (scenario === 'review-no-tasks') {
    result.recommendation = { group: 'ENRICHMENT_REQUIRED', eligibilityStatus: 'SATISFIED', taskFit: 'UNDETERMINED', taskFitCoverage: { comparableTaskCount: 0, totalTaskCount: 0, ratio: null } }
    result.taskMatches = []; result.reasons = []
  }
  if (scenario === 'review-before') return { noticeId, noticeVersionId, analysisId: null, jobStatus: 'NOT_REQUESTED', currentValidity: 'NO_RESULT', analysisRequestable: true, recommendation: null, taskMatches: null, pendingNoticeCorrection: null }
  return result
}
