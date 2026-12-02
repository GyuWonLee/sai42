import { useStore } from '../../../app/store'
import { DEMO_MODE } from '../../../shared/api/httpClient'

/*
 * 회사 정보 화면의 데이터 출처(11-11). 화면은 이 값만 보고 시연인지 묻지 않는다.
 * - 예시 회사 값(답한 질문 · 기타 질문 등): 예시 계정(시연)에만 있다. 서버 회사에는 이런 데이터가 없다
 * - 프로필 저장 회사 ID: 서버는 API 6.11에 저장. 시연은 저장 API를 가짜 서버로 아직 옮기지 않아 예시 저장소에 둔다
 * - 관심 분야 마지막 변경: 서버는 6.x 응답의 변경자 · 시각, 시연은 예시 값
 */
export function useCompanySource() {
  const { user, fieldsMeta } = useStore()
  const exampleData = DEMO_MODE && user?.example !== false
  return {
    exampleData,
    profileCompanyId: !DEMO_MODE ? user?.companyId ?? null : null,
    fieldsMeta: DEMO_MODE ? (exampleData ? { by: '김싸피', at: '2026-10-21T00:00:00+09:00' } : null) : fieldsMeta,
  }
}
