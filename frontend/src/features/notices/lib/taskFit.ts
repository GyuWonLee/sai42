import type { Notice, TaskMatch } from '../data/notices'

/*
 * 과업 적합성(API 4.5 · 8.6, 기능명세 6.3): 공고의 핵심 과업마다 우리 근거가 얼마나 닿는지를 등급 하나로.
 * 1) 비교 가능 비율 = 비교 가능 과업 수 ÷ 전체 과업 수(개수로 센다). 0.5 미만이면 '확인 불가'
 * 2) 비교 가능 과업만으로 가중 평균: 직접 1.0 · 일부 0.6 · 간접 0.3 · 근거 없음 0(배점이 없어 같은 비중)
 * 3) 0.7 이상 높음 · 0.4 이상 보통 · 그 밑은 낮음. 경계값은 설정값이라 공고 검수로 바뀔 수 있다
 * 점수를 못 내면(확인 불가 · 공고 과업 0건) score는 null이다. 화면은 점수 숫자를 보여 주지 않고, null을 0점으로 바꾸지 않는다(BE3 FE-05)
 */
export type TaskFit = 'HIGH' | 'MEDIUM' | 'LOW' | 'UNDETERMINED'
export type MatchLevel = 'DIRECT' | 'PARTIAL' | 'INDIRECT' | 'NO_EVIDENCE' | 'NOT_COMPARABLE'

export const TASK_FIT_SETTINGS = { minComparableRatio: 0.5, high: 0.7, medium: 0.4 }
const WEIGHT: Record<Exclude<MatchLevel, 'NOT_COMPARABLE'>, number> = { DIRECT: 1, PARTIAL: 0.6, INDIRECT: 0.3, NO_EVIDENCE: 0 }
export const TASK_FIT_LABEL: Record<TaskFit, string> = { HIGH: '높음', MEDIUM: '보통', LOW: '낮음', UNDETERMINED: '확인 불가' }

/** 화면의 과업 맞대기 결과 → API 매칭 수준. 회사 소개 자료뿐인 근거는 간접, 판단할 자료가 없으면 비교 불가(0점이 아니라 분모에서 뺀다) */
export function matchLevel(t: TaskMatch): MatchLevel {
  if (t.result === '판단 불가') return 'NOT_COMPARABLE'
  if (t.result === '불일치') return 'NO_EVIDENCE'
  if (t.strength === '회사 소개') return 'INDIRECT'
  return t.result === '대응 확인' ? 'DIRECT' : 'PARTIAL'
}

export function taskFitOf(n: Pick<Notice, 'tasks'>) {
  const levels = n.tasks.map(matchLevel)
  const comparable = levels.filter((l): l is Exclude<MatchLevel, 'NOT_COMPARABLE'> => l !== 'NOT_COMPARABLE')
  const total = levels.length
  const ratio = total ? comparable.length / total : 0
  if (!comparable.length || ratio < TASK_FIT_SETTINGS.minComparableRatio) return { fit: 'UNDETERMINED' as TaskFit, comparable: comparable.length, total, ratio, score: null }
  const score = comparable.reduce((sum, l) => sum + WEIGHT[l], 0) / comparable.length
  const fit: TaskFit = score >= TASK_FIT_SETTINGS.high ? 'HIGH' : score >= TASK_FIT_SETTINGS.medium ? 'MEDIUM' : 'LOW'
  return { fit, comparable: comparable.length, total, ratio, score }
}
