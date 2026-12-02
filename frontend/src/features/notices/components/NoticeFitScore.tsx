import { excludedScoreText, formatFitScore, validNoticeFitScore, type NoticeFitScoreValue } from '../lib/noticeFitScore'

export default function NoticeFitScore({ score, example = false, showLabel = true }: { score?: NoticeFitScoreValue | null; example?: boolean; showLabel?: boolean }) {
  if (!validNoticeFitScore(score)) return null
  const format = (value: number) => value.toLocaleString('ko-KR', { maximumFractionDigits: 2 })
  const total = formatFitScore(score.total)
  return <div className="notice-fit-score" aria-label={`평가 점수 ${total}점, 공식 항목 ${score.official}점, 가산점 ${score.bonus}점${example ? ' · 예시 점수' : ''}`}>
    {showLabel && <span className="notice-fit-score-label">평가 점수{example && <small>예시</small>}</span>}
    <div className="notice-fit-score-value"><strong>{total}</strong><span>점</span></div>
    <div className="notice-fit-score-composition" aria-hidden="true" data-empty={score.official + score.bonus === 0 || undefined}>
      {score.official > 0 && <span data-score-part="official" style={{ flexGrow: score.official }} />}
      {score.bonus > 0 && <span data-score-part="bonus" style={{ flexGrow: score.bonus }} />}
    </div>
    <dl className="notice-fit-score-breakdown"><div data-score-part="official"><dt>공식</dt><dd>{format(score.official)}</dd></div><div data-score-part="bonus"><dt>가산</dt><dd>{format(score.bonus)}</dd></div></dl>
    {excludedScoreText(score) && <p className="notice-fit-score-excluded">{excludedScoreText(score)}</p>}
  </div>
}
