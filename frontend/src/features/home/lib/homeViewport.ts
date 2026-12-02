import { createContext, useContext, useSyncExternalStore } from 'react'

export const WorkspaceContentWidth = createContext<number | undefined>(undefined)

/**
 * 홈 카드 수를 실제 본문 폭 · 높이로 정한다.
 * 11-06: 좁은 PC 창에서 홈 전체를 zoom으로 줄이던 방식을 없앰(맞춤 공고만 메뉴까지 작아져 다른 탭과 크기가 달랐음). 다른 탭처럼 폭에 맞춰 배치만 바꾼다
 */
export function homeViewport(width: number, height: number, windowWidth = width) {
  // 11-09: 휴대폰(본문 560 이하)만 한 장씩. 반쪽 창(561~760)은 추천 세 장 가로 · 전체 맞춤 공고 두 장 · 관심 분야 세 개(사용자 요청)
  const phone = width <= 560
  const half = !phone && width <= 760
  // 11-10 전체 맞춤 공고는 pull 받은 모양으로 되돌림(사용자): 카드 수도 그때 기준(넓은 화면 4 · 높은 화면 6 · 낮은 화면 2, 두 열).
  // 반쪽 창은 11-09 요청대로 두 장(위아래), 휴대폰은 그때처럼 1 · 2장
  const collection = phone ? height >= 780 ? 2 : 1 : half ? 2 : height < 600 ? 2 : width >= 1100 && height >= 850 ? 6 : 4
  const collectionColumns = phone || half ? 1 : collection >= 4 ? 2 : 1
  const stage = height - (phone ? 266 : half ? 156 : 212)
  return {
    width, height, windowWidth,
    featured: phone ? 1 : 3,
    collection,
    collectionColumns,
    // 관심 분야 열 수(휴대폰 1열 · 그 밖 2열)
    interests: phone ? 1 : 2,
    // 관심 분야 한 화면 카드 수(11-10 마감 순 목록, 재기 전 첫 그림용 어림값): 카드 약 107px(휴대폰 130) + 줄 사이 12, 관심 분야 수정 줄 44
    interestList: (phone ? 1 : 2) * Math.max(1, Math.floor((stage - 44 + 12) / ((phone ? 130 : 107) + 12))),
  }
}

function subscribe(onChange: () => void) {
  window.addEventListener('resize', onChange, { passive: true })
  return () => window.removeEventListener('resize', onChange)
}
const snapshot = () => `${window.innerWidth}:${window.innerHeight}`
const serverSnapshot = () => '1100:800'

export function useHomeViewport() {
  const contentWidth = useContext(WorkspaceContentWidth)
  const value = useSyncExternalStore(subscribe, snapshot, serverSnapshot)
  const [width, height] = value.split(':').map(Number)
  return homeViewport(contentWidth ?? width, height, width)
}
