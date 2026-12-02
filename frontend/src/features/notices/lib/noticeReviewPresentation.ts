import type { AnalysisEligibilityCondition, NoticeAnalysisDetail, TaskFitCoverage } from '../api/noticeAnalysisApi'

const GROUPS: Record<string, string> = {
  // 네 그룹 이름은 홈 · 목록과 같은 이름으로(11-10 사용자 결정, lib/recommendations GROUP_LABEL)
  PRIORITY_REVIEW: '우선 검토', FIT_REVIEW: '과업 검토 필요', CHECK_BEFORE_REVIEW: '자격 확인 필요',
  ENRICHMENT_REQUIRED: '정보 보완 필요', EXCLUDED_ELIGIBILITY: '참여 자격 제한', EXCLUDED_TASK_FIT: '과업 연관성 낮음',
}
const ELIGIBILITY: Record<string, string> = {
  SATISFIED: '충족', ACTION_REQUIRED: '조치 필요', PARTICIPATION_RESTRICTED: '참여 제한',
  COMPANY_INFO_REQUIRED: '회사 정보 확인 필요', SOURCE_REVIEW_REQUIRED: '원문 확인 필요',
}
const TASK_FIT: Record<string, string> = { HIGH: '높음', MEDIUM: '보통', LOW: '낮음', UNDETERMINED: '판단 보류' }
// 11-11: 평가 기준과 같은 '근거' 말로 통일. 11-12: NO_EVIDENCE는 '관련 실적 없음'(비교했는데 없음), 비교 못 한 과업은 '비교 불가'(사용자)
const RELEVANCE: Record<string, string> = { DIRECT: '근거 있음', PARTIAL: '일부 근거', INDIRECT: '간접 근거', NO_EVIDENCE: '관련 실적 없음' }
const label = (labels: Record<string, string>, value: string | null | undefined, fallback: string) => value && Object.hasOwn(labels, value) ? labels[value] : fallback
export const eligibilityLabel = (value?: string | null) => label(ELIGIBILITY, value, '확인 필요')
export const relevanceLabel = (value?: string | null) => label(RELEVANCE, value, '연관성 확인 필요')
/** 과업 하나의 결과 이름. comparable=false(11-12 BE3)면 relevance와 상관없이 '비교 불가' */
export const isNonComparable = (task: { comparable?: boolean }) => task.comparable === false
export const taskResultLabel = (task: { comparable?: boolean; relevance?: string | null }) => isNonComparable(task) ? '비교 불가' : relevanceLabel(task.relevance)
/** Comparable includes NO_EVIDENCE. Never present it as the number with evidence. */
export function taskCoverageText(coverage: TaskFitCoverage | null | undefined, displayed?: number) {
  if (coverage?.totalTaskCount == null) return null
  const total = coverage.totalTaskCount
  const parts = [coverage.evidencedTaskCount != null ? `핵심 과업 ${total}개 중 ${coverage.evidencedTaskCount}개 실적 근거 있음`
    : coverage.comparableTaskCount != null ? `핵심 과업 ${total}개 중 ${coverage.comparableTaskCount}개 비교 가능` : `핵심 과업 ${total}개`]
  if (coverage.nonComparableTaskCount != null && coverage.nonComparableTaskCount > 0) parts.push(`${coverage.nonComparableTaskCount}개 비교 불가`)
  if (displayed != null && displayed < total) parts.push(`표에 표시 ${displayed}개`)
  return parts.join(' · ')
}

export function analysisReview(analysis: NoticeAnalysisDetail) {
  if (!analysis.analysisId || !['CURRENT', 'REVIEW_REQUIRED'].includes(analysis.currentValidity) || !analysis.recommendation) return null
  const r = analysis.recommendation
  return {
    group: label(GROUPS, r.group, '검토 결과'), eligibility: eligibilityLabel(r.eligibilityStatus),
    taskFit: label(TASK_FIT, r.taskFit, '판단 보류'),
    // Only publish server-authorized phrases. Null/private reasons stay absent. recommendation.reason이 대표 이유
    reason: r.reason?.trim() || (analysis.reasons?.find(reason => reason.text?.trim())?.text ?? null),
    noCoreTasks: r.taskFit === 'UNDETERMINED' && r.taskFitCoverage?.totalTaskCount === 0,
    // 11-12 BE3: 참가 제한 분석은 과업 비교를 하지 않는다(tasks 빈 배열, taskFit UNDETERMINED)
    restricted: r.eligibilityStatus === 'PARTICIPATION_RESTRICTED',
    // 'm개 실적 근거 있음'의 m: 서버 evidencedTaskCount만(11-13: 없을 때 comparableTaskCount로 대신하면 '관련 실적 없음'까지 근거로 세졌다). 없으면 줄을 숨긴다
    comparable: r.taskFitCoverage?.evidencedTaskCount ?? null,
    nonComparable: r.taskFitCoverage?.nonComparableTaskCount ?? null,
    total: r.taskFitCoverage?.totalTaskCount ?? null,
  }
}
export const isJudgedCondition = (condition: AnalysisEligibilityCondition) => !condition.referenceOnly && !condition.notApplicable

export function groupEligibility(conditions: readonly AnalysisEligibilityCondition[]) {
  const judged = conditions.filter(isJudgedCondition)
  return {
    attention: judged.filter(c => c.status !== 'SATISFIED'),
    satisfied: judged.filter(c => c.status === 'SATISFIED'),
    notApplicable: conditions.filter(c => !c.referenceOnly && c.notApplicable),
    references: conditions.filter(c => c.referenceOnly),
  }
}
export function eligibilityHeadline(analysis: NoticeAnalysisDetail) {
  const verdict = analysis.recommendation?.eligibilityStatus
  const { attention, satisfied, references } = groupEligibility(analysis.eligibilityConditions ?? [])
  const total = attention.length + satisfied.length
  const counted = total ? `판정 조건 ${total}개 중 ${satisfied.length}개 충족` : '판정 조건 0개'
  const count = references.length ? `${counted} · 원문 참고 ${references.length}건` : total ? counted : null
  const status = verdict === 'SATISFIED' ? 'ready' : verdict === 'PARTICIPATION_RESTRICTED' ? 'blocked' : 'pending'
  return { text: eligibilityLabel(verdict), status, count }
}
/** Objects have domain-specific shapes; don't expose JSON or guess their meaning. */
export function analysisValue(value: unknown): string | null {
  return typeof value === 'string' && value.trim() ? value : typeof value === 'number' ? String(value) : null
}
