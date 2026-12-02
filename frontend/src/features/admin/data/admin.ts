// 운영자 화면 예시 자료(회사 이름은 가상). 실제 서비스에서는 서버에서 받는다.
// 기능명세 1.5(운영자) · API 명세서 v3(5.1 /operator/*, 6.17 · 6.18, 13장) 기준: 서비스 운영자(serviceRole OPERATOR)가 하는 일은
// 1.5.1 소속 확인 처리 · 1.5.2 이의제기 처리 · 1.5.3 기록 · 서류 파기 · 1.5.4 운영자 요약이다. 가입 회사 목록은 두지 않는다.
// 재분석 전달(outbox)은 서버가 스스로 다시 보내고 기록만 남기므로(10.3 · 14장) 운영자 화면에 두지 않는다.
// 요청마다 배정 운영자가 있고, 상세(서류 · 진술)와 처리는 배정 운영자만 한다. 일반 기업 자료 · 추천 · 준비 · 대화에는 접근하지 않는다(13장)

/** 운영자 이메일 → 이름. 로그인 화면에서 이 이메일로 로그인하면 회사 화면 대신 운영자 화면으로 들어간다(API serviceRole OPERATOR) */
export const OPERATORS: Record<string, string> = { 'sample-625e7e65@example.invalid': '김운영', 'sample-22d25f1b@example.invalid': '이운영' }
export const OPERATOR_EMAILS = Object.keys(OPERATORS)
export const isOperatorEmail = (value: string) => OPERATOR_EMAILS.includes(value.trim().toLowerCase())
export const operatorName = (email: string) => OPERATORS[email] ?? email

/**
 * ① 소속 확인 요청(관리자 후보 → 기업 관리자). 가입 중 자동 확인(국세청 사업자 상태 + 홈페이지 도메인과 이메일 도메인 대조)이
 * 실패한 경우(무료 메일 · 도메인 불일치 · 미등록 · API 오류)만
 * 수동 서류(사업자등록증 + 재직 증빙)를 낸 요청이 운영자 검토 대기(OPERATOR_REVIEW_PENDING)로 들어온다.
 * assignee: 배정 운영자. closesWith: 처리하려 하면 이미 끝나 있는 요청(409 AFFILIATION_VERIFICATION_CLOSED)의 끝난 사유
 */
export type AffiliationRequest = { key: string; company: string; bizNo: string; name: string; email: string; autoResult: string; documents: string[]; submitted: string; assignee: string; closesWith?: string }

export const AFFILIATION_REQUESTS: AffiliationRequest[] = [
  { key: 'aff:214-86-11234:sample-e22fe82b@example.invalid', company: '한빛데이터', bizNo: '214-86-11234', name: '정민수', email: 'sample-e22fe82b@example.invalid', autoResult: '개인 무료 메일 · 도메인 대조 불가', documents: ['사업자등록증', '재직증명서'], submitted: '2026-10-20', assignee: 'sample-625e7e65@example.invalid' },
  // 같은 기업의 두 번째 관리자 후보: 정민수가 승인되면 이 요청은 SUPERSEDED로 끝난다(4.1 규칙 4)
  { key: 'aff:214-86-11234:jieun', company: '한빛데이터', bizNo: '214-86-11234', name: '박지은', email: 'sample-ad10d2b4@example.invalid', autoResult: '국세청 · 공시 API 응답 오류', documents: ['사업자등록증', '건강보험 자격득실확인서'], submitted: '2026-10-22', assignee: 'sample-625e7e65@example.invalid' },
  { key: 'aff:411-88-24680:sora', company: '스텔라시스템', bizNo: '411-88-24680', name: '한소라', email: 'sample-ff033626@example.invalid', autoResult: '홈페이지 도메인 미등록', documents: ['사업자등록증', '4대보험 가입확인서'], submitted: '2026-10-21', assignee: 'sample-625e7e65@example.invalid', closesWith: '신청자가 신청을 철회했습니다 · 현재 상태 WITHDRAWN' },
  { key: 'aff:305-81-77012:yujin', company: '그린로직스', bizNo: '305-81-77012', name: '최유진', email: 'sample-217ac37a@example.invalid', autoResult: '이메일 도메인 불일치(홈페이지 greenlogix.co.kr)', documents: ['사업자등록증', '재직증명서'], submitted: '2026-10-22', assignee: 'sample-22d25f1b@example.invalid' },
]

