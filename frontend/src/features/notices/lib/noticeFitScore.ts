import type { RecommendationScore } from '../api/noticeAnalysisApi'

/** Preserve the 8.1 server score; do not infer a maximum, percentage or ranking from total. */
export type NoticeFitScoreValue = RecommendationScore

const wholePoints = new Intl.NumberFormat('ko-KR', { maximumFractionDigits: 0 })
export const formatFitScore = (score: number) => wholePoints.format(score)

export function excludedScoreText(score?: NoticeFitScoreValue | null) {
  if (!score?.notEvaluableItemCount || score.notEvaluableItemCount < 0) return null
  const points = score.notEvaluablePoints
  return `평가 불가 ${score.notEvaluableItemCount}개 항목${typeof points === 'number' && Number.isFinite(points) && points >= 0 ? `(${points.toLocaleString('ko-KR', { maximumFractionDigits: 2 })}점)` : ''} 제외`
}

export function validNoticeFitScore(score: NoticeFitScoreValue | null | undefined): score is NoticeFitScoreValue {
  return !!score && [score.official, score.bonus, score.total].every(value => Number.isFinite(value) && value >= 0)
}
