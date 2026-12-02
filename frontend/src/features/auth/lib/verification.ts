import { COMPANY_DOMAINS } from '../../company/data/company'

/**
 * 회원 확인 상태(BE1 2026-10-26 기획):
 * 확인됨 = 모든 기능, 관리자 후보 = 자동 확인 실패 → 운영자 확인 전, 승인 대기 = 관리자가 있는 기업에 가입 요청 중.
 * 관리자 후보는 조회 전용이다(공개 기업 프로필 · 공개 데이터 추천 · 공고 상세). 승인 대기는 더 좁아서 전체 공고 조회와
 * 본인 가입 요청 확인 · 취소, 관리자 이의제기, 계정 기능만 쓴다(API v3 4.1 규칙 5, 11장). 입력 · 업로드 · AI 대화 · 저장은 확인 뒤에.
 * 연결 없음 = 관리자가 내보냈거나 · 가입 요청을 취소했거나 · 반려되어 회사와 연결이 끊긴 상태. 전체 공고 조회, 계정 기능,
 * 관리자 이의제기, 가입 재요청(6.4), 예전에 저장한 공고 조회 · 해제만 쓴다(11-05 명세 표)
 */
export type Verification = 'verified' | 'candidate' | 'joining' | 'detached'

export const VERIFICATION_LABEL: Record<Verification, string> = { verified: '확인됨', candidate: '관리자 후보', joining: '승인 대기', detached: '연결 없음' }
/**
 * 화면에 보이는 내 상태 이름(11-12): 프로필 메뉴와 사용 안내의 '내 상태에 따라 할 수 있는 일' 표가 같은 다섯 이름을 쓴다.
 * 확인된 회원은 회사 안 역할로 나눈다(코드 값 '멤버'는 화면에서 '팀원')
 */
export const accessLabel = (status: Verification, role?: string) =>
  status === 'verified' ? (role === '멤버' ? '팀원' : '관리자') : status === 'candidate' ? '관리자 후보' : status === 'joining' ? '가입 승인 대기' : '회사 연결 없음'
export const LOCKED_NOTE: Record<Exclude<Verification, 'verified'>, string> = {
  candidate: '운영자 확인을 마치면 쓸 수 있습니다.',
  joining: '기업 관리자가 합류를 승인하면 쓸 수 있습니다.',
  detached: '회사에 다시 가입을 요청해 승인받으면 쓸 수 있습니다.',
}
/** 회사 데이터(맞춤 공고 · 공고별 분석 · 회사 정보 · 자료)를 볼 수 없는 상태: 승인 대기 · 연결 없음 */
export const withoutCompany = (status: Verification) => status === 'joining' || status === 'detached'

type Person = { bizNo: string; email: string; verification?: Verification } | null | undefined

/** 운영자 소속 확인 요청의 키. 운영자 화면과 설정 · 확인 요청 화면이 같은 키로 결과를 읽는다 */
export const affKey = (u: { bizNo: string; email: string }) => `aff:${u.bizNo}:${u.email}`

/** 지금 확인 상태: 관리자 후보도 운영자가 승인했으면 확인됨으로 본다. 예전 계정(상태 없음)은 확인됨 */
export function verificationOf(user: Person, reviews: Record<string, { result: string }>): Verification {
  const v = user?.verification ?? 'verified'
  if (v === 'candidate' && user && reviews[affKey(user)]?.result === 'approved') return 'verified'
  return v
}

// 개인 무료 메일: 회사 홈페이지 도메인과 맞춰 볼 수 없어 자동 확인이 되지 않는다
const FREE_MAIL = ['gmail.com', 'naver.com', 'daum.net', 'hanmail.net', 'kakao.com', 'nate.com', 'outlook.com', 'hotmail.com', 'yahoo.com', 'icloud.com']

/** 자동 확인 실패 사유(API 6.2 autoVerification.reason) */
export type AutoCheckFailure = 'FREE_EMAIL' | 'HOMEPAGE_NOT_FOUND' | 'DOMAIN_MISMATCH' | 'API_ERROR'
/** hasAdmin은 통과 · 실패와 관계없이 함께 돌려준다. 관리자가 이미 있으면 결과와 상관없이 승인 대기로 간다 */
export type AutoCheck = ({ passed: true; domain: string; source: string } | { passed: false; code: AutoCheckFailure; reason: string }) & { hasAdmin: boolean }

/**
 * 가입 중 자동 확인(시연용 흉내): 국세청 사업자 상태 + 홈페이지 도메인(금융위 기업개황 → 나라장터 순, DART는 쓰지 않음)과 이메일 도메인 대조.
 * 실패: 무료 메일, 도메인 불일치 · 미등록. 실제로는 백엔드가 가입 요청(6.2) 안에서 하고, API 오류도 실패로 운영자 확인에 넘긴다.
 * 결과는 가입 응답에만 온다. 가입 전에 화면에서 미리 보여 주지 않는다
 */
export function autoVerify(bizNo: string, email: string): AutoCheck {
  const domain = email.split('@')[1]?.trim().toLowerCase() ?? ''
  const company = COMPANY_DOMAINS[bizNo.replace(/\D/g, '')]
  const hasAdmin = !!company?.hasAdmin
  if (FREE_MAIL.includes(domain)) return { passed: false, code: 'FREE_EMAIL', reason: '개인 무료 메일이라 회사 홈페이지 도메인과 맞춰 볼 수 없습니다', hasAdmin }
  if (!company) return { passed: false, code: 'HOMEPAGE_NOT_FOUND', reason: '공개 자료에 회사 홈페이지 도메인이 등록되어 있지 않습니다', hasAdmin }
  if (company.domain !== domain) return { passed: false, code: 'DOMAIN_MISMATCH', reason: `이메일 도메인이 회사 홈페이지 도메인(${company.domain})과 다릅니다`, hasAdmin }
  return { passed: true, domain: company.domain, source: company.source, hasAdmin }
}

/** 개인 무료 메일인지(가입 화면 안내용. 무료 메일도 가입은 된다) */
export const isFreeMail = (email: string) => FREE_MAIL.includes(email.split('@')[1]?.trim().toLowerCase() ?? '')

/**
 * 가입 결과(API 4.1 가입 시 연결 결과): 관리자 있음 → 승인 대기(자동 확인 결과와 관계없이),
 * 관리자 없음 + 통과 → 기업 관리자(확인됨), 관리자 없음 + 실패 → 관리자 후보
 */
export const signupVerification = (check: AutoCheck): Verification => (check.hasAdmin ? 'joining' : check.passed ? 'verified' : 'candidate')

/** 조회 전용일 때 막힌 버튼을 누르면 뜨는 안내 */
export const LOCKED_TOAST: Record<Exclude<Verification, 'verified'>, string> = {
  candidate: `관리자 후보는 공개 자료로 만든 추천과 공고 조회만 할 수 있습니다. ${LOCKED_NOTE.candidate}`,
  joining: `승인 대기 중에는 전체 공고 조회만 할 수 있습니다. ${LOCKED_NOTE.joining}`,
  detached: `회사와 연결되어 있지 않아 전체 공고 조회만 할 수 있습니다. ${LOCKED_NOTE.detached}`,
}
