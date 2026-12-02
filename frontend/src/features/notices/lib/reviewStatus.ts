import type { Qual, Status, TaskMatch } from '../data/notices'

/** 자격이 하나라도 미확인이면 실적 보유 여부와 관계없이 검토를 계속한다. */
/** verifiedNone: 조건 0건이 정상으로 확인됨(서버 값). 아니면 조건 0건은 원문 확인이 필요한 상태로 본다 */
export function reviewStatus(quals: Qual[], main?: TaskMatch, verifiedNone = false): Status {
  if (quals.some(q => q.state === '미충족')) return 'no'
  if ((!quals.length && !verifiedNone) || quals.some(q => q.state === '정보 부족' || q.state === '확인 필요')) return 'check'
  return main?.result === '대응 확인' && main.strength === '공공 기록' ? 'active' : 'conditional'
}
