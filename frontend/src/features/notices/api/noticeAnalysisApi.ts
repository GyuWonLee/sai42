import { api } from '../../../shared/api/httpClient'

/** 8.1 recommendation cards only. A maximum score is not provided. */
export type RecommendationScore = { official: number; bonus: number; total: number
  /** 11-12 FE 요청(A안): 점수를 못 매긴 정성 항목(NOT_EVALUABLE) 수와 그 배점 합계. 오면 '평가 불가 n개 항목(m점) 제외' */
  notEvaluableItemCount?: number | null; notEvaluablePoints?: number | null }

export type TaskFitCoverage = {
  comparableTaskCount: number; totalTaskCount: number; ratio: number | null
  evidencedTaskCount?: number | null; nonComparableTaskCount?: number | null
  inputLimit?: { type: string; totalProjectCount: number; sentProjectCount: number; shortenedProjectCount: number; message: string } | null
}

/** BE3 8.2 / 8.5. NO_RESULT is a successful, minimal response. */
export type AnalysisState = {
  noticeId?: string
  jobStatus: 'NOT_REQUESTED' | 'QUEUED' | 'PROCESSING' | 'SUCCEEDED' | 'FAILED' | 'CANCELLED'
  currentValidity: 'NO_RESULT' | 'CURRENT' | 'REVIEW_REQUIRED' | 'INVALIDATED'
}
export type NoticeAnalysisDetail = AnalysisState & {
  analysisId?: string | null
  reason?: string | null
  analysisRequestable?: boolean | null
  noticeVersionId?: string
  analyzedAt?: string | null
  dataBasis?: 'COMPANY_SHARED' | 'PUBLIC_ONLY'
  analysisVersion?: number
  reasons?: AnalysisPhrase[] | null
  companyStrengths?: AnalysisPhrase[] | null
  requiredActions?: AnalysisPhrase[] | null
  eligibilityConditions?: AnalysisEligibilityCondition[] | null
  eligibilityGroups?: AnalysisEligibilityGroup[] | null
  taskMatches?: AnalysisTaskMatch[] | null
  evaluationItems?: AnalysisEvaluationItem[] | null
  submissionItems?: AnalysisSubmissionItem[] | null
  pendingNoticeCorrection?: { order: string; detectedAt: string; changedFields: string[] } | null
  recommendation?: {
    /** 11-10: 목록(8.1)과 같은 점수. 없으면 null */
    score?: RecommendationScore | null
    /** 추천 이유 한 문장. 없으면 null */
    reason?: string | null
    group: string
    eligibilityStatus: string
    taskFit: string
    /** 11-12 BE3 제안: evidencedTaskCount = 근거 있는 과업(DIRECT · PARTIAL · INDIRECT), nonComparableTaskCount = 비교 불가 과업 */
    taskFitCoverage: TaskFitCoverage
  } | null
}
export type AnalysisPhrase = {
  code: string
  text: string
  ref: { type: string; id: string } | null
}
export type AnalysisEligibilityCondition = {
  referenceOnly?: boolean
  conditionId: string
  parentRuleId?: string | null
  category: string
  requirement: string
  requiredValue: unknown
  companyValue: unknown
  notApplicable: boolean
  status: string | null
  referenceDate: string | null
  referenceDateType: string | null
  reason: string | null
  noticeEvidence: unknown
  companyEvidence: unknown[]
  suggestedAction: { type: string; requestedField?: string; documentType?: string } | null
}
export type AnalysisEligibilityGroup = {
  ruleId: string
  parentRuleId: string | null
  logicalOperator: 'AND' | 'OR' | 'NOT' | 'UNKNOWN'
  notApplicable: boolean
  status: string | null
}
/*
 * 11-10: 과업 · 평가 항목에 이름과 근거가 붙었다. 배열 순서로 공고 과업과 맞추지 않는다.
 * - reason: 근거를 볼 수 없어도 정해진 문구가 늘 온다(예전에는 null)
 * - title(평가 항목은 points도): 원천 텍스트를 다시 읽지 못하면 null → 번호 대신 대체 문구
 * - companyEvidence: 아직 빈 배열. 비면 근거 줄을 숨긴다
 * - evaluationItems: 상위 항목(leaf=false)도 온다. 묶음 제목으로 쓰고 배점 합계는 leaf만. 정량 · 정성 구분은 아직 없다
 */