// 반려 사유: 신청한 사람에게 그대로 보인다(6.17 reason)
export const AFFILIATION_REJECT_REASONS = ['재직 사실을 확인할 수 없습니다', '사업자등록번호가 다릅니다', '휴 · 폐업 사업자입니다']

/**
 * 재제출 요청(6.17 REQUEST_RESUBMISSION): 반려하지 않고 서류를 다시 받는다. 사유와 다시 낼 서류(requiredDocumentTypes)를 함께 보낸다.
 * 서류 이름은 신청자의 확인 요청 화면(서류 내기)과 같은 이름을 쓴다. 신청자가 다시 내면 운영자 검토 대기로 돌아온다
 */
export const RESUBMIT_REASONS = ['재직 증빙의 발급일을 확인할 수 없습니다', '사업자등록번호가 보이지 않습니다', '서류가 흐려 내용을 읽을 수 없습니다']
export const RESUBMIT_DOCUMENTS: { name: string; hint: string }[] = [
  { name: '사업자등록증', hint: '사업자등록번호와 상호가 보이게' },
  { name: '재직 증빙', hint: '재직증명서 · 4대보험 가입확인서 등, 최근 3개월 안에 발급' },
]

/** ② 관리자 이의제기: 이미 관리자가 있는 기업에 "내가 관리자여야 한다"고 낸 요청. 인정하면 기존 관리자 권한을 회수하고 신청자에게 넘긴다 */
export type AdminClaim = { key: string; company: string; bizNo: string; claimant: string; email: string; currentAdmin: string; statement: string; documents: string[]; filed: string; assignee: string; closesWith?: string }

export const ADMIN_CLAIMS: AdminClaim[] = [
  { key: 'claim:120-81-55678:jiho', company: '누리소프트', bizNo: '120-81-55678', claimant: '오지호', email: 'sample-34bebe86@example.invalid', currentAdmin: '퇴사자 계정(김○○)', statement: '기존 관리자가 퇴사해 연락이 닿지 않습니다. 현재 사업 담당자입니다.', documents: ['재직증명서', '퇴사자 확인서'], filed: '2026-10-21', assignee: 'sample-625e7e65@example.invalid' },
  { key: 'claim:220-87-33445:seojun', company: '한결정보', bizNo: '220-87-33445', claimant: '장서준', email: 'sample-f2d33ce0@example.invalid', currentAdmin: '박○○', statement: '대표이사 지시로 관리자를 넘겨받아야 합니다.', documents: ['재직증명서'], filed: '2026-10-22', assignee: 'sample-22d25f1b@example.invalid' },
]
export const CLAIM_REJECT_REASONS = ['기존 관리자의 권한을 회수할 근거가 부족합니다', '신청자의 소속을 확인할 수 없습니다']

/** ③ 민감 서류 파기 실패: 소속 확인 · 이의제기가 끝나면 원본을 즉시 파기한다. 실패한 것은 다시 시도한다(문서 종류 · 해시 · 상태만 보관) */
export type DisposalFailure = { key: string; kind: string; request: string; error: string; at: string }

export const DISPOSAL_FAILURES: DisposalFailure[] = [
  { key: 'disposal:mararu-emp', kind: '재직증명서', request: '마루AI랩 소속 확인(승인 완료)', error: '저장소 삭제 응답 시간 초과', at: '2026-10-21 10:12' },
]

/** 감사 이력(OPS-004)의 예시 줄. 이 화면에서 연 서류 · 처리한 일도 맨 위에 쌓인다 */
export const AUDIT_SEED = [
  { at: '10월 21일 10:12', actor: 'sample-625e7e65@example.invalid', action: '소속 확인 승인', target: '마루AI랩 · 이도윤' },
  { at: '10월 21일 10:05', actor: 'sample-625e7e65@example.invalid', action: '서류 열람', target: '재직증명서 · 마루AI랩 · 이도윤' },
  { at: '10월 20일 16:40', actor: 'sample-625e7e65@example.invalid', action: '소속 확인 반려', target: '스텔라시스템 · 김○○ · 재직 사실을 확인할 수 없습니다' },
]
