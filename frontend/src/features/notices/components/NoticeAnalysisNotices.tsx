import type { NoticeAnalysisDetail } from '../api/noticeAnalysisApi'

const FIELD_LABELS: Record<string, string> = {
  title: '공고명',
  'amount/ESTIMATED_PRICE': '추정가격',
  'amount/ALLOCATED_BUDGET': '배정예산',
  'amount/VAT': '부가가치세',
  'schedule/BID_BEGIN': '입찰 시작 일시',
  'schedule/BID_CLOSE': '입찰 마감 일시',
  'schedule/OPENING': '개찰 일시',
  'organization/NOTICE_AGENCY': '공고 기관',
  'organization/DEMAND_AGENCY': '수요 기관',
  documents: '첨부 문서',
}

export default function NoticeAnalysisNotices({ analysis, showNoTasks = true }: { analysis: NoticeAnalysisDetail; showNoTasks?: boolean }) {
  const pending = analysis.pendingNoticeCorrection
  const changed = [...new Set(pending?.changedFields.map(field => Object.hasOwn(FIELD_LABELS, field) ? FIELD_LABELS[field] : '기타 항목') ?? [])]
  const noTasks = !!analysis.analysisId && (analysis.currentValidity === 'CURRENT' || analysis.currentValidity === 'REVIEW_REQUIRED')
    && analysis.recommendation?.taskFit === 'UNDETERMINED' && analysis.recommendation.taskFitCoverage?.totalTaskCount === 0
  const inputLimit = analysis.analysisId && ['CURRENT', 'REVIEW_REQUIRED'].includes(analysis.currentValidity)
    ? analysis.recommendation?.taskFitCoverage?.inputLimit : null
  return <>
    {pending && <div className="notice-analysis-correction" role="status">
      <strong>정정 공고 확인 중{pending.order && ` · ${pending.order}차`}</strong>
      <p>현재 검토 결과는 정정 전 공고 기준입니다. 확정되면 자동으로 다시 검토합니다.</p>
      {changed.length > 0 && <p>변경 항목: {changed.join(' · ')}</p>}
    </div>}
    {showNoTasks && noTasks && <p className="notice-analysis-empty">핵심 과업이 없는 공고라 과업 적합도를 판단하지 않았습니다.</p>}
    {inputLimit?.message && <p className="notice-review-caution">{inputLimit.message}</p>}
  </>
}