/** name: 근거 이름(특허명·수행 과제명, 11-17). 이름이 따로 없는 근거는 없다 */
export type CompanyEvidenceSource = { sourceKind: 'PUBLIC_SOURCE' | 'MEMBER_INPUT' | 'DOCUMENT_REVIEW' | string; sourceCode: string | null; basisDate: string | null; name?: string | null }
export type TaskRelevance = 'DIRECT' | 'PARTIAL' | 'INDIRECT' | 'NO_EVIDENCE'
/** 11-12 BE3: comparable=false면 실적과 비교하지 못한 과업. 이때 relevance는 null, reason은 이유 문구 */
export type NonComparableReason = 'NOTICE_TEXT_AMBIGUOUS' | 'COMPANY_INFORMATION_INSUFFICIENT'
export type AnalysisTaskMatch = { requirementId: string; title?: string | null; relevance: TaskRelevance | string | null; comparable?: boolean; nonComparableReason?: NonComparableReason | string | null; reason: string | null; companyEvidence?: CompanyEvidenceSource[] | null }
export type PreparationStatus = 'READY' | 'PREPARATION_REQUIRED' | 'COMPANY_INFO_REQUIRED' | 'SOURCE_REVIEW_REQUIRED' | 'NOT_APPLICABLE' | 'NOT_EVALUATED'
export type AnalysisEvaluationItem = {
  evaluationCriterionId: string; title?: string | null; points?: number | null; unit?: string | null
  parentCriterionId?: string | null; leaf?: boolean
  preparationStatus: PreparationStatus | string; reason: string | null; companyEvidence?: CompanyEvidenceSource[] | null
}
export type AnalysisSubmissionItem = {
  submissionItemId: string; name: string; description: string | null
  required: boolean; requiredness: 'MANDATORY' | 'CONDITIONAL' | 'OPTIONAL' | 'UNKNOWN'
  requiredCondition: string | null; phase: string | null; deadline: string | null; formats: string[] | null
}
export type NoticeAnalysisSummary = AnalysisState & {
  noticeId: string
  recommendationGroup: string | null
  eligibilityStatus: string | null
  taskFit: string | null
  representativeReason: string | null
}

/** 8.1 추천 카드. 순위 번호는 오지 않는다(순서가 곧 정렬) */
export type RecommendationGroupCode = 'PRIORITY_REVIEW' | 'FIT_REVIEW' | 'CHECK_BEFORE_REVIEW' | 'ENRICHMENT_REQUIRED' | 'EXCLUDED_ELIGIBILITY' | 'EXCLUDED_TASK_FIT'
export type RecommendationCard = {
  recommendationId: string; noticeId: string; parentNoticeId: string | null; noticeVersionId: string; title: string; organization: string
  group: RecommendationGroupCode | string; eligibilityStatus: string; taskFit: string; representativeReason: string | null
  needsCompanyInput: boolean; needsSourceReview: boolean
  representativeDeadline: { type: string; at: string } | null
  jobStatus: AnalysisState['jobStatus']; currentValidity: AnalysisState['currentValidity']
  dataBasis: 'COMPANY_SHARED' | 'PUBLIC_ONLY'; analysisVersion: number
  pendingNoticeCorrection: { order: string | null; detectedAt: string; changedFields: string[] } | null
  score: RecommendationScore | null
  /** 11-11 BE3 추가: 추정가격(7.1 amount와 같은 값). BE2가 채우기 전에는 null */
  amount?: { value: number; currency: string | null } | null
  /** 자격 조건 수(해당 없음 제외) · 그중 충족 수. 8.2 자격 조건 목록과 같은 기준 */
  eligibilitySummary?: { satisfied: number; total: number } | null
  /** 과업과 직접 · 부분 관련으로 연결된 회사 실적 수(같은 실적은 한 번). 근거를 볼 수 없으면 null */
  relatedProjectCount?: number | null
}
/** 회사 단위 진행 상태(필터 · 커서와 무관). 목록이 비었을 때 이유를 나눈다 */
export type RecommendationProgress = { queued: number; processing: number; interestConfigured: boolean }
export type RecommendationPage = { items: RecommendationCard[]; nextCursor: string | null; hasNext: boolean; analysisState: RecommendationProgress }
export type RecommendationQuery = { groups?: RecommendationGroupCode[]; cursor?: string | null; size?: number }

