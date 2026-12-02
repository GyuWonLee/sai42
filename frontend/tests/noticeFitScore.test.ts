import assert from 'node:assert/strict'
import test from 'node:test'
import { createElement } from 'react'
import { renderToStaticMarkup } from 'react-dom/server'
import NoticeFitScore from '../src/features/notices/components/NoticeFitScore'
import NoticeAnalysisReview, { NoticeReviewSummary } from '../src/features/notices/components/NoticeAnalysisReview'
import { createReviewPreview, createReviewScorePreview } from '../src/features/notices/data/noticeReviewPreview'
import { NoticeVerdictAnswer, type NoticeVerdict } from '../src/features/notices/components/RecommendationMap'

test('공고 상세 적합도는 8.2 총점을 쓰고 소수가 남은 이전 응답도 한 번만 반올림한다', () => {
  const verdict: NoticeVerdict = { group: 'FIT_REVIEW', score: null, representativeReason: null, needsCompanyInput: false, needsSourceReview: false, dataBasis: 'COMPANY_SHARED' }
  const render = (total: number) => renderToStaticMarkup(createElement(NoticeVerdictAnswer, {
    verdict: { ...verdict, score: { official: 60.05, bonus: 3.5, total } },
  }))
  for (const [total, shown] of [[64, 64], [60.05, 60], [60.49, 60], [60.5, 61], [0, 0], [107, 107]]) {
    assert.match(render(total), new RegExp(`적합도 ${shown}점`))
  }
  assert.doesNotMatch(renderToStaticMarkup(createElement(NoticeVerdictAnswer, { verdict })), /적합도/)
})

test('점수가 없는 응답은 0점이나 계산된 점수를 표시하지 않는다', () => {
  assert.equal(renderToStaticMarkup(createElement(NoticeFitScore, { score: null })), '')
  const review = renderToStaticMarkup(createElement(NoticeAnalysisReview, { analysis: createReviewPreview('review-priority', 'n', 'v') }))
  assert.ok(!review.includes('평가 점수'))
})

test('서버의 합계·공식 항목·가산점을 보존하고 만점이나 백분율을 만들지 않는다', () => {
  const zero = renderToStaticMarkup(createElement(NoticeFitScore, { score: { official: 0, bonus: 0, total: 0 } }))
  assert.ok(zero.includes('평가 점수 0점'))
  const score = renderToStaticMarkup(createElement(NoticeFitScore, { score: { official: 82.5, bonus: 3, total: 85.5 } }))
  assert.ok(score.includes('평가 점수 86점, 공식 항목 82.5점, 가산점 3점'))
  assert.doesNotMatch(score, /만점|100점|%/)
  const over100 = renderToStaticMarkup(createElement(NoticeFitScore, { score: { official: 100, bonus: 5, total: 105 } }))
  assert.ok(over100.includes('평가 점수 105점'))
  for (const score of [{ official: -1, bonus: 0, total: 0 }, { official: 1, bonus: 0, total: Number.NaN }]) {
    assert.equal(renderToStaticMarkup(createElement(NoticeFitScore, { score })), '')
  }
})

test('예시 점수는 API 응답과 분리하고 자격 판정을 덮어쓰지 않는다', () => {
  const analysis = createReviewPreview('review-info', 'n', 'v')
  const html = renderToStaticMarkup(createElement(NoticeReviewSummary, { analysis, score: { official: 92, bonus: 3, total: 95 }, exampleScore: true, onReview() {} }))
  assert.ok(html.includes('평가 점수 95점'))
  assert.ok(html.includes('예시 점수'))
  assert.ok(html.includes('회사 정보 확인 필요'))
  for (const scenario of ['review-public', 'review-before', 'review-no-tasks']) assert.equal(createReviewScorePreview(scenario), null)
})

test('공고 요약은 점수와 두 판정을 함께 표시하며 분석 전에는 점수를 숨긴다', () => {
  const props = { score: { official: 82.5, bonus: 3, total: 85.5 }, exampleScore: true, onReview() {} }
  const summary = renderToStaticMarkup(createElement(NoticeReviewSummary, { ...props, analysis: createReviewPreview('review-info', 'n', 'v') }))
  assert.match(summary, /평가 점수 86점, 공식 항목 82\.5점, 가산점 3점 · 예시 점수/)
  assert.match(summary, /참여 자격/)
  assert.match(summary, /회사 정보 확인 필요/)
  assert.match(summary, /과업 적합도/)
  assert.match(summary, /검토 근거/)
  const before = renderToStaticMarkup(createElement(NoticeReviewSummary, { ...props, analysis: createReviewPreview('review-before', 'n', 'v') }))
  assert.match(before, /분석 전/)
  assert.doesNotMatch(before, /평가 점수|86점|충족|높음/)
})
