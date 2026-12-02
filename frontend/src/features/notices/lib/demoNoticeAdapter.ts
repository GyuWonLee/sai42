import type { Notice, QualState, TaskMatch, EvalItem } from '../data/notices'
import type { NoticeApiDetail } from '../api/noticeApi'
import type { NoticeAnalysisDetail } from '../api/noticeAnalysisApi'
import type { NoticeFitScoreValue } from './noticeFitScore'
import { recommendationGroup } from './recommendations'
import { taskFitOf } from './taskFit'
import { fitScore } from './fitScore'

/*
 * 시연 데이터(dev:demo)를 서버 응답 모양으로 바꾼다(11-11).
 * 화면은 서버 공고 화면 하나만 쓰고, 시연은 데이터만 이 변환으로 넣는다. 서버 응답에 자리가 없는 값은 옮기지 않는다.
 */
const at = (date: string, time = '18:00') => `${date}T${time}:00+09:00`

export function demoNoticeDetail(n: Notice): NoticeApiDetail {
  const versionId = `${n.id}-v${n.order || '0'}`
  return {
    noticeId: n.id,
    bidNoticeNumber: n.bidNoticeNumber,
    currentVersionId: versionId,
    currentOrder: n.order,
    title: n.title,
    organization: n.agency,
    status: n.cancelled ? 'CANCELLED' : n.noticeStatus,
    amount: { value: n.budget, currency: 'KRW' },
    representativeDeadline: n.deadline ? { type: n.stage === '사전규격' ? 'PRE_SPEC_OPINION' : 'BID_CLOSE', at: at(n.deadline), provisional: false } : null,
    corrected: !!n.corrections?.length,
    oneLineSummary: n.summary ? { summaryId: `${n.id}-summary`, noticeVersionId: versionId, text: n.summary } : null,
    serviceScope: null,
    basicSummary: { majorTasks: n.outline.scope, contractMethod: n.contract || null, submissionMethod: null },
    schedules: [
      ...n.history.map((h, i) => ({ itemId: `${n.id}-h${i}`, type: 'OTHER', role: 'NON_CANDIDATE', sourceField: '', startsAt: at(h.date, '09:00'), endsAt: null, required: null, raw: h.text.split(' · ')[0], interpretationStatus: 'SUCCEEDED' })),
      ...(n.deadline ? [{ itemId: `${n.id}-deadline`, type: n.stage === '사전규격' ? 'PRE_SPEC_OPINION' : 'BID_SUBMISSION', role: 'DEADLINE_CANDIDATE', sourceField: n.stage === '사전규격' ? '' : 'bidClseDt', startsAt: null, endsAt: at(n.deadline), required: true, raw: null, interpretationStatus: 'SUCCEEDED' }] : []),
    ],
    restrictions: [],
    jointContract: n.joint ? { methodName: n.joint } : {},
    // 11-12: 시연 공고번호는 지어낸 번호라 실제 나라장터의 다른 공고와 겹칠 수 있다. 시연에서는 원문 주소를 나라장터 첫 화면으로 둔다
    // 시연 공고에는 실제 원문 주소가 없다. 비워 두면 공고번호 · 차수로 만든 주소로 간다(11-13: 첫 화면 주소면 '이 공고 열기'가 첫 화면을 열었다)
    originalUrl: null,
    applicationUnits: [{ applicationUnitId: `${n.id}-u1`, currentVersionId: versionId, currentOrder: n.order, sourceUnitKey: null, title: null, cancelled: !!n.cancelled }],
    updatedAt: null,
  }
}

const QUAL_STATUS: Record<QualState, string | null> = { 충족: 'SATISFIED', 미충족: 'PARTICIPATION_RESTRICTED', '정보 부족': 'COMPANY_INFO_REQUIRED', '확인 필요': 'SOURCE_REVIEW_REQUIRED', '해당 없음': null }
const RELEVANCE: Record<TaskMatch['result'], string | null> = { '대응 확인': 'DIRECT', '일부 대응': 'PARTIAL', 불일치: 'NO_EVIDENCE', '판단 불가': null }
function evalStatus(e: EvalItem) {
  if (e.links.some(l => l.strength !== '회사 소개')) return 'READY'
  if (e.links.length) return 'PREPARATION_REQUIRED'
  return e.empty && (e.empty.includes('해당 없음') || e.empty.includes('제안서 내용으로')) ? 'NOT_APPLICABLE' : 'COMPANY_INFO_REQUIRED'
}

