import { Dropdown } from '../../../shared/ui/Dropdown'
import ApiProblem from '../../../shared/ui/ApiProblem'
import type { NoticeApiDetail } from '../api/noticeApi'
import type { useNoticeAnalysis } from '../hooks/useNoticeAnalysis'
import { analysisReview } from '../lib/noticeReviewPresentation'
import { noticeAnalysisState } from '../lib/noticeAnalysisState'
import NoticeAnalysisReview from './NoticeAnalysisReview'

export default function NoticeAnalysisStatus({ notice, model }: { notice: NoticeApiDetail; model: ReturnType<typeof useNoticeAnalysis> }) {
  if (!model.available) return null
  const state = model.analysis ? noticeAnalysisState(model.analysis) : null
  const review = model.analysis && analysisReview(model.analysis)
  return <section className="notice-analysis-status" aria-label="우리 회사 분석" aria-busy={model.loading}>
    {notice.applicationUnits.length > 1 && <div className="notice-analysis-unit"><span>신청 단위</span>
      <Dropdown label="신청 단위" placeholder="결과를 확인할 신청 단위 선택" value={model.selected} options={notice.applicationUnits.map(unit => ({ value: unit.applicationUnitId, label: `${unit.title || (unit.sourceUnitKey ? '분류 ' + unit.sourceUnitKey : '신청 단위')}${unit.cancelled ? ' · 취소' : ''}` }))} onChange={model.setSelected} />
    </div>}
    {model.loading && <p className="notice-review-empty" role="status">검토 결과를 불러오는 중…</p>}
    {review && model.analysis ? <NoticeAnalysisReview key={model.analysis.analysisId} analysis={model.analysis} stale={model.stale} originalUrl={notice.originalUrl} /> : state && <div className="notice-review-empty" role="status"><h3>{state.label}</h3><p>{state.kind === 'before' ? '아직 이 공고를 분석하지 않았습니다.' : state.kind === 'processing' ? (model.analysis?.jobStatus === 'QUEUED' ? '분석 요청이 대기 중입니다. 아직 분석을 시작하지 않았습니다.' : '공고를 분석하고 있습니다.') : state.kind === 'failed' ? '분석을 완료하지 못했습니다. 다시 요청해 주세요.' : '분석 결과를 확인해 주세요.'}</p></div>}
    <ApiProblem fallbackMessage="분석 결과를 불러오지 못했습니다. 다시 시도해 주세요." error={model.error} retry={model.retry} />
  </section>
}
