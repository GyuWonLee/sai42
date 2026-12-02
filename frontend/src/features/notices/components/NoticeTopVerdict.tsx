import { Button } from '../../../shared/ui/Button'
import { GROUP_LABEL } from '../lib/recommendations'
import { AnalysisDots, type Analysis } from '../model/noticeAnalysis'

/** 그룹 코드 → 화면 이름. 11-12: 추천 제외는 까닭이 드러나게(참여 자격 제한 · 과업 연관성 낮음), 모르는 코드는 null */
export const verdictLabel = (group: string) => Object.hasOwn(GROUP_LABEL, group) ? GROUP_LABEL[group as keyof typeof GROUP_LABEL]
  : group === 'EXCLUDED_ELIGIBILITY' ? '참여 자격 제한' : group === 'EXCLUDED_TASK_FIT' ? '과업 연관성 낮음' : group.startsWith('EXCLUDED') ? GROUP_LABEL.EXCLUDED : null

/**
 * 공고 상세 맨 위 공고명 옆(11-11): 판정이 가장 중요한 정보라 어느 탭에서도 보이게.
 * - 결과가 있으면 그룹 이름(그룹 색 굵은 글자, 배지 없음). 누르면 참가 조건 탭
 * - 분석 중이면 '분석 중', 분석 전이고 요청할 수 있으면 [분석하기]
 * - 그 밖(실패 · 무효 · 승인 대기)은 비우고 참가 조건 탭 안내에 맡긴다
 * 시연 · 서버 공고 모두 같은 부품
 */
export default function NoticeTopVerdict({ group, state, onOpen }: { group: string | null; state: Analysis | null; onOpen: () => void }) {
  if (group) {
    const label = verdictLabel(group)
    if (label) return <button type="button" className="notice-top-verdict" data-group={group} onClick={onOpen} aria-label={`판정 ${label} · 판정 상세 보기`}>{label}</button>
  }
  if (!state) return null
  if (state.kind === 'running' || state.kind === 'preparing' || state.kind === 'reviewing')
    return <span className="notice-top-verdict is-busy" role="status"><AnalysisDots step={state.step} />{state.job === 'QUEUED' ? '분석 대기 중' : '분석 중'}</span>
  if (state.kind === 'none' && state.canRequest)
    return <Button variant="line" size="sm" className="notice-top-analyze" onClick={state.request}>분석하기</Button>
  return null
}

/** 맨 위에 [분석하기]가 있으면 참가 조건 탭의 같은 안내는 빼서 겹치지 않게 */
export const analyzeInTop = (state: Analysis | null) => !!state && state.kind === 'none' && state.canRequest
