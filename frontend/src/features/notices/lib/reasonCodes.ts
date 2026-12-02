/**
 * 확인 불가 사유 코드와 화면 안내(10-29 BE3 사유 코드 초안 + FE 문구 제안). 내부 용어(검토 증거 · 가중치 · 분석 입력)는 화면에 쓰지 않는다.
 * 서버가 code를 내려 주면 이 표로 문구와 행동을 고른다. 지금은 시연 데이터에서 조건 0건 · 과업 0건 · 회사 실적 부족만 화면이 짐작해 쓴다.
 * 회사 자료가 부족할 때만 실적 추가를 권하고, 공고 쪽 원인이면 원문 확인으로 안내한다
 */
export type ReasonCode =
  | 'ELIGIBILITY_ZERO_CONDITIONS_UNVERIFIED'
  | 'COMPANY_INFORMATION_INSUFFICIENT'
  | 'NOTICE_CORE_TASKS_EMPTY'
  | 'NOTICE_TEXT_AMBIGUOUS'
  | 'NOTICE_TASK_WEIGHT_UNDETERMINED'
  | 'ANALYSIS_INPUT_REVIEW_REQUIRED'

/** SOURCE 원문 보기 · ADD_RECORDS 실적 추가(권한이 있을 때만) · null 단추 없음 */
export type ReasonAction = 'SOURCE' | 'ADD_RECORDS' | null

/** text: 무엇이 안 됐는지 · next: 무엇을 하면 되는지(권한이 없으면 화면이 next 대신 회사 확인 안내를 쓴다) */
export const REASON: Record<ReasonCode, { text: string; next?: string; action: ReasonAction }> = {
  ELIGIBILITY_ZERO_CONDITIONS_UNVERIFIED: { text: '참여 자격을 확인하지 못했습니다.', next: '공고 원문에서 자격 조건을 확인해 주십시오.', action: 'SOURCE' },
  COMPANY_INFORMATION_INSUFFICIENT: { text: '등록된 실적만으로는 과업과 비교하기 어렵습니다.', next: '유사 실적을 추가하면 다시 확인합니다.', action: 'ADD_RECORDS' },
  NOTICE_CORE_TASKS_EMPTY: { text: '공고에서 비교할 과업을 찾지 못했습니다.', next: '공고 원문을 확인해 주십시오.', action: 'SOURCE' },
  NOTICE_TEXT_AMBIGUOUS: { text: '과업 범위가 분명하지 않아 비교하기 어렵습니다.', next: '공고 원문에서 과업 내용을 확인해 주십시오.', action: 'SOURCE' },
  NOTICE_TASK_WEIGHT_UNDETERMINED: { text: '과업별 비중을 알 수 없어 적합도를 계산하지 못했습니다.', next: '공고 원문을 확인해 주십시오.', action: 'SOURCE' },
  ANALYSIS_INPUT_REVIEW_REQUIRED: { text: '현재 정보만으로는 결과를 확인하기 어렵습니다.', action: null },
}

/** 한 문장으로: 무엇이 안 됐는지 + 무엇을 하면 되는지 */
export const reasonText = (code: ReasonCode) => [REASON[code].text, REASON[code].next].filter(Boolean).join(' ')