/** 8.3 추천 변경 이력. 최신순. 게시(INITIAL · REPLACE) · 무효화 · 실패 */
export type AnalysisChangeVersions = { noticeVersionId: string | null; noticeVersionNo: number | null; companyProfileVersion: number | null }
export type PublishedAnalysis = { analysisId: string; analysisVersion: number | null; recommendationGroup: string | null; eligibilityStatus: string | null; taskFit: string | null; versions: AnalysisChangeVersions }
export type AnalysisChangeEvent = {
  eventId: string; eventType: 'ANALYSIS_PUBLISHED' | 'ANALYSIS_INVALIDATED' | 'ANALYSIS_FAILED' | string; occurredAt: string
  trigger: string | null; versions?: AnalysisChangeVersions
  publication?: { changeType: 'INITIAL' | 'REPLACE' | string; before: PublishedAnalysis | null; after: PublishedAnalysis | null }
  invalidation?: { analysisId: string; invalidationId: string; reason: string; invalidatedAt: string; sourceOccurredAt: string }
  failure?: { analysisJobId: string; analysisJobItemId: string; error: { code: string | null; retryable: boolean | null } }
}

/** 분석 작업(요청 응답 · 8.5 상태 조회) */
export type AnalysisJobStatus = AnalysisState['jobStatus']
export type AnalysisJobAccepted = { analysisJobId: string; jobStatus: AnalysisJobStatus; dataBasis: string }
export type AnalysisJob = { analysisJobId: string; jobStatus: AnalysisJobStatus; trigger: string; dataBasis: string; affectedNoticeCount: number; completedNoticeCount: number; error: { code: string } | null }
export const isJobDone = (status: AnalysisJobStatus) => status !== 'QUEUED' && status !== 'PROCESSING'

const id = encodeURIComponent
export function createNoticeAnalysisApi(request: typeof api = api) {
  const company = (companyId: string) => '/companies/' + id(companyId)
  return {
    /** 8.1 추천 목록(회사 연결 사용자는 회사 자료 포함, 관리자 후보는 공개 정보만) */
    recommendations: (companyId: string, query: RecommendationQuery = {}, signal?: AbortSignal) => {
      const q = new URLSearchParams({ size: String(query.size ?? 100) })
      query.groups?.forEach(group => q.append('group[]', group))
      if (query.cursor) q.set('cursor', query.cursor)
      return request<RecommendationPage>('GET', company(companyId) + '/recommendations?' + q, { signal }).then(r => r.data)
    },
    /** 8.3 이 공고의 판정 변경 이력(회사 연결 사용자만) */
    changes: (companyId: string, noticeId: string, signal?: AbortSignal) =>
      request<{ items: AnalysisChangeEvent[]; nextCursor: string | null; hasNext: boolean }>('GET', company(companyId) + '/notices/' + id(noticeId) + '/analysis/changes?size=20', { signal }).then(r => r.data.items),
    /** 8.4 분석 요청. 같은 조건의 작업이 돌고 있으면 그 작업 ID가 온다. 회사 연결 사용자만(후보 403) */
    request: (companyId: string, noticeId: string, signal?: AbortSignal) =>
      request<AnalysisJobAccepted>('POST', company(companyId) + '/notices/' + id(noticeId) + '/analysis-jobs', { signal }).then(r => r.data),
    /** 8.5 분석 작업 상태 */
    job: (companyId: string, jobId: string, signal?: AbortSignal) =>
      request<AnalysisJob>('GET', company(companyId) + '/analysis-jobs/' + id(jobId), { signal }).then(r => r.data),
    detail: (companyId: string, noticeId: string, signal?: AbortSignal) =>
      request<NoticeAnalysisDetail>('GET', '/companies/' + id(companyId) + '/notices/' + id(noticeId) + '/analysis', { signal }).then(r => r.data),
    summaries: (companyId: string, noticeIds: readonly string[], signal?: AbortSignal) => {
      if (noticeIds.length > 100) throw new RangeError('분석 요약은 한 번에 100개까지 조회할 수 있습니다.')
      if (!noticeIds.length) return Promise.resolve<NoticeAnalysisSummary[]>([])
      return request<NoticeAnalysisSummary[]>('POST', '/companies/' + id(companyId) + '/notice-analysis-summaries/batch', {
        body: { noticeIds: [...noticeIds] }, signal,
      }).then(r => r.data)
    },
  }
}
export const noticeAnalysisApi = createNoticeAnalysisApi()