/** 시연 판정 결과 → 분석 8.2 응답. 분석 결과가 없으면(분석 전) 결과 없는 응답 */
export function demoNoticeAnalysis(n: Notice, reason: string | null, publicOnly: boolean, hasResult: boolean): NoticeAnalysisDetail {
  const versionId = `${n.id}-v${n.order || '0'}`
  if (!hasResult) return { noticeId: n.id, jobStatus: 'NOT_REQUESTED', currentValidity: 'NO_RESULT', analysisId: null, noticeVersionId: versionId }
  const quals = n.quals.filter(q => q.state !== '해당 없음')
  const fit = taskFitOf(n)
  const eligibility = quals.some(q => q.state === '미충족') ? 'PARTICIPATION_RESTRICTED' : quals.some(q => q.state === '정보 부족') ? 'COMPANY_INFO_REQUIRED'
    : quals.some(q => q.state === '확인 필요') || !quals.length ? 'SOURCE_REVIEW_REQUIRED' : 'SATISFIED'
  return {
    noticeId: n.id, jobStatus: 'SUCCEEDED', currentValidity: 'CURRENT', analysisId: `demo-${n.id}`, noticeVersionId: versionId,
    dataBasis: publicOnly ? 'PUBLIC_ONLY' : 'COMPANY_SHARED',
    reasons: reason ? [{ code: 'DEMO', text: reason, ref: null }] : [],
    eligibilityGroups: [],
    eligibilityConditions: quals.map((q, i) => ({
      conditionId: `${n.id}-q${i}`, parentRuleId: null, referenceOnly: false, category: 'OTHER', requirement: q.name, requiredValue: q.clause, companyValue: q.evidence,
      notApplicable: false, status: QUAL_STATUS[q.state], referenceDate: n.deadline, referenceDateType: 'BID_CLOSE', reason: q.source || null,
      noticeEvidence: null, companyEvidence: [], suggestedAction: null,
    })),
    // 8.2 응답 모양: 과업 · 평가 항목 이름은 title, 판정 설명은 reason. 시연 데이터에는 근거 출처(companyEvidence)가 없다
    taskMatches: n.tasks.map((t, i) => ({ requirementId: `${n.id}-t${i}`, title: t.task, relevance: RELEVANCE[t.result], comparable: t.result !== '판단 불가', nonComparableReason: t.result === '판단 불가' ? 'COMPANY_INFORMATION_INSUFFICIENT' : null, reason: t.evidence.split(' / ').join('\n'), companyEvidence: [] })),
    evaluationItems: n.evals.map((e, i) => ({
      evaluationCriterionId: `${n.id}-e${i}`, title: e.item, points: e.points, unit: 'POINT', parentCriterionId: null, leaf: true,
      preparationStatus: evalStatus(e), reason: e.links.length ? e.links.map(l => l.title).join('\n') : e.empty ?? e.meaning, companyEvidence: [],
    })),
    submissionItems: [],
    recommendation: {
      reason, score: demoNoticeScore(n),
      // 시연 '추천 제외'는 API 그룹 코드로 나눠 보낸다(11-12): 자격 미충족이면 EXCLUDED_ELIGIBILITY, 아니면 EXCLUDED_TASK_FIT
      group: recommendationGroup(n) === 'EXCLUDED' ? (eligibility === 'PARTICIPATION_RESTRICTED' ? 'EXCLUDED_ELIGIBILITY' : 'EXCLUDED_TASK_FIT') : recommendationGroup(n), eligibilityStatus: eligibility, taskFit: fit.fit,
      // 서버와 같은 칸(11-13): 근거 있는 과업(일치 · 부분 · 간접)과 비교 불가 과업을 따로 보낸다. '관련 실적 없음'은 근거 수에 넣지 않는다
      taskFitCoverage: { comparableTaskCount: fit.comparable, totalTaskCount: fit.total, ratio: fit.ratio ?? null,
        evidencedTaskCount: n.tasks.filter(t => t.result !== '판단 불가' && t.result !== '불일치').length, nonComparableTaskCount: n.tasks.filter(t => t.result === '판단 불가').length },
    },
  }
}

export function demoNoticeScore(n: Notice): NoticeFitScoreValue {
  const official = fitScore(n).total
  return { official, bonus: 0, total: official }
}
