import type { EvalItem } from '../data/notices'

/**
 * 평가 항목의 근거를 채우는 곳. 실적만 자료함에 증빙을 올리게 하고(자동으로 읽는 종류), 나머지는 회사 정보에 직접 넣게 한다.
 * 11-05 BE1: 자동으로 읽는 자료는 실적 증빙 · 인증서뿐이라, 신용평가 확인서 · 인력 자료 · 기술 자료를 올리라고 하면 올려도 아무것도 채워지지 않는다
 */
export function evaluationDocumentAction(noticeId: string, item: EvalItem) {
  if (item.item === '기업 신용도') return { to: '/company?tab=finance', label: '재무 탭에서 신용등급 입력' }
  if (/인력/.test(item.item)) return { to: '/company?tab=staff', label: '인력 정보 입력' }
  // 기술 평가의 근거는 등록 특허(공고 상세가 특허를 근거로 연결한다)
  if (/기술/.test(item.item)) return { to: '/company?tab=patents', label: '특허 탭에서 확인' }
  return { to: `/documents?notice=${encodeURIComponent(noticeId)}&kind=PROJECT_EVIDENCE&from=review`, label: '실적 자료 등록' }
}
