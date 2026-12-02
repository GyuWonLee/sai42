import type { Notice, ServerRecommendation } from '../data/notices'
import { fitScore } from './fitScore'
import { recommendationGroup, recommendationRecords } from './recommendations'
import { taskFitOf } from './taskFit'

const ELIGIBILITY: Record<Notice['status'], string> = { active: 'SATISFIED', conditional: 'ACTION_REQUIRED', check: 'COMPANY_INFO_REQUIRED', no: 'PARTICIPATION_RESTRICTED' }

/**
 * 예시 공고에 추천 카드 사실 값(8.1과 같은 모양: 그룹 · 총점 · 충족 수 · 유사 실적 수)을 붙인다.
 * 카드 부품은 이 값(notice.server)만 읽어서, 서버 카드와 예시 카드를 같은 한 갈래로 그린다.
 * hasEvidence: 회사 실적을 근거로 볼 수 있는 계정인지(아니면 유사 실적 수를 세지 않는다)
 */
export function recommendationFactsOf(n: Notice, hasEvidence = true): ServerRecommendation {
  if (n.server) return n.server
  const group = recommendationGroup(n)
  const quals = n.quals.filter(q => q.state !== '해당 없음')
  return {
    group, score: fitScore(n).total, eligibilityStatus: ELIGIBILITY[n.status], taskFit: taskFitOf(n).fit,
    // 조건이 없는데 '조건 없음'이 확인되지 않았으면 모르는 것(확인 전)
    eligibility: quals.length || n.conditionsVerifiedNone ? { satisfied: quals.filter(q => q.state === '충족').length, total: quals.length } : null,
    relatedProjects: recommendationRecords(n, hasEvidence).length,
  }
}

export const withRecommendationFacts = (n: Notice, hasEvidence = true): Notice => n.server ? n : { ...n, server: recommendationFactsOf(n, hasEvidence) }
